package tv.lounge.collector.tvprovider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import tv.lounge.core.ProgramKind
import tv.lounge.platform.COMBINED_MOVIES_CHANNEL_ID
import tv.lounge.platform.COMBINED_ROW_PREVIEW_LIMIT
import tv.lounge.platform.COMBINED_SHOWS_CHANNEL_ID
import tv.lounge.platform.StreamingCatalogSpecs
import tv.lounge.platform.StreamingMediaKind
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CombinedCatalogTest {

    @Test
    fun syncFallsBackToDefaultCombinedChannelsWhenNoneEnabledInCombinedMode() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val client = StreamingCatalogClient(
            isPackageInstalled = { false },
            httpGet = { url, _ ->
                requestedUrls += url
                val isTv = url.contains("/discover/tv")
                val body = if (isTv) {
                    """{"results":[{"id":501,"name":"Combined Show","first_air_date":"2026-11-20","poster_path":"/s.jpg","backdrop_path":"/sb.jpg","overview":"Show summary","genre_ids":[18]}]}"""
                } else {
                    """{"results":[{"id":101,"title":"Combined Movie","release_date":"2026-12-01","poster_path":"/m.jpg","backdrop_path":"/mb.jpg","overview":"Movie summary","genre_ids":[28]}]}"""
                }
                HttpResponse(200, body)
            },
            todayProvider = { LocalDate.of(2026, 12, 15) },
        )
        val collector = StreamingCatalogCollector(client)

        collector.sync(apiKey = "key", region = "US", enabledChannelIds = emptySet(), combineMode = true)
        val items = collector.items.value

        assertTrue(requestedUrls.isNotEmpty())
        assertEquals(StreamingCatalogSpecs.defaultCombinedChannelIds, items.map { it.channelId }.toSet())
        val movie = items.first { it.mediaType == "movie" }
        assertEquals("2026-12-01", movie.releaseDate)
        assertEquals(101L, movie.tmdbId)
        assertTrue(movie.serviceName.isNotBlank())
    }

    @Test
    fun buildCombinedCatalogSeparatesMoviesAndShowsDeduplicatesAndSortsNewestFirst() {
        val external = listOf(
            ExternalPreview(
                id = "tmdb:hbomax:new:movie:100",
                pkg = "",
                title = "Newer Movie",
                subtitle = "Movie",
                posterUri = "https://image.tmdb.org/t/p/w500/100.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:100",
                channelId = -1003L,
                channelName = "HBO Max: New & Trending",
                weight = 990,
                year = 2026,
                genres = listOf("Drama"),
                summary = "Desc",
                mediaType = "movie",
                tmdbId = 100L,
                releaseDate = "2026-12-10",
                serviceName = "HBO Max",
            ),
            ExternalPreview(
                id = "tmdb:netflix:movies:movie:100",
                pkg = "",
                title = "Newer Movie",
                subtitle = "Movie",
                posterUri = "https://image.tmdb.org/t/p/w500/100.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:100",
                channelId = -1054L,
                channelName = "Netflix: Top Movies",
                weight = 1000,
                year = 2026,
                genres = listOf("Drama"),
                summary = "Desc",
                mediaType = "movie",
                tmdbId = 100L,
                releaseDate = "2026-12-10",
                serviceName = "Netflix",
            ),
            ExternalPreview(
                id = "tmdb:hulu:movies:movie:200",
                pkg = "",
                title = "Older Exact Movie",
                subtitle = "Movie",
                posterUri = "https://image.tmdb.org/t/p/w500/200.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:200",
                channelId = -1034L,
                channelName = "Hulu: Top Movies",
                weight = 1000,
                year = 2026,
                genres = emptyList(),
                summary = null,
                mediaType = "movie",
                tmdbId = 200L,
                releaseDate = "2026-10-01",
                serviceName = "Hulu",
            ),
            ExternalPreview(
                id = "tmdb:tubi:movies:movie:300",
                pkg = "",
                title = "Year Only Movie",
                subtitle = "Movie",
                posterUri = null,
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:300",
                channelId = -1094L,
                channelName = "Tubi: Top Movies",
                weight = 900,
                year = 2026,
                genres = emptyList(),
                summary = null,
                mediaType = "movie",
                tmdbId = 300L,
                releaseDate = null,
                serviceName = "Tubi",
            ),
            ExternalPreview(
                id = "tmdb:disneyplus:shows:tv:400",
                pkg = "",
                title = "Combined Show",
                subtitle = "Series",
                posterUri = "https://image.tmdb.org/t/p/w500/400.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/series/tmdb:400",
                channelId = -1025L,
                channelName = "Disney+: Top Shows",
                weight = 950,
                year = 2025,
                genres = listOf("Sci-Fi"),
                summary = null,
                mediaType = "tv",
                tmdbId = 400L,
                releaseDate = "2025-11-15",
                serviceName = "Disney+",
            ),
        )

        val native = listOf(
            TvProviderCollector.Draft(
                id = "preview:99",
                kind = ProgramKind.PREVIEW,
                pkg = "com.disney.disneyplus",
                title = "Older Exact Movie",
                subtitle = "From Disney+ app",
                season = null,
                episode = null,
                watchNextType = tv.lounge.core.WatchNextType.UNKNOWN,
                positionMs = null,
                durationMs = null,
                engagedMs = null,
                posterUri = null,
                posterIsPortrait = true,
                thumbnailUri = null,
                logoUri = null,
                intentUri = "disney://99",
                channelId = 77L,
                channelName = "Featured",
                weight = 500,
                year = 2026,
                mediaKind = "movie",
                resolveToNuvio = true,
            ),
        )

        val combined = TvProviderCollector.buildCombinedCatalog(
            externalCatalog = external,
            nativePreviews = native,
            resolvedLinks = mapOf("preview:99" to "nuvio://detail/movie/tmdb:200"),
            serviceLabelForPackage = { pkg, _ -> if (pkg == "com.disney.disneyplus") "Disney+" else pkg },
        )

        assertEquals(listOf("Newer Movie", "Older Exact Movie", "Year Only Movie"), combined.movies.map { it.title })
        assertEquals(listOf("HBO Max", "Netflix"), combined.movies[0].services)
        assertEquals(listOf("Disney+", "Hulu"), combined.movies[1].services)
        assertEquals(listOf("Combined Show"), combined.shows.map { it.title })
        assertEquals(StreamingMediaKind.SHOWS, combined.shows[0].mediaKind)
    }

    @Test
    fun snapshotsInCombinedModeEmitsTop15AndFullCombinedStateAndRevertsToSeparate() = runBlocking {
        val base = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(base).grantPermissions(TvContractCompat.PERMISSION_READ_TV_LISTINGS)
        val provider = FakeCombinedProvider()
        ShadowContentResolver.registerProviderInternal(TvContractCompat.AUTHORITY, provider)

        val collector = TvProviderCollector(
            context = base,
            artwork = object : TvArtwork {
                override fun cached(uri: String, allowStale: Boolean): String? = null
                override suspend fun fetch(uri: String): String? = null
                override fun prune(keep: Collection<String>) = Unit
            },
            nuvioResolver = object : NuvioLinkResolver {
                override fun cached(title: String, year: Int?, mediaKind: String?): String? = null
                override fun isResolved(title: String, year: Int?, mediaKind: String?): Boolean = true
                override suspend fun resolve(title: String, year: Int?, mediaKind: String?): String? = null
            },
            isNuvioInstalled = { true },
        )

        val externalMovies = (1..20).map { i ->
            ExternalPreview(
                id = "tmdb:netflix:movies:movie:$i",
                pkg = "",
                title = "Movie $i",
                subtitle = "Movie",
                posterUri = "https://image.tmdb.org/t/p/w500/m$i.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:$i",
                channelId = -1054L,
                channelName = "Netflix: Top Movies",
                weight = 1000 - i,
                year = 2026,
                genres = emptyList(),
                summary = null,
                mediaType = "movie",
                tmdbId = i.toLong(),
                releaseDate = "2026-01-%02d".format(i),
                serviceName = "Netflix",
            )
        }
        val externalShows = (1..18).map { i ->
            ExternalPreview(
                id = "tmdb:hulu:shows:tv:$i",
                pkg = "",
                title = "Show $i",
                subtitle = "Series",
                posterUri = "https://image.tmdb.org/t/p/w500/s$i.jpg",
                thumbnailUri = null,
                intentUri = "nuvio://detail/series/tmdb:$i",
                channelId = -1035L,
                channelName = "Hulu: Top Shows",
                weight = 1000 - i,
                year = 2026,
                genres = emptyList(),
                summary = null,
                mediaType = "tv",
                tmdbId = i.toLong(),
                releaseDate = "2026-02-%02d".format(i),
                serviceName = "Hulu",
            )
        }

        val combineFlow = MutableStateFlow(true)
        val recordsFlow = collector.snapshots(
            requests = flowOf(setOf(50L, COMBINED_MOVIES_CHANNEL_ID, COMBINED_SHOWS_CHANNEL_ID)),
            catalog = flowOf(externalMovies + externalShows),
            combineMode = combineFlow,
        )

        val combinedRecords = recordsFlow.first { recs ->
            recs.any { it.channelId == COMBINED_MOVIES_CHANNEL_ID } &&
                recs.any { it.channelId == COMBINED_SHOWS_CHANNEL_ID }
        }

        val movieRow = combinedRecords.filter { it.channelId == COMBINED_MOVIES_CHANNEL_ID }
        val showRow = combinedRecords.filter { it.channelId == COMBINED_SHOWS_CHANNEL_ID }
        assertEquals(COMBINED_ROW_PREVIEW_LIMIT, movieRow.size)
        assertEquals(COMBINED_ROW_PREVIEW_LIMIT, showRow.size)
        assertEquals("Movie 20", movieRow.first().title)
        assertEquals("", movieRow.first().`package`)
        assertEquals("Show 18", showRow.first().title)

        // Non-movie native YouTube channel remains separate; native Disney+ movie merges into Movies (20 + 1 = 21)
        assertTrue(combinedRecords.any { it.channelId == 50L && it.title == "YouTube Video" })
        assertTrue(combinedRecords.none { it.channelId == 51L })
        assertEquals(21, collector.combinedCatalog.value.movies.size)
        assertEquals(18, collector.combinedCatalog.value.shows.size)

        // Switching back to Separate restores separate channels and clears combinedCatalog
        combineFlow.value = false
        val separateRecords = recordsFlow.first { recs ->
            recs.none { it.channelId == COMBINED_MOVIES_CHANNEL_ID } &&
                recs.any { it.channelId == -1054L }
        }
        assertTrue(separateRecords.any { it.channelId == 51L && it.title == "Native Disney Movie" })
        assertTrue(collector.combinedCatalog.value.movies.isEmpty())
    }

    private class FakeCombinedProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val cols = projection ?: PreviewProgram.PROJECTION
            return when {
                uri == TvContractCompat.Channels.CONTENT_URI -> MatrixCursor(Channel.PROJECTION).apply {
                    addRow(channelRow(50L, "com.google.android.youtube.tv", "YouTube"))
                    addRow(channelRow(51L, "com.disney.disneyplus", "Disney+ Picks"))
                }
                uri == TvContractCompat.buildPreviewProgramsUriForChannel(50L) -> MatrixCursor(cols).apply {
                    addRow(previewRow(cols, 5001L, 50L, "com.google.android.youtube.tv", "YouTube Video", TvContractCompat.PreviewPrograms.TYPE_CLIP, null))
                }
                uri == TvContractCompat.buildPreviewProgramsUriForChannel(51L) -> MatrixCursor(cols).apply {
                    addRow(previewRow(cols, 5101L, 51L, "com.disney.disneyplus", "Native Disney Movie", TvContractCompat.PreviewPrograms.TYPE_MOVIE, "2025-05-05"))
                }
                else -> MatrixCursor(cols)
            }
        }

        private fun channelRow(id: Long, pkg: String, name: String): Array<Any?> =
            Channel.PROJECTION.map { col ->
                when (col) {
                    TvContractCompat.Channels._ID -> id
                    TvContractCompat.Channels.COLUMN_PACKAGE_NAME -> pkg
                    TvContractCompat.Channels.COLUMN_TYPE -> TvContractCompat.Channels.TYPE_PREVIEW
                    TvContractCompat.Channels.COLUMN_DISPLAY_NAME -> name
                    TvContractCompat.Channels.COLUMN_BROWSABLE -> 1
                    else -> null
                }
            }.toTypedArray()

        private fun previewRow(cols: Array<out String>, id: Long, chId: Long, pkg: String, title: String, type: Int, releaseDate: String?): Array<Any?> =
            cols.map { col ->
                when (col) {
                    TvContractCompat.PreviewPrograms._ID -> id
                    TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID -> chId
                    TvContractCompat.PreviewPrograms.COLUMN_PACKAGE_NAME -> pkg
                    TvContractCompat.PreviewPrograms.COLUMN_TITLE -> title
                    TvContractCompat.PreviewPrograms.COLUMN_TYPE -> type
                    TvContractCompat.PreviewPrograms.COLUMN_RELEASE_DATE -> releaseDate
                    TvContractCompat.PreviewPrograms.COLUMN_BROWSABLE -> 1
                    TvContractCompat.PreviewPrograms.COLUMN_INTENT_URI -> "app://$pkg/$id"
                    else -> null
                }
            }.toTypedArray()

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
