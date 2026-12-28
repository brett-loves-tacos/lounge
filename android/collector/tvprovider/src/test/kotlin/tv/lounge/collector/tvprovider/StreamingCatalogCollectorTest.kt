package tv.lounge.collector.tvprovider

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import tv.lounge.core.ProgramKind
import tv.lounge.core.WatchNextType
import tv.lounge.platform.StreamingCatalogSpecs
import tv.lounge.platform.StreamingCategorySpec
import java.io.IOException
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class StreamingCatalogCollectorTest {

    @Test
    fun specsCoverAllSixteenServicesWithUniqueChannelIds() {
        assertEquals(16, StreamingCatalogSpecs.services.size)
        val expectedNames = setOf(
            "Apple TV+", "Discovery+", "Disney+", "Google Play Movies & TV", "Google TV Freeplay",
            "HBO Max", "Hulu", "Netflix", "Paramount+", "Peacock", "Pluto TV", "Prime Video",
            "SkyShowtime", "The Roku Channel", "Tubi", "Xumo Play",
        )
        assertEquals(expectedNames, StreamingCatalogSpecs.services.map { it.displayName }.toSet())
        // 13 services * 5 categories + 3 rental services * 6 categories = 83 unique channels
        assertEquals(83, StreamingCatalogSpecs.allChannels.size)
        assertEquals(83, StreamingCatalogSpecs.byId.size)
        assertTrue(StreamingCatalogSpecs.byId.keys.all { it < 0L })
    }

    @Test
    fun fetchesMovieOnlyShowOnlyRentalAndFreeAdSupportedCategories() = runBlocking {
        val seenRequests = mutableListOf<Pair<String, String?>>()
        val client = StreamingCatalogClient(
            isPackageInstalled = { false },
            httpGet = { url, bearer ->
                synchronized(seenRequests) { seenRequests += url to bearer }
                val mediaType = if ("/discover/movie" in url) "movie" else "tv"
                val provider = url.substringAfter("with_watch_providers=").substringBefore('&')
                val body = if (mediaType == "movie") {
                    """
                    {"results":[
                      {"id":101,"title":"Movie $provider","poster_path":"/p1.jpg","backdrop_path":"/b1.jpg","release_date":"2025-05-01","genre_ids":[28,18],"overview":"Movie overview"}
                    ]}
                    """.trimIndent()
                } else {
                    """
                    {"results":[
                      {"id":202,"name":"Show $provider","poster_path":"/p2.jpg","backdrop_path":"/b2.jpg","first_air_date":"2024-11-10","genre_ids":[10765,18],"overview":"Show overview"}
                    ]}
                    """.trimIndent()
                }
                HttpResponse(200, body)
            },
            todayProvider = { LocalDate.of(2026, 12, 27) },
        )

        val appleTopMovies = StreamingCatalogSpecs.allChannels.first { it.service.slug == "appletv" && it.category == StreamingCategorySpec.TOP_MOVIES }
        val netflixTopShows = StreamingCatalogSpecs.allChannels.first { it.service.slug == "netflix" && it.category == StreamingCategorySpec.TOP_SHOWS }
        val primeRentals = StreamingCatalogSpecs.allChannels.first { it.service.slug == "primevideo" && it.category == StreamingCategorySpec.RENTALS }
        val tubiFeatured = StreamingCatalogSpecs.allChannels.first { it.service.slug == "tubi" && it.category == StreamingCategorySpec.FEATURED }

        val res = client.fetchChannels(listOf(appleTopMovies, netflixTopShows, primeRentals, tubiFeatured), "v3_secret_key", "us")
        assertEquals(4, res.size)
        // Top Movies = 1 request, Top Shows = 1 request, Rentals = 2 requests, Featured = 2 requests -> 6 total
        assertEquals(6, seenRequests.size)
        assertTrue(seenRequests.all { (url, bearer) -> bearer == null && "api_key=v3_secret_key" in url && "watch_region=US" in url })

        assertTrue(seenRequests.any { (url, _) -> "/discover/movie" in url && "with_watch_providers=350" in url })
        assertTrue(seenRequests.any { (url, _) -> "/discover/tv" in url && "with_watch_providers=8" in url })
        assertTrue(seenRequests.any { (url, _) -> "with_watch_providers=10" in url && "with_watch_monetization_types=rent%7Cbuy" in url })
        assertTrue(seenRequests.any { (url, _) -> "with_watch_providers=73" in url && "with_watch_monetization_types=free%7Cads" in url })

        val movieItem = res[appleTopMovies.channelId]!!.single()
        assertEquals("Movie", movieItem.subtitle)
        assertEquals("", movieItem.pkg)
        assertEquals("nuvio://detail/movie/tmdb:101", movieItem.intentUri)

        val showItem = res[netflixTopShows.channelId]!!.single()
        assertEquals("Series", showItem.subtitle)
        assertEquals("nuvio://detail/series/tmdb:202", showItem.intentUri)

        // Also verify v4 Bearer token handling
        seenRequests.clear()
        client.fetchChannels(listOf(appleTopMovies), "eyJhbGciOiJIUzI1NiJ9.payload.sig", "GB")
        assertTrue(seenRequests.all { (url, bearer) -> bearer == "eyJhbGciOiJIUzI1NiJ9.payload.sig" && "api_key=" !in url && "watch_region=GB" in url })
    }

    @Test
    fun syncFetchesOnlyEnabledChannelsAndCachesPerChannel() = runBlocking {
        val fetchedUrls = mutableListOf<String>()
        var shouldFail = false
        var failWithAuth = false
        val client = StreamingCatalogClient(
            isPackageInstalled = { false },
            httpGet = { url, _ ->
                synchronized(fetchedUrls) { fetchedUrls += url }
                if (failWithAuth) HttpResponse(401, """{"status_message":"Invalid API key"}""")
                else if (shouldFail) throw IOException("offline")
                else HttpResponse(200, """{"results":[{"id":1,"title":"Dune","name":"Dune","poster_path":"/d.jpg"}]}""")
            },
        )
        var now = 1_000_000L
        val collector = StreamingCatalogCollector(client) { now }

        val hboFeatured = -1001L
        val netflixTopMovies = -1054L

        // No enabled channels -> zero TMDB requests
        collector.sync("good-key", "US", emptySet())
        assertTrue(fetchedUrls.isEmpty())
        assertEquals(0, collector.status.value.channelCount)

        // Enable 1 channel -> fetches only that channel
        collector.sync("good-key", "US", setOf(hboFeatured))
        assertEquals(2, fetchedUrls.size) // movie + tv for Featured
        assertEquals(1, collector.status.value.channelCount)
        assertNull(collector.status.value.error)

        // Enable a 2nd channel -> fetches ONLY the newly enabled channel (1 request for Top Movies)
        fetchedUrls.clear()
        collector.sync("good-key", "US", setOf(hboFeatured, netflixTopMovies))
        assertEquals(1, fetchedUrls.size)
        assertEquals(2, collector.status.value.channelCount)

        // Cached within TTL -> zero requests even if network would fail
        fetchedUrls.clear()
        shouldFail = true
        collector.sync("good-key", "US", setOf(hboFeatured, netflixTopMovies), force = false)
        assertTrue(fetchedUrls.isEmpty())
        assertNull(collector.status.value.error)

        // Forced refresh when offline keeps previously fetched items
        val beforeCount = collector.items.value.size
        collector.sync("good-key", "US", setOf(hboFeatured, netflixTopMovies), force = true)
        assertEquals("Couldn't reach TMDB right now.", collector.status.value.error)
        assertEquals(beforeCount, collector.items.value.size)

        // Auth failure with a new key clears items and surfaces message
        failWithAuth = true
        collector.sync("bad-key", "US", setOf(hboFeatured), force = true)
        assertNotNull(collector.status.value.error)
        assertTrue(collector.status.value.error!!.contains("TMDB refused"))
        assertTrue(collector.items.value.isEmpty())
    }

    @Test
    fun watchlistSynthesisAndCatalogDraftsPreserveNuvioLinks() {
        val wnWatchlist = TvProviderCollector.Draft(
            id = "wn:com.disney.disneyplus:andor",
            kind = ProgramKind.WATCH_NEXT,
            pkg = "com.disney.disneyplus",
            title = "Andor",
            subtitle = null,
            season = null,
            episode = null,
            watchNextType = WatchNextType.WATCHLIST,
            positionMs = null,
            durationMs = null,
            engagedMs = 5000L,
            posterUri = "https://img/andor.jpg",
            posterIsPortrait = true,
            thumbnailUri = null,
            logoUri = null,
            intentUri = "https://www.disneyplus.com/series/andor",
        )
        val previews = TvProviderCollector.watchlistPreviews(listOf(wnWatchlist))
        assertEquals(1, previews.size)
        assertEquals(ProgramKind.PREVIEW, previews[0].kind)
        assertEquals("Watchlist", previews[0].channelName)
        assertTrue((previews[0].channelId ?: 0L) < -1_000_000L)
        assertEquals("https://www.disneyplus.com/series/andor", previews[0].intentUri)

        val catalog = listOf(
            ExternalPreview(
                id = "tmdb:disneyplus:featured:tv:83867",
                pkg = "com.disney.disneyplus",
                title = "  Andor ",
                subtitle = "Series",
                posterUri = "https://image.tmdb.org/t/p/w500/a.jpg",
                thumbnailUri = null,
                intentUri = StreamingCatalogClient.nuvioDetailUri("tv", 83867),
                channelId = -1021L,
                channelName = "Disney+: Featured",
                weight = 1000,
                year = 2022,
                genres = listOf("Sci-Fi & Fantasy"),
                summary = null,
            ),
        )
        val enriched = TvProviderCollector.enrichCatalogDrafts(catalog, listOf(wnWatchlist))
        assertEquals(1, enriched.size)
        assertEquals("nuvio://detail/series/tmdb:83867", enriched[0].intentUri)
        assertTrue(enriched[0].posterIsPortrait)
    }

    @Test
    fun snapshotsEmitCatalogRecordsEvenWithoutTvListingsPermission() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val fakeArtwork = object : TvArtwork {
            override fun cached(uri: String, allowStale: Boolean): String? = null
            override suspend fun fetch(uri: String): String? = null
            override fun prune(keep: Collection<String>) = Unit
        }
        val collector = TvProviderCollector(context, fakeArtwork)
        val catalog = listOf(
            ExternalPreview(
                id = "tmdb:hbomax:featured:tv:100088",
                pkg = "com.wbd.stream",
                title = "The Last of Us",
                subtitle = "Series",
                posterUri = null,
                thumbnailUri = null,
                intentUri = StreamingCatalogClient.nuvioDetailUri("tv", 100088),
                channelId = -1001L,
                channelName = "HBO Max: Featured",
                weight = 1000,
                year = 2023,
                genres = listOf("Drama"),
                summary = null,
            ),
        )
        val requests = Channel<Set<Long>>(Channel.CONFLATED).apply { trySend(emptySet()) }
        val emitted = collector.snapshots(requests.receiveAsFlow(), flowOf(catalog)).first()
        requests.close()

        assertEquals(1, emitted.size)
        assertEquals("HBO Max: Featured", emitted[0].channelName)
        assertEquals(-1001L, emitted[0].channelId)
        assertEquals(ProgramKind.PREVIEW, emitted[0].kind)
        assertEquals("The Last of Us", emitted[0].title)
        assertEquals("nuvio://detail/series/tmdb:100088", emitted[0].intentUri)
    }
}
