package tv.lounge.collector.tvprovider

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tv.lounge.platform.StreamingCatalogSpecs
import tv.lounge.platform.StreamingCatalogStatus
import tv.lounge.platform.StreamingCategorySpec
import tv.lounge.platform.StreamingChannelSpec
import tv.lounge.platform.effectiveCatalogRegion
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate

/** A preview item fetched from an external streaming catalog (TMDB Watch Providers). */
data class ExternalPreview(
    val id: String,
    val pkg: String,
    val title: String,
    val subtitle: String?,
    val posterUri: String?,
    val thumbnailUri: String?,
    val intentUri: String,
    val channelId: Long,
    val channelName: String,
    val weight: Int,
    val year: Int?,
    val genres: List<String>,
    val summary: String?,
    val mediaType: String = "",
    val tmdbId: Long = 0L,
    val releaseDate: String? = null,
    val serviceName: String = "",
)

data class HttpResponse(val code: Int, val body: String)

class TmdbAuthException(message: String) : RuntimeException(message)

/**
 * Fetches Featured, Recommended, New & Trending, Top Movies, Top Shows, and Rentals catalogs
 * from TMDB `/discover/movie` and `/discover/tv` for any requested [StreamingChannelSpec]s.
 */
class StreamingCatalogClient(
    private val isPackageInstalled: (String) -> Boolean,
    private val httpGet: suspend (url: String, bearerToken: String?) -> HttpResponse = ::defaultHttpGet,
    private val todayProvider: () -> LocalDate = { LocalDate.now() },
) {
    suspend fun fetchAll(apiKey: String, region: String): List<ExternalPreview> =
        fetchChannels(StreamingCatalogSpecs.allChannels, apiKey, region).values.flatten()

    suspend fun fetchChannels(
        specs: List<StreamingChannelSpec>,
        apiKey: String,
        region: String,
    ): Map<Long, List<ExternalPreview>> = coroutineScope {
        val cleanKey = apiKey.trim()
        require(cleanKey.isNotEmpty()) { "TMDB API key is blank" }
        if (specs.isEmpty()) return@coroutineScope emptyMap()
        val cleanRegion = effectiveCatalogRegion(region)
        val today = todayProvider()
        val gate = Semaphore(FETCH_CONCURRENCY)
        val jobs = specs.map { spec ->
            async(Dispatchers.IO) {
                spec.channelId to fetchChannel(spec, cleanKey, cleanRegion, today, gate)
            }
        }
        jobs.awaitAll().toMap()
    }

    private suspend fun fetchChannel(
        spec: StreamingChannelSpec,
        apiKey: String,
        region: String,
        today: LocalDate,
        gate: Semaphore,
    ): List<ExternalPreview> = coroutineScope {
        val service = spec.service
        val category = spec.category
        val installedPkg = service.packages.firstOrNull(isPackageInstalled).orEmpty()
        val channelId = spec.channelId
        val channelName = spec.channelName

        val merged = when (category) {
            StreamingCategorySpec.TOP_MOVIES -> {
                gate.withPermit { fetchMedia("movie", spec, apiKey, region, today) }.take(MAX_ITEMS_PER_CHANNEL)
            }
            StreamingCategorySpec.TOP_SHOWS -> {
                gate.withPermit { fetchMedia("tv", spec, apiKey, region, today) }.take(MAX_ITEMS_PER_CHANNEL)
            }
            else -> {
                val movieDeferred = async(Dispatchers.IO) {
                    gate.withPermit { fetchMedia("movie", spec, apiKey, region, today) }
                }
                val tvDeferred = async(Dispatchers.IO) {
                    gate.withPermit { fetchMedia("tv", spec, apiKey, region, today) }
                }
                interleaveDistinct(movieDeferred.await(), tvDeferred.await()).take(MAX_ITEMS_PER_CHANNEL)
            }
        }

        merged.mapIndexed { index, raw ->
            ExternalPreview(
                id = "tmdb:${service.slug}:${category.slug}:${raw.mediaType}:${raw.tmdbId}",
                pkg = installedPkg,
                title = raw.title,
                subtitle = if (raw.mediaType == "tv") "Series" else "Movie",
                posterUri = raw.posterPath?.let { "$TMDB_IMAGE_BASE/w500$it" },
                thumbnailUri = raw.backdropPath?.let { "$TMDB_IMAGE_BASE/w780$it" },
                intentUri = nuvioDetailUri(raw.mediaType, raw.tmdbId),
                channelId = channelId,
                channelName = channelName,
                weight = BASE_WEIGHT - index,
                year = raw.year,
                genres = raw.genres,
                summary = raw.summary,
                mediaType = raw.mediaType,
                tmdbId = raw.tmdbId,
                releaseDate = raw.releaseDate,
                serviceName = service.displayName,
            )
        }
    }

    private suspend fun fetchMedia(
        mediaType: String,
        spec: StreamingChannelSpec,
        apiKey: String,
        region: String,
        today: LocalDate,
    ): List<RawMedia> {
        val service = spec.service
        val category = spec.category
        val providers = if (category == StreamingCategorySpec.RENTALS) {
            service.rentalProviders ?: service.tmdbProviders
        } else {
            service.tmdbProviders
        }
        val monetization = if (category == StreamingCategorySpec.RENTALS) {
            "rent|buy"
        } else {
            service.monetizationTypes
        }

        val params = LinkedHashMap<String, String>()
        params["with_watch_providers"] = providers
        params["watch_region"] = region
        params["with_watch_monetization_types"] = monetization
        params["include_adult"] = "false"
        params["language"] = "en-US"
        params["page"] = "1"
        when (category) {
            StreamingCategorySpec.FEATURED,
            StreamingCategorySpec.TOP_MOVIES,
            StreamingCategorySpec.TOP_SHOWS,
            StreamingCategorySpec.RENTALS,
            -> {
                params["sort_by"] = "popularity.desc"
            }
            StreamingCategorySpec.RECOMMENDED -> {
                params["sort_by"] = "vote_average.desc"
                params["vote_count.gte"] = if (mediaType == "movie") "150" else "100"
            }
            StreamingCategorySpec.NEW_AND_TRENDING -> {
                params["sort_by"] = "popularity.desc"
                val todayStr = today.toString()
                if (mediaType == "movie") {
                    params["primary_release_date.gte"] = today.minusMonths(6).toString()
                    params["primary_release_date.lte"] = todayStr
                } else {
                    params["air_date.gte"] = today.minusDays(90).toString()
                    params["air_date.lte"] = todayStr
                }
            }
        }
        val bearer = apiKey.takeIf(::isBearerToken)
        if (bearer == null) {
            params["api_key"] = apiKey
        }
        val query = params.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        val url = "$TMDB_API_BASE/discover/$mediaType?$query"
        val response = httpGet(url, bearer)
        if (response.code == 401 || response.code == 403) {
            throw TmdbAuthException("TMDB refused this API key. Check your API key (v3) or Read Access Token at themoviedb.org/settings/api.")
        }
        if (response.code !in 200..299) {
            throw IllegalStateException("TMDB HTTP ${response.code}")
        }
        return parseDiscoverResults(response.body, mediaType)
    }

    private data class RawMedia(
        val mediaType: String,
        val tmdbId: Long,
        val title: String,
        val posterPath: String?,
        val backdropPath: String?,
        val releaseDate: String?,
        val year: Int?,
        val genres: List<String>,
        val summary: String?,
    )

    private fun parseDiscoverResults(body: String, mediaType: String): List<RawMedia> {
        val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
        val out = ArrayList<RawMedia>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val tmdbId = obj.optLong("id", 0L)
            if (tmdbId <= 0L) continue
            val titleKey = if (mediaType == "tv") "name" else "title"
            val title = obj.optString(titleKey).trim()
            if (title.isEmpty()) continue
            val dateKey = if (mediaType == "tv") "first_air_date" else "release_date"
            val rawDateStr = obj.optString(dateKey).trim()
            val releaseDate = rawDateStr.takeIf { ISO_DATE_REGEX.matches(it) }
            val year = (releaseDate ?: rawDateStr).take(4).toIntOrNull()
            val poster = obj.optString("poster_path").trim().takeIf { it.isNotEmpty() && it != "null" }
            val backdrop = obj.optString("backdrop_path").trim().takeIf { it.isNotEmpty() && it != "null" }
            val summary = obj.optString("overview").trim().takeIf { it.isNotEmpty() && it != "null" }?.take(600)
            val genres = mapGenres(obj.optJSONArray("genre_ids"))
            out += RawMedia(
                mediaType = mediaType,
                tmdbId = tmdbId,
                title = title,
                posterPath = poster,
                backdropPath = backdrop,
                releaseDate = releaseDate,
                year = year,
                genres = genres,
                summary = summary,
            )
        }
        return out
    }

    private fun interleaveDistinct(first: List<RawMedia>, second: List<RawMedia>): List<RawMedia> {
        val out = ArrayList<RawMedia>(first.size + second.size)
        val seen = HashSet<String>()
        val max = maxOf(first.size, second.size)
        for (i in 0 until max) {
            first.getOrNull(i)?.let { item ->
                if (seen.add("${item.mediaType}:${item.tmdbId}")) out += item
            }
            second.getOrNull(i)?.let { item ->
                if (seen.add("${item.mediaType}:${item.tmdbId}")) out += item
            }
        }
        return out
    }

    private fun mapGenres(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(4)
        for (i in 0 until array.length()) {
            val name = TMDB_GENRES[array.optInt(i)] ?: continue
            if (name !in out) {
                out += name
                if (out.size == 4) break
            }
        }
        return out
    }

    companion object {
        private const val TMDB_API_BASE = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p"
        private const val MAX_ITEMS_PER_CHANNEL = 24
        private const val BASE_WEIGHT = 1000
        private const val FETCH_CONCURRENCY = 4
        private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        internal fun isBearerToken(key: String): Boolean = key.startsWith("eyJ") && key.contains('.')

        internal fun nuvioDetailUri(mediaType: String, tmdbId: Long): String {
            val nuvioKind = if (mediaType == "tv") "series" else "movie"
            return "nuvio://detail/$nuvioKind/tmdb:$tmdbId"
        }

        internal fun globalSearchIntentUri(title: String): String =
            "intent:#Intent;action=android.search.action.GLOBAL_SEARCH;S.query=${percentEncodeQuery(title)};end"

        private fun percentEncodeQuery(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())

        internal suspend fun defaultHttpGet(url: String, bearerToken: String?): HttpResponse = withContext(Dispatchers.IO) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                if (bearerToken != null) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                HttpResponse(code, body)
            } finally {
                conn.disconnect()
            }
        }

        private val TMDB_GENRES = mapOf(
            28 to "Action",
            12 to "Adventure",
            16 to "Animation",
            35 to "Comedy",
            80 to "Crime",
            99 to "Documentary",
            18 to "Drama",
            10751 to "Family",
            14 to "Fantasy",
            36 to "History",
            27 to "Horror",
            10402 to "Music",
            9648 to "Mystery",
            10749 to "Romance",
            878 to "Sci-Fi",
            10770 to "TV Movie",
            53 to "Thriller",
            10752 to "War",
            37 to "Western",
            10759 to "Action & Adventure",
            10762 to "Kids",
            10763 to "News",
            10764 to "Reality",
            10765 to "Sci-Fi & Fantasy",
            10766 to "Soap",
            10767 to "Talk",
            10768 to "War & Politics",
        )
    }
}

/**
 * Coordinates on-demand, per-channel cached TMDB Watch Provider fetches for all streaming
 * services in [StreamingCatalogSpecs], exposing [items] for [TvProviderCollector] and [status]
 * for the Channels from apps sheet.
 */
class StreamingCatalogCollector internal constructor(
    private val client: StreamingCatalogClient,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        StreamingCatalogClient(isPackageInstalled = { pkg -> isInstalled(context, pkg) }),
    )

    private data class CachedChannel(
        val items: List<ExternalPreview>,
        val fetchedAtMs: Long,
    )

    private val syncMutex = Mutex()
    private val _items = MutableStateFlow<List<ExternalPreview>>(emptyList())
    val items: StateFlow<List<ExternalPreview>> = _items.asStateFlow()

    private val _status = MutableStateFlow(StreamingCatalogStatus())
    val status: StateFlow<StreamingCatalogStatus> = _status.asStateFlow()

    private var cachedKey: String? = null
    private var cachedRegion: String? = null
    private val channelCache = LinkedHashMap<Long, CachedChannel>()

    suspend fun sync(
        apiKey: String,
        region: String,
        enabledChannelIds: Set<Long>,
        force: Boolean = false,
        combineMode: Boolean = false,
    ) {
        val cleanKey = apiKey.trim()
        val cleanRegion = effectiveCatalogRegion(region)
        if (cleanKey.isEmpty()) {
            syncMutex.withLock {
                cachedKey = null
                cachedRegion = null
                channelCache.clear()
                _items.value = emptyList()
                _status.value = StreamingCatalogStatus(configured = false)
            }
            return
        }

        syncMutex.withLock {
            val sameConfig = cachedKey == cleanKey && cachedRegion == cleanRegion
            if (!sameConfig) {
                channelCache.clear()
                _items.value = emptyList()
                cachedKey = cleanKey
                cachedRegion = cleanRegion
            }

            val wanted = if (combineMode && enabledChannelIds.isEmpty()) {
                StreamingCatalogSpecs.defaultCombinedChannels
            } else {
                enabledChannelIds.mapNotNull { StreamingCatalogSpecs.byId[it] }
            }
            if (wanted.isEmpty()) {
                _items.value = emptyList()
                _status.value = StreamingCatalogStatus(
                    configured = true,
                    loading = false,
                    error = null,
                    channelCount = 0,
                )
                return
            }

            val now = nowMs()
            val toFetch = if (force) {
                wanted
            } else {
                wanted.filter { spec ->
                    val entry = channelCache[spec.channelId]
                    entry == null || now - entry.fetchedAtMs >= CACHE_TTL_MS
                }
            }

            if (toFetch.isEmpty()) {
                val merged = wanted.flatMap { channelCache[it.channelId]?.items.orEmpty() }
                _items.value = merged
                _status.value = StreamingCatalogStatus(
                    configured = true,
                    loading = false,
                    error = null,
                    channelCount = merged.map { it.channelId }.distinct().size,
                )
                return
            }

            val beforeItems = wanted.flatMap { channelCache[it.channelId]?.items.orEmpty() }
            _items.value = beforeItems
            _status.value = StreamingCatalogStatus(
                configured = true,
                loading = true,
                error = null,
                channelCount = beforeItems.map { it.channelId }.distinct().size,
            )

            try {
                val fetched = client.fetchChannels(toFetch, cleanKey, cleanRegion)
                val fetchedAt = nowMs()
                fetched.forEach { (chId, items) ->
                    channelCache[chId] = CachedChannel(items, fetchedAt)
                }
                val merged = wanted.flatMap { channelCache[it.channelId]?.items.orEmpty() }
                _items.value = merged
                _status.value = StreamingCatalogStatus(
                    configured = true,
                    loading = false,
                    error = null,
                    channelCount = merged.map { it.channelId }.distinct().size,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: TmdbAuthException) {
                Log.w(TAG, "TMDB auth failed", e)
                if (!sameConfig) {
                    channelCache.clear()
                }
                val merged = wanted.flatMap { channelCache[it.channelId]?.items.orEmpty() }
                _items.value = merged
                _status.value = StreamingCatalogStatus(
                    configured = true,
                    loading = false,
                    error = e.message,
                    channelCount = merged.map { it.channelId }.distinct().size,
                )
            } catch (e: Exception) {
                Log.w(TAG, "TMDB catalog sync failed", e)
                val merged = wanted.flatMap { channelCache[it.channelId]?.items.orEmpty() }
                _items.value = merged
                _status.value = StreamingCatalogStatus(
                    configured = true,
                    loading = false,
                    error = "Couldn't reach TMDB right now.",
                    channelCount = merged.map { it.channelId }.distinct().size,
                )
            }
        }
    }

    private companion object {
        const val TAG = "LoungeCatalog"
        const val CACHE_TTL_MS = 6L * 3_600_000L

        fun isInstalled(context: Context, pkg: String): Boolean = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            true
        }.getOrDefault(false)
    }
}
