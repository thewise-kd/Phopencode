package io.github.thewisekd.phopencode.feature.chat.ui

import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendModeColorFilter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatStatus
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentNode
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentStatus
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherState
import io.github.thewisekd.phopencode.feature.chat.ui.actions.ActionsTags
import io.github.thewisekd.phopencode.feature.chat.ui.actions.SessionActionsMenu
import io.github.thewisekd.phopencode.feature.chat.ui.actions.assertTouchSizeIsAtLeast
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A made-up session title, with Turkish letters so a lost character would show. */
private const val TITLE = "Giriş testini düzelt"

/** The texts of the chat's top bar in one language. */
internal data class ExpectedTopBarStrings(
    val fallbackTitle: String,
    val back: String,
    val actions: String,
    /** The compact badge's full name for a screen reader, with one subagent running. */
    val oneRunning: String,
)

/**
 * The chat's top bar: the session's title as a heading over a usage line that opens the usage page,
 * then the subagent badge, files, git and the action menu as icons, with a way back when there is
 * one. A subclass sets the language and its texts.
 */
abstract class ChatTopBarContract {
    @get:Rule
    val compose = createComposeRule()

    internal abstract val strings: ExpectedTopBarStrings

    private val route = ChatRoute.Chat(sessionId = "ses_1")
    private val usageIntents = mutableListOf<UsageIntent>()
    private var backs = 0
    private lateinit var subagents: MutableState<SubagentState>
    private val actions = mutableStateOf(ActionsState(enabled = true, directory = "/work/sample"))
    private lateinit var colors: ColorScheme

    private fun setChat(initial: SubagentState, withBack: Boolean = true, dark: Boolean = false) {
        subagents = mutableStateOf(initial)
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                colors = MaterialTheme.colorScheme
                ChatScreen(
                    route = route,
                    status = StatusState(ChatStatus.Idle),
                    onStatusIntent = {},
                    usage = UsageState(),
                    onUsageIntent = { usageIntents += it },
                    timeline = TimelineState(loading = false),
                    onTimelineIntent = {},
                    reasoning = ReasoningState(),
                    onReasoningIntent = {},
                    tool = ToolState(),
                    onToolIntent = {},
                    composer = ComposerState(),
                    onComposerIntent = {},
                    forms = FormsState(),
                    onFormIntent = {},
                    permissions = PermissionsState(),
                    onPermissionIntent = {},
                    subagents = subagents.value,
                    onSubagentIntent = {},
                    palette = PaletteState(),
                    onPaletteIntent = {},
                    switcher = SwitcherState(),
                    onSwitcherIntent = {},
                    actions = actions.value,
                    onActionsIntent = {},
                    onBack = if (withBack) ({ backs++ }) else null,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun assertTitle(text: String) {
        compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag(ChatSlotTags.USAGE)), useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(isHeading())
    }

    /** Inspect the composed modifiers even on arm64 where native screenshots are unavailable. */
    private fun LayoutInfo.modifierNamed(name: String): InspectableValue = getModifierInfo()
        .mapNotNull { it.modifier as? InspectableValue }
        .single { it.nameFallback == name }

    private fun iconTint(tag: String): Color {
        val icon = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().children.single()
        val filter = icon.layoutInfo.modifierNamed("paint").inspectableElements
            .single { it.name == "colorFilter" }.value as BlendModeColorFilter
        return filter.color
    }

    /** The back button is a direct child of the row that paints the bar. */
    private fun barBackground(): Color {
        val back = compose.onNodeWithTag(ChatSlotTags.BACK).fetchSemanticsNode()
        val row = checkNotNull(back.layoutInfo.parentInfo)
        return row.modifierNamed("background").valueOverride as Color
    }

    private fun contrast(tint: Color, bar: Color): Float {
        val foreground = tint.compositeOver(bar).luminance()
        val background = bar.luminance()
        return (maxOf(foreground, background) + 0.05f) / (minOf(foreground, background) + 0.05f)
    }

    private fun checkIconColors(dark: Boolean) {
        val previous = isDebugInspectorInfoEnabled
        try {
            isDebugInspectorInfoEnabled = true
            setChat(SubagentState(title = TITLE), dark = dark)
            checkIconColors()
        } finally {
            isDebugInspectorInfoEnabled = previous
        }
    }

    private fun checkIconColors() {
        val bar = barBackground()
        assertEquals(colors.surfaceContainerLow, bar)
        val tags = listOf(ChatSlotTags.OPEN_FILES, ChatSlotTags.OPEN_GIT, ActionsTags.MENU_BUTTON)
        tags.forEach { tag ->
            val tint = iconTint(tag)
            assertEquals(colors.primary, tint, tag)
            assertTrue(contrast(tint, bar) >= 4.5f, "$tag lacks contrast")
        }
        assertEquals(colors.onSurface, iconTint(ChatSlotTags.BACK))

        actions.value = ActionsState()
        compose.waitForIdle()
        assertEquals(bar, barBackground())
        tags.forEach { tag ->
            val ratio = contrast(iconTint(tag), bar)
            assertTrue(ratio >= 3f && ratio < contrast(colors.primary, bar), "$tag should be visible but muted: $ratio")
        }
    }

    @Test
    fun `light mode distinguishes enabled and disabled icons on the bar`() = checkIconColors(dark = false)

    @Test
    fun `dark mode distinguishes enabled and disabled icons on the bar`() = checkIconColors(dark = true)

    @Test
    fun `a busy status shrinks before the overflow button on a cramped menu`() {
        compose.setContent {
            PhopencodeTheme {
                SessionActionsMenu(
                    state = ActionsState(enabled = true, compacting = true),
                    onIntent = {},
                    modifier = Modifier.width(48.dp),
                    buttonModifier = Modifier.width(36.dp),
                )
            }
        }

        compose.onNodeWithTag(ActionsTags.MENU_BUTTON)
            .assertIsDisplayed().assertWidthIsEqualTo(36.dp).assertTouchSizeIsAtLeast(48.dp)
        // Only 4 dp remain for the text after the button and the status's 8 dp start padding.
        compose.onNodeWithTag(ActionsTags.STATUS).assertIsDisplayed().assertWidthIsEqualTo(4.dp)
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a narrow bar still fits the actions alongside a busy status and badge`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        actions.value = actions.value.copy(compacting = true)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))

        listOf(ChatSlotTags.OPEN_FILES, ChatSlotTags.OPEN_GIT, ActionsTags.MENU_BUTTON).forEach { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed().assertWidthIsEqualTo(36.dp).assertTouchSizeIsAtLeast(48.dp)
        }
    }

    @Test
    fun `the title is the session's, as a heading, and says Chat while unknown`() {
        setChat(SubagentState())
        assertTitle(strings.fallbackTitle)

        subagents.value = SubagentState(loading = false, title = "   ")
        compose.waitForIdle()
        assertTitle(strings.fallbackTitle)

        subagents.value = SubagentState(loading = false, title = TITLE)
        compose.waitForIdle()
        assertTitle(TITLE)
    }

    @Test
    fun `tapping the title or its usage line opens the usage page`() {
        setChat(SubagentState(loading = false, title = TITLE))

        compose.onNodeWithTag(ChatSlotTags.USAGE).assertTouchSizeIsAtLeast(48.dp).performClick()
        compose.waitForIdle()

        assertEquals(listOf<UsageIntent>(UsageIntent.OpenDetail), usageIntents)
    }

    @Test
    fun `the back arrow is named, big enough to tap, and goes back`() {
        setChat(SubagentState(), withBack = true)

        compose.onNodeWithTag(ChatSlotTags.BACK)
            .assert(hasContentDescription(strings.back))
            .assertTouchSizeIsAtLeast(48.dp)
            .performClick()
        compose.waitForIdle()
        assertEquals(1, backs)
    }

    @Test
    fun `without a way back there is no back arrow`() {
        setChat(SubagentState(), withBack = false)

        compose.onNodeWithTag(ChatSlotTags.BACK).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "+w412dp-h891dp")
    fun `on a 412 dp phone the title gets most of the bar, beside a compact badge read in full`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))

        val bar = compose.onNodeWithTag("placeholder:$route").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag(ChatSlotTags.USAGE).fetchSemanticsNode().boundsInRoot
        assertTrue(title.width >= bar.width * 0.55f, "the title takes ${title.width} of ${bar.width}")
        compose.onNodeWithTag(ChatSlotTags.SUBAGENTS)
            .assert(hasContentDescription(strings.oneRunning))
            .assertTouchSizeIsAtLeast(48.dp)
        listOf(ChatSlotTags.BACK, ChatSlotTags.OPEN_FILES, ChatSlotTags.OPEN_GIT).forEach {
            compose.onNodeWithTag(it).assertTouchSizeIsAtLeast(48.dp)
        }
    }

    @Test
    fun `the title comes first, then the badge, files, git and the menu as a named icon`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))

        compose.onNodeWithContentDescription(strings.actions).assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
        val order = listOf(
            ChatSlotTags.BACK,
            ChatSlotTags.USAGE,
            ChatSlotTags.SUBAGENTS,
            ChatSlotTags.OPEN_FILES,
            ChatSlotTags.OPEN_GIT,
            ChatSlotTags.ACTIONS,
        ).map { compose.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        order.zipWithNext().forEach { (before, after) ->
            assertTrue(before.right <= after.left + 1f, "$before is not before $after")
        }
    }
}

/** Level 36 has no arm64 Linux runtime, so the Pi runs 26 only; CI runs both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class EnglishChatTopBarTest : ChatTopBarContract() {
    override val strings = ExpectedTopBarStrings(
        fallbackTitle = "Chat",
        back = "Go back",
        actions = "Session actions",
        oneRunning = "1 running",
    )
}

/** Level 36 has no arm64 Linux runtime, so the Pi runs 26 only; CI runs both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "tr")
class TurkishChatTopBarTest : ChatTopBarContract() {
    override val strings = ExpectedTopBarStrings(
        fallbackTitle = "Sohbet",
        back = "Geri dön",
        actions = "Oturum işlemleri",
        oneRunning = "1 çalışıyor",
    )
}
