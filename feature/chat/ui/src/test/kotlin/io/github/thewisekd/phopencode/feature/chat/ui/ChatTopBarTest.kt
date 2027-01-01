package io.github.thewisekd.phopencode.feature.chat.ui

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendModeColorFilter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.model.MessageId
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.model.StructuredError
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatStatus
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineItem
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineKey
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SessionAction
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentNode
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentStatus
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherState
import io.github.thewisekd.phopencode.feature.chat.ui.actions.ActionsTags
import io.github.thewisekd.phopencode.feature.chat.ui.actions.SessionActionsMenu
import io.github.thewisekd.phopencode.feature.chat.ui.actions.assertTouchSizeIsAtLeast
import io.github.thewisekd.phopencode.feature.chat.ui.status.HUGE_ERROR_TEXT
import io.github.thewisekd.phopencode.feature.chat.ui.status.assertHugeFailureScrollsToItsEnd
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.timelineItemTag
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
    private val subagentIntents = mutableListOf<SubagentIntent>()
    private val actionIntents = mutableListOf<ActionsIntent>()
    private val buttons = listOf(
        ChatSlotTags.OPEN_FILES to ActionsIntent.OpenFiles,
        ChatSlotTags.OPEN_GIT to ActionsIntent.OpenGit,
        ActionsTags.MENU_BUTTON to ActionsIntent.OpenMenu,
    )
    private val dark = mutableStateOf(false)
    private val chatModifier = mutableStateOf<Modifier>(Modifier)
    private var backs = 0
    private lateinit var subagents: MutableState<SubagentState>
    private val actions = mutableStateOf(ActionsState(enabled = true, directory = "/work/sample"))
    private lateinit var colors: ColorScheme

    @Composable
    private fun ChatTheme(fontScale: Float, content: @Composable () -> Unit) {
        PhopencodeTheme(darkTheme = dark.value) {
            colors = MaterialTheme.colorScheme
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale), content = content)
        }
    }

    private fun setChat(
        initial: SubagentState,
        withBack: Boolean = true,
        fontScale: Float = 1f,
        status: StatusState = StatusState(ChatStatus.Idle),
        timeline: TimelineState = TimelineState(loading = false),
        permissions: PermissionsState = PermissionsState(),
    ) {
        subagents = mutableStateOf(initial)
        compose.setContent {
            ChatTheme(fontScale) {
                ChatScreen(
                    route = route,
                    status = status,
                    onStatusIntent = {},
                    usage = UsageState(),
                    onUsageIntent = { usageIntents += it },
                    timeline = timeline,
                    onTimelineIntent = {},
                    reasoning = ReasoningState(),
                    onReasoningIntent = {},
                    tool = ToolState(),
                    onToolIntent = {},
                    composer = ComposerState(),
                    onComposerIntent = {},
                    forms = FormsState(),
                    onFormIntent = {},
                    permissions = permissions,
                    onPermissionIntent = {},
                    subagents = subagents.value,
                    onSubagentIntent = { subagentIntents += it },
                    palette = PaletteState(),
                    onPaletteIntent = {},
                    switcher = SwitcherState(),
                    onSwitcherIntent = {},
                    actions = actions.value,
                    onActionsIntent = { actionIntents += it },
                    modifier = chatModifier.value,
                    onBack = if (withBack) ({ backs++ }) else null,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun leaveAboveComposer(height: Dp, width: Dp = 320.dp) {
        val composer = compose.onNodeWithTag(ChatSlotTags.COMPOSER).getUnclippedBoundsInRoot()
        chatModifier.value = Modifier.width(width).height(composer.bottom - composer.top + height)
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

    /** The back button is a direct child of the layout that paints the bar. */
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

    private fun checkBarColors(startDark: Boolean) {
        val previous = isDebugInspectorInfoEnabled
        try {
            isDebugInspectorInfoEnabled = true
            dark.value = startDark
            setChat(SubagentState(title = TITLE))
            val initial = barBackground()
            val enabled = actions.value
            checkColors(enabled = true)
            actions.value = ActionsState()
            checkColors(enabled = false)

            dark.value = !startDark
            checkColors(enabled = false)
            assertTrue(initial != barBackground())
            actions.value = enabled
            checkColors(enabled = true)

            dark.value = startDark
            checkColors(enabled = true)
            assertEquals(initial, barBackground())
        } finally {
            isDebugInspectorInfoEnabled = previous
        }
    }

    private fun checkColors(enabled: Boolean) {
        compose.waitForIdle()
        val bar = barBackground()
        assertEquals(colors.surfaceContainerLow, bar)
        val usage = compose.onNodeWithTag(ChatSlotTags.USAGE, useUnmergedTree = true).fetchSemanticsNode()
        val textColors = usage.children.map { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            checkNotNull(node.config[SemanticsActions.GetTextLayoutResult].action).invoke(layouts)
            layouts.single().layoutInput.style.color
        }
        assertEquals(listOf(colors.onSurface, colors.onSurfaceVariant), textColors)
        textColors.forEach { assertTrue(contrast(it, bar) >= 4.5f, "$it lacks text contrast on $bar") }
        assertEquals(colors.onSurface, iconTint(ChatSlotTags.BACK))
        buttons.forEach { (tag, _) ->
            val tint = iconTint(tag)
            assertEquals(if (enabled) colors.onSurfaceVariant else colors.outline, tint, tag)
            val ratio = contrast(tint, bar)
            if (enabled) {
                assertTrue(ratio >= 4.5f, "$tag lacks contrast")
            } else {
                assertTrue(ratio >= 3f && ratio < contrast(colors.onSurfaceVariant, bar), "$tag should be visible but muted: $ratio")
            }
        }
    }

    @Test
    fun `chat text and actions stay legible from light to dark`() = checkBarColors(startDark = false)

    @Test
    fun `chat text and actions stay legible from dark to light`() = checkBarColors(startDark = true)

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

        buttons.forEach { (tag, _) ->
            compose.onNodeWithTag(tag).assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertTouchSizeIsAtLeast(48.dp)
        }
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a short split window keeps all six controls reachable below 288 dp`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))
        for (width in listOf(240.dp, 280.dp)) {
            leaveAboveComposer(192.dp, width)
            fun tap(tag: String) {
                compose.onNodeWithTag(tag).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                    .performScrollTo().assertIsDisplayed().performTouchInput { click() }
            }
            tap(ChatSlotTags.SUBAGENTS)
            buttons.forEach { (tag, _) -> tap(tag) }
            tap(ChatSlotTags.USAGE)
            tap(ChatSlotTags.BACK)
            compose.runOnIdle {
                assertEquals(listOf<SubagentIntent>(SubagentIntent.OpenList), subagentIntents)
                assertEquals(buttons.map { it.second }, actionIntents)
                assertEquals(listOf<UsageIntent>(UsageIntent.OpenDetail), usageIntents)
                assertEquals(1, backs)
            }
            subagentIntents.clear()
            actionIntents.clear()
            usageIntents.clear()
            backs = 0
        }
    }

    private fun lineHeights() = compose.onNodeWithTag(ChatSlotTags.USAGE, useUnmergedTree = true)
        .fetchSemanticsNode().children.map { it.boundsInRoot.height }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `at double font size both heading lines fit with 272 dp above the composer`() {
        setChat(SubagentState(title = TITLE), fontScale = LARGE_FONT_SCALE)
        val natural = lineHeights()
        assertEquals(2, natural.size)
        leaveAboveComposer(272.dp)
        assertEquals(natural, lineHeights())
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a long failure scrolls below both full heading lines at double font size`() {
        val failure = ChatStatus.Failed(StructuredError(type = "provider.transport", message = HUGE_ERROR_TEXT))
        setChat(SubagentState(title = TITLE), fontScale = LARGE_FONT_SCALE, status = StatusState(failure))
        val natural = lineHeights()
        assertEquals(2, natural.size)
        leaveAboveComposer(180.dp)
        assertEquals(natural, lineHeights())
        compose.assertHugeFailureScrollsToItsEnd()
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `starting and finishing compaction keeps the latest message visible above the keyboard`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        val messages = (1..3).map {
            val id = MessageId("msg_$it")
            TimelineItem.User(TimelineKey.message(id), id, text = "Prompt $it")
        }
        setChat(
            SubagentState(loading = false, title = TITLE, subagents = listOf(running)),
            timeline = TimelineState(loading = false, items = messages),
        )
        for (width in listOf(320.dp, 288.dp)) {
            leaveAboveComposer(72.dp, width)
            for (busy in listOf(false, true, false)) {
                actions.value = actions.value.copy(compacting = busy)
                compose.onNodeWithTag(ChatSlotTags.TIMELINE).assertHeightIsAtLeast(16.dp)
                compose.onNodeWithTag(timelineItemTag(messages.last().key)).assertIsDisplayed()
                if (busy) {
                    assertReadableStatus()
                    buttons.forEach { (tag, _) ->
                        compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
                            .performTouchInput { click() }
                    }
                    compose.runOnIdle { assertEquals(buttons.map { it.second }, actionIntents) }
                    actionIntents.clear()
                } else {
                    compose.onNodeWithTag(ActionsTags.STATUS).assertDoesNotExist()
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a permission error without cards still gets space below a busy bar`() {
        actions.value = actions.value.copy(compacting = true)
        setChat(SubagentState(title = TITLE), permissions = PermissionsState(error = ChatFailure.Unreachable))
        leaveAboveComposer(180.dp, 240.dp)
        compose.onNodeWithTag(ChatSlotTags.PERMISSIONS_ERROR).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a short busy chat shows its whole live status beside six full targets`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))
        leaveAboveComposer(192.dp, 288.dp)
        for (action in listOf(SessionAction.Compact, SessionAction.Fork(null), SessionAction.NewSession)) {
            actions.value = actions.value.copy(running = action)
            assertReadableStatus()
            buttons.forEach { (tag, _) -> compose.onNodeWithTag(tag).assertIsDisplayed().assertWidthIsAtLeast(48.dp) }
        }
    }

    private fun assertReadableStatus() {
        val status = compose.onNodeWithTag(ActionsTags.STATUS).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, status.config[SemanticsProperties.LiveRegion])
        val layouts = mutableListOf<TextLayoutResult>()
        checkNotNull(status.config[SemanticsActions.GetTextLayoutResult].action).invoke(layouts)
        val text = layouts.single()
        assertTrue(text.layoutInput.constraints.maxWidth >= with(compose.density) { 120.dp.roundToPx() })
        val naturalWidth = text.multiParagraph.intrinsics.maxIntrinsicWidth
        assertTrue(status.boundsInRoot.width >= naturalWidth, "${status.boundsInRoot} needs $naturalWidth px for ${text.layoutInput.text}")
        assertTrue(status.boundsInRoot.height >= text.size.height)
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a keyboard leaving 72 dp above the composer keeps each action inside the bar and tappable`() {
        val running = SubagentNode(SessionId("ses_2"), status = SubagentStatus.Running)
        actions.value = actions.value.copy(compacting = true)
        setChat(SubagentState(loading = false, title = TITLE, subagents = listOf(running)))
        val composer = compose.onNodeWithTag(ChatSlotTags.COMPOSER)
        leaveAboveComposer(72.dp)
        assertReadableStatus()
        val barTop = compose.onNodeWithTag("placeholder:$route").fetchSemanticsNode().boundsInRoot.top
        val back = compose.onNodeWithTag(ChatSlotTags.BACK).fetchSemanticsNode()
        val barBottom = barTop + checkNotNull(back.layoutInfo.parentInfo).height
        assertTrue(barBottom <= composer.fetchSemanticsNode().boundsInRoot.top)
        for ((tag, intent) in buttons) {
            val button = compose.onNodeWithTag(tag).assertTouchSizeIsAtLeast(48.dp)
            val bounds = button.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(bounds.top >= barTop && bounds.bottom <= barBottom, "$tag at $bounds outside $barTop..$barBottom")
            button.performTouchInput { click(center + Offset(0f, 23.dp.toPx())) }
            compose.runOnIdle { assertEquals(listOf<ActionsIntent>(intent), actionIntents, tag) }
            actionIntents.clear()
        }
        compose.onNodeWithTag(ChatSlotTags.USAGE).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `taps near both edges of each action reach only that action`() {
        setChat(SubagentState(title = TITLE))
        for ((tag, intent) in buttons) {
            for (direction in listOf(1, -1)) {
                compose.onNodeWithTag(tag).performTouchInput { click(center + Offset(direction * 23.dp.toPx(), 0f)) }
                compose.runOnIdle { assertEquals(listOf<ActionsIntent>(intent), actionIntents, tag) }
                actionIntents.clear()
            }
        }
    }

    @Test
    @Config(qualifiers = "+w320dp-h640dp")
    fun `a long busy status and large badge leave a readable tappable usage heading`() {
        val running = List(12) { SubagentNode(SessionId("child_$it"), status = SubagentStatus.Running) }
        actions.value = actions.value.copy(running = SessionAction.NewSession)
        setChat(SubagentState(loading = false, title = TITLE, subagents = running), fontScale = LARGE_FONT_SCALE)

        assertTitle(TITLE)
        compose.onNodeWithTag(ChatSlotTags.USAGE).assertWidthIsAtLeast(48.dp).assertTouchSizeIsAtLeast(48.dp)
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf<UsageIntent>(UsageIntent.OpenDetail), usageIntents) }
        compose.onNodeWithTag(ActionsTags.STATUS).assertIsDisplayed()
        compose.onNodeWithTag(ChatSlotTags.SUBAGENTS).assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag(ActionsTags.MENU_BUTTON).assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        val badge = compose.onNodeWithTag(ChatSlotTags.SUBAGENTS).fetchSemanticsNode().boundsInRoot
        val files = compose.onNodeWithTag(ChatSlotTags.OPEN_FILES).fetchSemanticsNode().boundsInRoot
        assertTrue(badge.bottom <= files.top)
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
    @Config(qualifiers = "+w600dp-h640dp")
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
