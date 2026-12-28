package tv.lounge.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamingCatalogTest {

    @Test
    fun traktWatchlistActionParsesNuvioUrisAndTmdbIds() {
        assertEquals(
            "watchlist:add:movie:tmdb:693134",
            traktWatchlistAction("combined:movie:tmdb:hbomax:new:movie:693134", "nuvio://detail/movie/tmdb:693134"),
        )
        assertEquals(
            "watchlist:add:show:tmdb:1396",
            traktWatchlistAction("combined:show:tmdb:netflix:shows:tv:1396", "nuvio://detail/series/tmdb:1396"),
        )
        assertEquals(
            "watchlist:add:show:imdb:tt0903747",
            traktWatchlistAction("preview:42", "nuvio://detail/series/tt0903747"),
        )
        assertEquals(
            "watchlist:add:movie:imdb:tt0816692",
            traktWatchlistAction("preview:wl:wn:1", "nuvio://detail/movie/tt0816692"),
        )
        // Fallback from TMDB item ID when URI is absent or non-Nuvio
        assertEquals(
            "watchlist:add:movie:tmdb:603",
            traktWatchlistAction("tmdb:hbomax:featured:movie:603", "open:tmdb:hbomax:featured:movie:603"),
        )
        assertEquals(
            "watchlist:add:show:tmdb:94997",
            traktWatchlistAction("combined:show:tmdb:hbomax:new:tv:94997", null),
        )
        // Non-streaming / unsupported items return null
        assertNull(traktWatchlistAction("app:com.netflix.ninja", "launch:com.netflix.ninja"))
        assertNull(traktWatchlistAction("preview:55", "https://youtube.com/watch?v=123"))
        assertNull(traktWatchlistAction("tmdb:netflix:movies:movie:0", "nuvio://detail/movie/tmdb:0"))
    }
}
