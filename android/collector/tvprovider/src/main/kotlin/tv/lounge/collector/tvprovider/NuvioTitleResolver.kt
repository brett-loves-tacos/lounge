package tv.lounge.collector.tvprovider

import android.util.Log
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** Resolves a movie or series title to a `nuvio://detail/{movie|series}/{id}` deep link. */
interface NuvioLinkResolver {
    fun cached(title: String, year: Int?, mediaKind: String?): String?
    fun isResolved(title: String, year: Int?, mediaKind: String?): Boolean
    suspend fun resolve(title: String, year: Int?, mediaKind: String?): String?
}

object NoOpNuvioLinkResolver : NuvioLinkResolver {
    override fun cached(title: String, year: Int?, mediaKind: String?): String? = null
    override fun isResolved(title: String, year: Int?, mediaKind: String?): Boolean = true
    override suspend fun resolve(title: String, year: Int?, mediaKind: String?): String? = null
}

/**
 * Resolves native Android TV preview/watchlist titles to Nuvio deep links using TMDB search
 * (when a TMDB API key is configured) and Cinemeta search as a free fallback.
 */
class NuvioTitleResolver(
    private val tmdbApiKey: () -> String = { "" },
    private val httpGet: suspend (url: String, bearerToken: String?) -> HttpResponse = StreamingCatalogClient::defaultHttpGet,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : NuvioLinkResolver {

    private data class LookupKey(
        val normalizedTitle: String,
        val year: Int?,
        val mediaKind: String?,
        val hasTmdbKey: Boolean,
    )

    private data class CacheEntry(
        val uri: String?,
        val expiresAtMs: Long,
    )

    private val cache = ConcurrentHashMap<LookupKey, CacheEntry>()

    override fun cached(title: String, year: Int?, mediaKind: String?): String? {
        val clean = cleanSearchTitle(title)
        val norm = normalizeTitle(clean)
        if (norm.isEmpty()) return null
        val key = LookupKey(norm, year, mediaKind, tmdbApiKey().isNotBlank())
        val entry = cache[key] ?: return null
        if (nowMs() >= entry.expiresAtMs) return null
        return entry.uri
    }

    override fun isResolved(title: String, year: Int?, mediaKind: String?): Boolean {
        val clean = cleanSearchTitle(title)
        val norm = normalizeTitle(clean)
        if (norm.isEmpty()) return true
        val key = LookupKey(norm, year, mediaKind, tmdbApiKey().isNotBlank())
        val entry = cache[key] ?: return false
        return nowMs() < entry.expiresAtMs
    }

    override suspend fun resolve(title: String, year: Int?, mediaKind: String?): String? {
        val clean = cleanSearchTitle(title)
        val norm = normalizeTitle(clean)
        if (norm.isEmpty()) return null

        val apiKey = tmdbApiKey().trim()
        val key = LookupKey(norm, year, mediaKind, apiKey.isNotEmpty())
        val existing = cache[key]
        if (existing != null && nowMs() < existing.expiresAtMs) {
            return existing.uri
        }

        val resolved = try {
            var uri: String? = null
            if (apiKey.isNotEmpty()) {
                uri = resolveViaTmdb(clean, year, mediaKind, apiKey)
            }
            if (uri == null) {
                uri = resolveViaCinemeta(clean, year, mediaKind)
            }
            uri
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Nuvio resolve failed for '$clean': ${e.message}")
            return null
        }

        val ttl = if (resolved != null) HIT_TTL_MS else MISS_TTL_MS
        cache[key] = CacheEntry(resolved, nowMs() + ttl)
        return resolved
    }

    private suspend fun resolveViaTmdb(
        cleanTitle: String,
        year: Int?,
        mediaKind: String?,
        apiKey: String,
    ): String? {
        val bearer = apiKey.takeIf(StreamingCatalogClient::isBearerToken)
        return when (mediaKind) {
            "movie" -> {
                searchTmdbEndpoint("movie", cleanTitle, year, apiKey, bearer)
                    ?: if (year != null) searchTmdbEndpoint("movie", cleanTitle, null, apiKey, bearer) else null
            }
            "series" -> {
                searchTmdbEndpoint("tv", cleanTitle, year, apiKey, bearer)
                    ?: if (year != null) searchTmdbEndpoint("tv", cleanTitle, null, apiKey, bearer) else null
            }
            else -> searchTmdbMulti(cleanTitle, year, apiKey, bearer)
        }
    }

    private suspend fun searchTmdbEndpoint(
        endpoint: String,
        cleanTitle: String,
        year: Int?,
        apiKey: String,
        bearer: String?,
    ): String? {
        val params = LinkedHashMap<String, String>()
        params["query"] = cleanTitle
        params["include_adult"] = "false"
        params["language"] = "en-US"
        params["page"] = "1"
        if (year != null) {
            params[if (endpoint == "tv") "first_air_date_year" else "year"] = year.toString()
        }
        if (bearer == null) {
            params["api_key"] = apiKey
        }
        val query = params.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        val resp = httpGet("$TMDB_API_BASE/search/$endpoint?$query", bearer)
        if (resp.code !in 200..299) return null
        val results = JSONObject(resp.body).optJSONArray("results") ?: return null
        val candidates = ArrayList<Candidate>()
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val id = obj.optLong("id", 0L)
            if (id <= 0L) continue
            val titleKey = if (endpoint == "tv") "name" else "title"
            val candTitle = obj.optString(titleKey).trim()
            if (candTitle.isEmpty()) continue
            val dateKey = if (endpoint == "tv") "first_air_date" else "release_date"
            val candYear = obj.optString(dateKey).trim().take(4).toIntOrNull()
            val nuvioKind = if (endpoint == "tv") "series" else "movie"
            candidates += Candidate("nuvio://detail/$nuvioKind/tmdb:$id", candTitle, candYear, i)
        }
        return bestMatch(cleanTitle, year, candidates)?.uri
    }

    private suspend fun searchTmdbMulti(
        cleanTitle: String,
        year: Int?,
        apiKey: String,
        bearer: String?,
    ): String? {
        val params = LinkedHashMap<String, String>()
        params["query"] = cleanTitle
        params["include_adult"] = "false"
        params["language"] = "en-US"
        params["page"] = "1"
        if (bearer == null) {
            params["api_key"] = apiKey
        }
        val query = params.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        val resp = httpGet("$TMDB_API_BASE/search/multi?$query", bearer)
        if (resp.code !in 200..299) return null
        val results = JSONObject(resp.body).optJSONArray("results") ?: return null
        val candidates = ArrayList<Candidate>()
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val mediaType = obj.optString("media_type")
            if (mediaType != "movie" && mediaType != "tv") continue
            val id = obj.optLong("id", 0L)
            if (id <= 0L) continue
            val titleKey = if (mediaType == "tv") "name" else "title"
            val candTitle = obj.optString(titleKey).trim()
            if (candTitle.isEmpty()) continue
            val dateKey = if (mediaType == "tv") "first_air_date" else "release_date"
            val candYear = obj.optString(dateKey).trim().take(4).toIntOrNull()
            val nuvioKind = if (mediaType == "tv") "series" else "movie"
            candidates += Candidate("nuvio://detail/$nuvioKind/tmdb:$id", candTitle, candYear, i)
        }
        return bestMatch(cleanTitle, year, candidates)?.uri
    }

    private suspend fun resolveViaCinemeta(
        cleanTitle: String,
        year: Int?,
        mediaKind: String?,
    ): String? {
        val kinds = when (mediaKind) {
            "movie" -> listOf("movie")
            "series" -> listOf("series")
            else -> listOf("series", "movie")
        }
        val candidates = ArrayList<Candidate>()
        var index = 0
        for (kind in kinds) {
            val url = "$CINEMETA_BASE/catalog/$kind/top/search=${encodeSegment(cleanTitle)}.json"
            val resp = httpGet(url, null)
            if (resp.code !in 200..299) continue
            val metas: JSONArray = JSONObject(resp.body).optJSONArray("metas") ?: continue
            for (i in 0 until metas.length()) {
                val obj = metas.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (!id.startsWith("tt") && !id.startsWith("tmdb:")) continue
                val name = obj.optString("name").trim()
                if (name.isEmpty()) continue
                val releaseInfo = obj.optString("releaseInfo").trim()
                val candYear = releaseInfo.take(4).toIntOrNull()
                candidates += Candidate("nuvio://detail/$kind/${encodeSegment(id)}", name, candYear, index++)
            }
        }
        return bestMatch(cleanTitle, year, candidates)?.uri
    }

    private data class Candidate(
        val uri: String,
        val title: String,
        val year: Int?,
        val order: Int,
    )

    private fun bestMatch(queryTitle: String, queryYear: Int?, candidates: List<Candidate>): Candidate? {
        val qNorm = normalizeTitle(queryTitle)
        val qNoArticle = stripLeadingArticle(qNorm)
        var best: Pair<Int, Candidate>? = null
        for (cand in candidates) {
            val cNorm = normalizeTitle(cand.title)
            if (cNorm.isEmpty()) continue
            val cNoArticle = stripLeadingArticle(cNorm)
            val titleScore = when {
                cNorm == qNorm -> 100
                qNoArticle.isNotEmpty() && cNoArticle == qNoArticle -> 80
                else -> 0
            }
            if (titleScore == 0) continue

            val yearScore = when {
                queryYear != null && cand.year != null -> {
                    val diff = abs(queryYear - cand.year)
                    when {
                        diff == 0 -> 40
                        diff == 1 -> 20
                        else -> -100
                    }
                }
                else -> 0
            }
            val total = titleScore + yearScore
            if (total < 80) continue
            val current = best
            if (current == null || total > current.first || (total == current.first && cand.order < current.second.order)) {
                best = total to cand
            }
        }
        return best?.second
    }

    companion object {
        private const val TAG = "LoungeNuvioResolve"
        private const val TMDB_API_BASE = "https://api.themoviedb.org/3"
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
        private const val HIT_TTL_MS = 24L * 3_600_000L
        private const val MISS_TTL_MS = 6L * 3_600_000L

        private val TRAILING_SEASON = Regex("\\s*[:\\-–]?\\s*(Season|Series|Part|Vol\\.?|Volume)\\s+\\d+.*$", RegexOption.IGNORE_CASE)
        private val TRAILING_YEAR = Regex("\\s*\\(\\d{4}\\)\\s*$")
        private val NON_ALNUM = Regex("[^a-z0-9\\s]")
        private val MULTI_SPACE = Regex("\\s+")

        internal fun cleanSearchTitle(raw: String): String =
            raw.trim()
                .replace(TRAILING_SEASON, "")
                .replace(TRAILING_YEAR, "")
                .trim()

        internal fun normalizeTitle(raw: String): String =
            raw.lowercase()
                .replace(NON_ALNUM, " ")
                .replace(MULTI_SPACE, " ")
                .trim()

        private fun stripLeadingArticle(norm: String): String = when {
            norm.startsWith("the ") -> norm.removePrefix("the ").trim()
            norm.startsWith("a ") -> norm.removePrefix("a ").trim()
            norm.startsWith("an ") -> norm.removePrefix("an ").trim()
            else -> norm
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())

        private fun encodeSegment(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
                .replace("+", "%20")
                .replace("%3A", ":")
    }
}
