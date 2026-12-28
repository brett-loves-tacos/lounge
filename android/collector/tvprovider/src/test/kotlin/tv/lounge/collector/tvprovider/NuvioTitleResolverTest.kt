package tv.lounge.collector.tvprovider

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import tv.lounge.core.ProgramKind
import tv.lounge.core.WatchNextType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NuvioTitleResolverTest {

    @Test
    fun resolvesViaTmdbForMovieSeriesAndMultiAndCachesHitsAndMisses() = runBlocking {
        var calls = 0
        var key = "v3_key"
        val resolver = NuvioTitleResolver(
            tmdbApiKey = { key },
            httpGet = { url, bearer ->
                calls++
                when {
                    "/search/movie" in url -> {
                        assertNull(bearer)
                        assertTrue("api_key=v3_key" in url)
                        HttpResponse(200, """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-30"}]}""")
                    }
                    "/search/tv" in url -> {
                        assertEquals("eyJ.bearer.tok", bearer)
                        HttpResponse(200, """{"results":[{"id":100088,"name":"The Last of Us","first_air_date":"2023-01-15"}]}""")
                    }
                    "/search/multi" in url -> {
                        HttpResponse(200, """{"results":[{"id":83867,"media_type":"tv","name":"Andor","first_air_date":"2022-09-21"}]}""")
                    }
                    else -> HttpResponse(404, "")
                }
            },
        )

        assertEquals("nuvio://detail/movie/tmdb:603", resolver.resolve("The Matrix", 1999, "movie"))
        // Second call uses cache (no extra HTTP call)
        assertEquals("nuvio://detail/movie/tmdb:603", resolver.resolve("The Matrix", 1999, "movie"))
        assertEquals(1, calls)

        key = "eyJ.bearer.tok"
        assertEquals("nuvio://detail/series/tmdb:100088", resolver.resolve("The Last of Us: Season 2", 2023, "series"))
        assertEquals("nuvio://detail/series/tmdb:83867", resolver.resolve("Andor (2022)", null, null))
        assertEquals(3, calls)

        // Unrelated promo card returns null and caches the miss
        assertNull(resolver.resolve("Browse All Live", null, null))
        val afterMiss = calls
        assertNull(resolver.resolve("Browse All Live", null, null))
        assertEquals(afterMiss, calls)
    }

    @Test
    fun fallsBackToCinemetaWhenNoTmdbKey() = runBlocking {
        var calls = 0
        val resolver = NuvioTitleResolver(
            tmdbApiKey = { "" },
            httpGet = { url, _ ->
                calls++
                when {
                    "/catalog/series/top/search=Breaking%20Bad.json" in url ->
                        HttpResponse(200, """{"metas":[{"id":"tt0903747","name":"Breaking Bad","releaseInfo":"2008–2013"}]}""")
                    "/catalog/movie/top/search=Inception.json" in url ->
                        HttpResponse(200, """{"metas":[{"id":"tt1375666","name":"Inception","releaseInfo":"2010"}]}""")
                    else -> HttpResponse(200, """{"metas":[]}""")
                }
            },
        )

        assertEquals("nuvio://detail/series/tt0903747", resolver.resolve("Breaking Bad", 2008, "series"))
        assertEquals("nuvio://detail/movie/tt1375666", resolver.resolve("Inception", 2010, "movie"))
        assertEquals(2, calls)
    }

    @Test
    fun checksEligibilityAndMediaKindCorrectly() {
        assertTrue(TvProviderCollector.isNuvioEligible("com.amazon.amazonvideo.livingroom", TvContractCompat.PreviewPrograms.TYPE_MOVIE))
        assertTrue(TvProviderCollector.isNuvioEligible("com.netflix.ninja", TvContractCompat.PreviewPrograms.TYPE_TV_SERIES))
        assertFalse(TvProviderCollector.isNuvioEligible("com.google.android.youtube.tv", TvContractCompat.PreviewPrograms.TYPE_CLIP))
        assertFalse(TvProviderCollector.isNuvioEligible("org.smarttube.stable", TvContractCompat.PreviewPrograms.TYPE_MOVIE))
        assertFalse(TvProviderCollector.isNuvioEligible("com.spotify.tv.android", TvContractCompat.PreviewPrograms.TYPE_TRACK))
        assertFalse(TvProviderCollector.isNuvioEligible("com.disney.disneyplus", TvContractCompat.PreviewPrograms.TYPE_CLIP))
        assertFalse(TvProviderCollector.isNuvioEligible("com.netflix.ninja", TvContractCompat.PreviewPrograms.TYPE_GAME))

        assertEquals("movie", TvProviderCollector.mediaKindOf(TvContractCompat.PreviewPrograms.TYPE_MOVIE, null, null))
        assertEquals("series", TvProviderCollector.mediaKindOf(TvContractCompat.PreviewPrograms.TYPE_TV_SERIES, null, null))
        assertEquals("series", TvProviderCollector.mediaKindOf(-1, "1", null))
        assertNull(TvProviderCollector.mediaKindOf(-1, null, null))
    }

    @Test
    fun rewritesEnabledPreviewAndWatchlistItemsWhenNuvioInstalled() = runBlocking {
        val channels = listOf(
            arrayOf<Any?>(10L, "com.amazon.amazonvideo.livingroom", TvContractCompat.Channels.TYPE_PREVIEW, 1, "Recommended"),
            arrayOf<Any?>(20L, "com.netflix.ninja", TvContractCompat.Channels.TYPE_PREVIEW, 1, "Trending"),
        )
        val previews = listOf(
            arrayOf<Any?>(100L, 10L, "com.amazon.amazonvideo.livingroom", "Fallout", 1, TvContractCompat.PreviewPrograms.TYPE_TV_SERIES, "prime://fallout"),
            arrayOf<Any?>(200L, 20L, "com.netflix.ninja", "Disabled Show", 1, TvContractCompat.PreviewPrograms.TYPE_TV_SERIES, "nflx://disabled"),
        )
        val watchNext = listOf(
            arrayOf<Any?>(300L, "com.disney.disneyplus", "Andor", 1, "andor-1", TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST, "disney://andor"),
            arrayOf<Any?>(301L, "com.netflix.ninja", "Resumed Show", 1, "res-1", TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE, "nflx://resume"),
        )

        val fakeResolver = object : NuvioLinkResolver {
            override fun cached(title: String, year: Int?, mediaKind: String?): String? = null
            override fun isResolved(title: String, year: Int?, mediaKind: String?): Boolean = false
            override suspend fun resolve(title: String, year: Int?, mediaKind: String?): String? = when (title) {
                "Fallout" -> "nuvio://detail/series/tt12637874"
                "Andor" -> "nuvio://detail/series/tt9253284"
                "Disabled Show" -> "nuvio://detail/series/tt999"
                "Resumed Show" -> "nuvio://detail/series/tt888"
                else -> null
            }
        }

        val collector = fixture(channels, previews, watchNext, fakeResolver, nuvioInstalled = true)
        val requests = Channel<Set<Long>>(Channel.CONFLATED).apply {
            trySend(setOf(10L, TvProviderCollector.watchlistChannelId("com.disney.disneyplus")))
        }
        val emitted = withTimeout(5_000) {
            collector.snapshots(requests.receiveAsFlow(), flowOf(emptyList())).take(2).toList()
        }
        requests.close()

        val updated = emitted.last()
        val fallout = updated.first { it.kind == ProgramKind.PREVIEW && it.title == "Fallout" }
        assertEquals("nuvio://detail/series/tt12637874", fallout.intentUri)

        val disabled = updated.first { it.kind == ProgramKind.PREVIEW && it.title == "Disabled Show" }
        assertEquals("nflx://disabled", disabled.intentUri)

        val wlWatchNext = updated.first { it.kind == ProgramKind.WATCH_NEXT && it.watchNextType == WatchNextType.WATCHLIST }
        assertEquals("nuvio://detail/series/tt9253284", wlWatchNext.intentUri)

        val wlChannel = updated.first { it.kind == ProgramKind.PREVIEW && it.channelName == "Watchlist" }
        assertEquals("nuvio://detail/series/tt9253284", wlChannel.intentUri)

        val resumed = updated.first { it.kind == ProgramKind.WATCH_NEXT && it.watchNextType == WatchNextType.CONTINUE }
        assertEquals("nflx://resume", resumed.intentUri)

        // When Nuvio is not installed, original intent URIs are preserved.
        val noNuvio = fixture(channels, previews, watchNext, fakeResolver, nuvioInstalled = false)
        val noNuvioReqs = Channel<Set<Long>>(Channel.CONFLATED).apply { trySend(setOf(10L)) }
        val untouched = withTimeout(5_000) {
            noNuvio.snapshots(noNuvioReqs.receiveAsFlow(), flowOf(emptyList())).first()
        }
        noNuvioReqs.close()
        assertEquals("prime://fallout", untouched.first { it.kind == ProgramKind.PREVIEW && it.title == "Fallout" }.intentUri)
        assertEquals("disney://andor", untouched.first { it.kind == ProgramKind.WATCH_NEXT && it.watchNextType == WatchNextType.WATCHLIST }.intentUri)
    }

    private fun fixture(
        channels: List<Array<Any?>>,
        previews: List<Array<Any?>>,
        watchNext: List<Array<Any?>>,
        resolver: NuvioLinkResolver,
        nuvioInstalled: Boolean,
    ): TvProviderCollector {
        val base = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(base).grantPermissions(TvContractCompat.PERMISSION_READ_TV_LISTINGS)
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
                return when {
                    uri == TvContractCompat.Channels.CONTENT_URI ->
                        MatrixCursor(arrayOf("_id", "package_name", "type", "browsable", "display_name")).apply {
                            channels.forEach { addRow(it) }
                        }
                    uri.path == TvContractCompat.PreviewPrograms.CONTENT_URI.path ->
                        MatrixCursor(arrayOf("_id", "channel_id", "package_name", "title", "browsable", "type", "intent_uri")).apply {
                            val chId = uri.getQueryParameter("channel")?.toLongOrNull()
                            previews.filter { chId == null || it[1] == chId }.forEach { addRow(it) }
                        }
                    uri == TvContractCompat.WatchNextPrograms.CONTENT_URI ->
                        MatrixCursor(arrayOf("_id", "package_name", "title", "browsable", "internal_provider_id", "watch_next_type", "intent_uri")).apply {
                            watchNext.forEach { addRow(it) }
                        }
                    else -> MatrixCursor(arrayOf("_id"))
                }
            }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
        }
        provider.attachInfo(base, android.content.pm.ProviderInfo().apply { authority = TvContractCompat.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(TvContractCompat.AUTHORITY, provider)
        val contentResolver = base.contentResolver
        val ctx = object : ContextWrapper(base) {
            override fun getContentResolver() = contentResolver
            override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_GRANTED
        }
        val fakeArtwork = object : TvArtwork {
            override fun cached(uri: String, allowStale: Boolean): String? = null
            override suspend fun fetch(uri: String): String? = null
            override fun prune(keep: Collection<String>) = Unit
        }
        return TvProviderCollector(ctx, fakeArtwork, resolver, isNuvioInstalled = { nuvioInstalled })
    }
}
