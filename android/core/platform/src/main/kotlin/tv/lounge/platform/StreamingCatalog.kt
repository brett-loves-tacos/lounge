package tv.lounge.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

const val COMBINED_MOVIES_CHANNEL_ID = -1901L
const val COMBINED_SHOWS_CHANNEL_ID = -1902L
val COMBINED_CHANNEL_IDS: Set<Long> = setOf(COMBINED_MOVIES_CHANNEL_ID, COMBINED_SHOWS_CHANNEL_ID)
const val COMBINED_ROW_PREVIEW_LIMIT = 15
const val CONTROL_SHOW_ALL_MOVIES = "control:catalog:movies"
const val CONTROL_SHOW_ALL_SHOWS = "control:catalog:shows"
const val TRAKT_PLUGIN_ID = "tv.lounge.trakt"

private val NUVIO_DETAIL_REGEX = Regex("^nuvio://detail/(movie|series)/(?:tmdb:(\\d+)|(tt\\d+))$")
private val TMDB_ITEM_ID_REGEX = Regex("(?:^|:)tmdb:[^:]+:[^:]+:(movie|tv):(\\d+)$")

/**
 * Builds a Trakt plugin `resolve` action (`watchlist:add:{movie|show}:{tmdb|imdb}:{id}`)
 * from a Nuvio detail [uri] or a TMDB streaming catalog [itemId], or null when unsupported.
 */
fun traktWatchlistAction(itemId: String, uri: String? = null): String? {
    uri?.trim()?.let { clean ->
        NUVIO_DETAIL_REGEX.matchEntire(clean)?.let { m ->
            val kind = if (m.groupValues[1] == "series") "show" else "movie"
            val tmdb = m.groupValues[2].toLongOrNull()
            if (tmdb != null && tmdb > 0L) return "watchlist:add:$kind:tmdb:$tmdb"
            val imdb = m.groupValues[3]
            if (imdb.isNotEmpty()) return "watchlist:add:$kind:imdb:$imdb"
        }
    }
    TMDB_ITEM_ID_REGEX.find(itemId)?.let { m ->
        val kind = if (m.groupValues[1] == "tv") "show" else "movie"
        val tmdb = m.groupValues[2].toLongOrNull()
        if (tmdb != null && tmdb > 0L) return "watchlist:add:$kind:tmdb:$tmdb"
    }
    return null
}

enum class StreamingMediaKind { MOVIES, SHOWS }

data class CombinedCatalogItem(
    val id: String,
    val mediaKind: StreamingMediaKind,
    val title: String,
    val subtitle: String?,
    val posterUri: String?,
    val posterPath: String?,
    val thumbnailUri: String?,
    val intentUri: String,
    val releaseDate: String?,
    val year: Int?,
    val genres: List<String>,
    val summary: String?,
    val services: List<String>,
    val weight: Int,
)

data class CombinedCatalogState(
    val movies: List<CombinedCatalogItem> = emptyList(),
    val shows: List<CombinedCatalogItem> = emptyList(),
)

/** Live status of the TMDB-backed streaming app catalogs shown under Channels from apps. */
data class StreamingCatalogStatus(
    val configured: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val channelCount: Int = 0,
)

/** Controls for refreshing streaming app catalogs and native app channels from the home UI. */
interface StreamingCatalogControl {
    val status: StateFlow<StreamingCatalogStatus>
    val combined: StateFlow<CombinedCatalogState>
    fun resolvedNuvioUri(itemId: String): String? = null
    fun refresh()
}

/** Placeholder when no streaming catalog collector is wired (e.g. unit tests or previews). */
object NoStreamingCatalog : StreamingCatalogControl {
    override val status: StateFlow<StreamingCatalogStatus> = MutableStateFlow(StreamingCatalogStatus())
    override val combined: StateFlow<CombinedCatalogState> = MutableStateFlow(CombinedCatalogState())
    override fun refresh() = Unit
}

val STREAMING_CATALOG_REGIONS: List<String> = listOf(
    "US", "CA", "GB", "AU", "IE", "NZ", "DE", "FR", "ES", "IT", "NL", "SE", "NO", "DK", "FI", "PL", "PT", "BR", "MX", "JP",
)

private val REGION_REGEX = Regex("^[A-Z]{2}$")

/** Returns [saved] when it is a 2-letter ISO country code, else [localeCountry], else `"US"`. */
fun effectiveCatalogRegion(
    saved: String,
    localeCountry: String = Locale.getDefault().country,
): String {
    val cleanSaved = saved.trim().uppercase(Locale.US)
    if (REGION_REGEX.matches(cleanSaved)) return cleanSaved
    val cleanLocale = localeCountry.trim().uppercase(Locale.US)
    if (REGION_REGEX.matches(cleanLocale)) return cleanLocale
    return "US"
}

enum class StreamingCategorySpec(
    val offset: Long,
    val slug: String,
    val label: String,
) {
    FEATURED(1L, "featured", "Featured"),
    RECOMMENDED(2L, "recommended", "Recommended"),
    NEW_AND_TRENDING(3L, "new", "New & Trending"),
    TOP_MOVIES(4L, "movies", "Top Movies"),
    TOP_SHOWS(5L, "shows", "Top Shows"),
    RENTALS(6L, "rentals", "Rentals"),
}

data class StreamingServiceSpec(
    val slug: String,
    val displayName: String,
    val baseChannelId: Long,
    val packages: List<String>,
    val tmdbProviders: String,
    val monetizationTypes: String,
    val rentalProviders: String? = null,
    val categories: List<StreamingCategorySpec>,
)

data class StreamingChannelSpec(
    val service: StreamingServiceSpec,
    val category: StreamingCategorySpec,
) {
    val channelId: Long get() = service.baseChannelId - category.offset
    val channelName: String get() = "${service.displayName}: ${category.label}"
}

object StreamingCatalogSpecs {
    val STANDARD_CATEGORIES: List<StreamingCategorySpec> = listOf(
        StreamingCategorySpec.FEATURED,
        StreamingCategorySpec.RECOMMENDED,
        StreamingCategorySpec.NEW_AND_TRENDING,
        StreamingCategorySpec.TOP_MOVIES,
        StreamingCategorySpec.TOP_SHOWS,
    )

    val RENTAL_CATEGORIES: List<StreamingCategorySpec> = STANDARD_CATEGORIES + StreamingCategorySpec.RENTALS

    val services: List<StreamingServiceSpec> = listOf(
        StreamingServiceSpec(
            slug = "hbomax",
            displayName = "HBO Max",
            baseChannelId = -1000L,
            packages = listOf("com.wbd.stream", "com.hbo.hbonow", "com.hbo.hbomax"),
            tmdbProviders = "1899|384",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "paramount",
            displayName = "Paramount+",
            baseChannelId = -1010L,
            packages = listOf("com.cbs.ott", "com.cbs.ca"),
            tmdbProviders = "531|2303",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "disneyplus",
            displayName = "Disney+",
            baseChannelId = -1020L,
            packages = listOf("com.disney.disneyplus", "in.startv.hotstar"),
            tmdbProviders = "337",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "hulu",
            displayName = "Hulu",
            baseChannelId = -1030L,
            packages = listOf("com.hulu.livingroomplus", "com.hulu.plus"),
            tmdbProviders = "15",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "appletv",
            displayName = "Apple TV+",
            baseChannelId = -1040L,
            packages = listOf("com.apple.atve.androidtv.appletv"),
            tmdbProviders = "350",
            monetizationTypes = "flatrate",
            rentalProviders = "2",
            categories = RENTAL_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "netflix",
            displayName = "Netflix",
            baseChannelId = -1050L,
            packages = listOf("com.netflix.ninja"),
            tmdbProviders = "8",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "peacock",
            displayName = "Peacock",
            baseChannelId = -1060L,
            packages = listOf("com.peacocktv.peacockandroid"),
            tmdbProviders = "386|387",
            monetizationTypes = "flatrate|free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "primevideo",
            displayName = "Prime Video",
            baseChannelId = -1070L,
            packages = listOf("com.amazon.amazonvideo.livingroom"),
            tmdbProviders = "9|119",
            monetizationTypes = "flatrate",
            rentalProviders = "10",
            categories = RENTAL_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "googleplay",
            displayName = "Google Play Movies & TV",
            baseChannelId = -1080L,
            packages = listOf("com.google.android.videos"),
            tmdbProviders = "3",
            monetizationTypes = "rent|buy",
            rentalProviders = "3",
            categories = RENTAL_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "tubi",
            displayName = "Tubi",
            baseChannelId = -1090L,
            packages = listOf("com.tubitv"),
            tmdbProviders = "73",
            monetizationTypes = "free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "plutotv",
            displayName = "Pluto TV",
            baseChannelId = -1100L,
            packages = listOf("tv.pluto.android"),
            tmdbProviders = "300",
            monetizationTypes = "free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "rokuchannel",
            displayName = "The Roku Channel",
            baseChannelId = -1110L,
            packages = listOf("com.roku.web.trc"),
            tmdbProviders = "207",
            monetizationTypes = "free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "xumo",
            displayName = "Xumo Play",
            baseChannelId = -1120L,
            packages = listOf("com.xumo.tv"),
            tmdbProviders = "1963",
            monetizationTypes = "free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "freeplay",
            displayName = "Google TV Freeplay",
            baseChannelId = -1130L,
            packages = emptyList(),
            tmdbProviders = "73|300|207|1963|235",
            monetizationTypes = "free|ads",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "discoveryplus",
            displayName = "Discovery+",
            baseChannelId = -1140L,
            packages = listOf("com.discovery.discoveryplus.androidtv", "com.discovery.discoveryplus.mobile"),
            tmdbProviders = "520|524",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
        StreamingServiceSpec(
            slug = "skyshowtime",
            displayName = "SkyShowtime",
            baseChannelId = -1150L,
            packages = listOf("com.skyshowtime.skyshowtime.google"),
            tmdbProviders = "1773",
            monetizationTypes = "flatrate",
            categories = STANDARD_CATEGORIES,
        ),
    )

    val servicesAlphabetical: List<StreamingServiceSpec> =
        services.sortedBy { it.displayName.lowercase(Locale.US) }

    val allChannels: List<StreamingChannelSpec> =
        services.flatMap { service -> service.categories.map { cat -> StreamingChannelSpec(service, cat) } }

    val byId: Map<Long, StreamingChannelSpec> = allChannels.associateBy { it.channelId }

    val defaultCombinedChannels: List<StreamingChannelSpec> =
        services.flatMap { service ->
            listOf(
                StreamingCategorySpec.NEW_AND_TRENDING,
                StreamingCategorySpec.TOP_MOVIES,
                StreamingCategorySpec.TOP_SHOWS,
            ).filter { it in service.categories }.map { cat -> StreamingChannelSpec(service, cat) }
        }

    val defaultCombinedChannelIds: Set<Long> = defaultCombinedChannels.map { it.channelId }.toSet()
}
