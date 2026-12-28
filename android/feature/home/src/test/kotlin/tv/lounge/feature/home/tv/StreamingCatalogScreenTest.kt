package tv.lounge.feature.home.tv

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tv.lounge.core.Tile
import tv.lounge.core.TileKind
import tv.lounge.design.LoungeTheme
import tv.lounge.feature.home.R
import tv.lounge.feature.home.menuItemsFor
import tv.lounge.platform.CombinedCatalogItem
import tv.lounge.platform.StreamingMediaKind

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class StreamingCatalogScreenTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun rendersGridFiltersByServiceAndSearchHandlesBackAndOpensItem() {
        val opened = mutableListOf<String>()
        var closed = 0
        val items = listOf(
            CombinedCatalogItem(
                id = "m1",
                mediaKind = StreamingMediaKind.MOVIES,
                title = "Dune: Part Two",
                subtitle = "Movie",
                posterUri = null,
                posterPath = null,
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:693134",
                releaseDate = "2026-11-10",
                year = 2026,
                genres = listOf("Sci-Fi"),
                summary = null,
                services = listOf("HBO Max"),
                weight = 1000,
            ),
            CombinedCatalogItem(
                id = "m2",
                mediaKind = StreamingMediaKind.MOVIES,
                title = "The Fallout",
                subtitle = "Movie",
                posterUri = null,
                posterPath = null,
                thumbnailUri = null,
                intentUri = "nuvio://detail/movie/tmdb:795514",
                releaseDate = "2026-09-01",
                year = 2026,
                genres = listOf("Drama"),
                summary = null,
                services = listOf("Netflix"),
                weight = 990,
            ),
        )

        rule.setContent {
            LoungeTheme {
                StreamingCatalogScreen(
                    mediaKind = StreamingMediaKind.MOVIES,
                    items = items,
                    visibleState = MutableTransitionState(true),
                    onOpenItem = { opened += it.intentUri },
                    onClose = { closed++ },
                    posterPathLoader = { null },
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Movies").assertIsDisplayed()
        rule.onNodeWithText("2 movies · Newest first").assertIsDisplayed()
        rule.onNodeWithText("Dune: Part Two (2026)").assertIsDisplayed()
        rule.onNodeWithText("The Fallout (2026)").assertIsDisplayed()

        // Click first movie -> opens Nuvio URI
        rule.onNode(hasContentDescription("Dune: Part Two", substring = true)).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("nuvio://detail/movie/tmdb:693134"), opened)

        // Cycle service filter pill from All services -> HBO Max
        rule.onNode(hasContentDescription("All services", substring = true)).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNodeWithText("1 of 2 movie · HBO Max").assertIsDisplayed()
        rule.onNodeWithText("The Fallout (2026)").assertDoesNotExist()

        // Back clears service filter first (doesn't close yet)
        rule.onRoot().performKeyInput { pressKey(Key.Back) }
        rule.waitForIdle()
        assertEquals(0, closed)
        rule.onNodeWithText("The Fallout (2026)").assertIsDisplayed()

        // Search narrows items, Back clears query, next Back closes
        rule.onNode(hasSetTextAction()).performTextInput("fallout")
        rule.waitForIdle()
        rule.onNodeWithText("Dune: Part Two (2026)").assertDoesNotExist()
        rule.onNodeWithText("The Fallout (2026)").assertIsDisplayed()

        rule.onRoot().performKeyInput { pressKey(Key.Back) }
        rule.waitForIdle()
        assertEquals(0, closed)

        rule.onRoot().performKeyInput { pressKey(Key.Back) }
        rule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun menuItemsIncludeTraktWatchlistForHomeRowsAndCatalogOverlay() {
        var added = 0
        val tile = Tile(
            id = "tmdb:hbomax:new:movie:693134",
            kind = TileKind.POSTER,
            title = "Dune: Part Two",
            subtitle = "Movie",
            artworkPath = null,
            iconPath = null,
            lightArgb = 0xFFE8C99Bu,
            progress = null,
            badge = null,
            action = "open:tmdb:hbomax:new:movie:693134",
            pinned = false,
            stagePinned = false,
            borrowedArt = false,
            artTitle = null,
            openedRank = null,
            installedRank = null,
            provider = null,
            providerName = null,
        )

        val catalogMenu = menuItemsFor(
            tile = tile,
            rowId = "catalog",
            rowTitle = null,
            isPinned = false,
            canMoveLeft = false,
            canMoveRight = false,
            isStagePinned = false,
            onHide = {},
            onShow = {},
            onHideAllFrom = {},
            onHideRow = {},
            onPin = {},
            onUnpin = {},
            onMoveLeft = {},
            onMoveRight = {},
            onPinStage = {},
            onUnpinStage = {},
            onAppInfo = {},
            onUninstall = {},
            onPlay = {},
            onDismissNotice = {},
            onGuide = {},
            onAddToTraktWatchlist = { added++ },
        )
        assertEquals(1, catalogMenu.size)
        assertEquals(R.string.tile_menu_trakt_watchlist, catalogMenu.first().label)
        catalogMenu.first().onSelect()
        assertEquals(1, added)

        val homeMenu = menuItemsFor(
            tile = tile,
            rowId = "channel:-1901",
            rowTitle = "Movies",
            isPinned = false,
            canMoveLeft = false,
            canMoveRight = false,
            isStagePinned = false,
            onHide = {},
            onShow = {},
            onHideAllFrom = {},
            onHideRow = {},
            onPin = {},
            onUnpin = {},
            onMoveLeft = {},
            onMoveRight = {},
            onPinStage = {},
            onUnpinStage = {},
            onAppInfo = {},
            onUninstall = {},
            onPlay = {},
            onDismissNotice = {},
            onGuide = {},
            onAddToTraktWatchlist = { added++ },
        )
        assertTrue(homeMenu.any { it.label == R.string.tile_menu_trakt_watchlist })
        assertTrue(homeMenu.any { it.label == tv.lounge.design.R.string.common_hide })
    }
}
