package tv.lounge.feature.home.tv

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tv.lounge.core.ChannelInfo
import tv.lounge.design.LoungeTheme
import tv.lounge.platform.COMBINED_MOVIES_CHANNEL_ID
import tv.lounge.platform.COMBINED_SHOWS_CHANNEL_ID
import tv.lounge.platform.StreamingCatalogStatus

@RunWith(RobolectricTestRunner::class)
class ChannelsSheetTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun showsGroupedServicesExpandsCategoriesAndTogglesNativeAndStreamingChannels() {
        val nativeToggled = mutableListOf<Long>()
        val streamingToggled = mutableListOf<Pair<Long, Boolean>>()
        val regions = mutableListOf<String>()
        val combineChoices = mutableListOf<Boolean>()
        val allServiceChoices = mutableListOf<Boolean>()
        var refreshed = 0
        val channels = listOf(
            ChannelInfo(id = 42L, name = "SmartTube: Subscriptions", `package` = "org.smarttube.stable", enabled = true, programmes = 18u),
            ChannelInfo(id = -1021L, name = "Disney+: Featured", `package` = "", enabled = true, programmes = 24u),
            ChannelInfo(id = COMBINED_MOVIES_CHANNEL_ID, name = "Movies", `package` = "", enabled = true, programmes = 15u),
            ChannelInfo(id = COMBINED_SHOWS_CHANNEL_ID, name = "Shows", `package` = "", enabled = true, programmes = 15u),
        )

        rule.setContent {
            LoungeTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ChannelsSheet(
                        channels = channels,
                        onToggle = { nativeToggled += it.id },
                        firstFocus = FocusRequester(),
                        enabledStreamingChannels = setOf(-1021L),
                        onToggleStreamingChannel = { id, on -> streamingToggled += id to on },
                        tmdbApiKey = "test-key",
                        tmdbRegion = "US",
                        catalogStatus = StreamingCatalogStatus(configured = true, channelCount = 1),
                        onSaveTmdbApiKey = {},
                        onCycleRegion = { regions += it },
                        onRefresh = { refreshed++ },
                        combineStreamingCatalogs = false,
                        onSetCombineStreamingCatalogs = { combineChoices += it },
                        onSetAllStreamingServices = { allServiceChoices += it },
                    )
                }
            }
        }
        rule.waitForIdle()

        // Native channel renders and toggles; combined Movies/Shows channels are hidden from native list
        rule.onNodeWithText("SmartTube: Subscriptions").assertIsDisplayed()
        rule.onNodeWithText("Movies").assertDoesNotExist()
        rule.onNodeWithText("Shows").assertDoesNotExist()
        rule.onNode(hasText("SmartTube: Subscriptions") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(42L), nativeToggled)

        // Streaming layout and All streaming services toggles
        rule.onNode(hasText("Streaming layout") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(true), combineChoices)
        rule.onNode(hasText("All streaming services") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(true), allServiceChoices)

        // All 16 streaming services are listed; expand Apple TV+ and toggle Rentals
        rule.onNode(hasText("Apple TV+") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNode(hasText("Rentals") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(-1046L to true), streamingToggled)

        // Expand Tubi and toggle Top Movies
        rule.onNode(hasText("Tubi") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNode(hasText("Top Movies") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(-1046L to true, -1094L to true), streamingToggled)

        // Region & Refresh controls
        rule.onNode(hasText("Catalog region") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("CA"), regions)

        rule.onNode(hasText("Refresh channels") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(refreshed == 1)
    }
}
