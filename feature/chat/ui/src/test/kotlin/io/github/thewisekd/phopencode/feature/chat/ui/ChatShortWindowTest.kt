package io.github.thewisekd.phopencode.feature.chat.ui

import android.content.res.Resources
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import io.github.thewisekd.phopencode.core.model.FormId
import io.github.thewisekd.phopencode.core.model.MessageId
import io.github.thewisekd.phopencode.core.model.PermissionRequestId
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.AttachmentError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatStatus
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineItem
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineKey
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormCardState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionCardState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherState
import io.github.thewisekd.phopencode.core.model.StructuredError
import io.github.thewisekd.phopencode.feature.chat.ui.composer.COMPOSER_ACTION_TAG
import io.github.thewisekd.phopencode.feature.chat.ui.composer.COMPOSER_FIELD_TAG
import io.github.thewisekd.phopencode.feature.chat.ui.composer.Composer
import io.github.thewisekd.phopencode.feature.chat.ui.composer.assertTouchSizeIsAtLeast
import io.github.thewisekd.phopencode.feature.chat.ui.status.HUGE_ERROR_TEXT
import io.github.thewisekd.phopencode.feature.chat.ui.status.STATUS_FAILED_TAG
import io.github.thewisekd.phopencode.feature.chat.ui.status.assertHugeFailureScrollsToItsEnd
import io.github.thewisekd.phopencode.feature.chat.ui.status.failedCapPx
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.TIMELINE_LIST_TAG
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.assertNear
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.timelineItemTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * On a window as short as a landscape phone or a chat with the keyboard open, the pending cards
 * give way to the timeline: it keeps its minimum height, the cards scroll in their own area, and
 * the composer, with the switcher in it, stays on screen. A tall window keeps the layout it always had.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en-w320dp-h320dp")
class ChatShortWindowTest {
    @get:Rule
    val compose = createComposeRule()

    private val route = ChatRoute.Chat(sessionId = "ses_1")
    private val chatModifier = mutableStateOf<Modifier>(Modifier)
    private lateinit var view: View
    private val timelineIntents = mutableListOf<TimelineIntent>()
    private val prompts = (1..12).map { n ->
        val id = MessageId("msg_u$n")
        TimelineItem.User(TimelineKey.message(id), id, text = "Prompt $n")
    }
    private val latest = prompts.last()
    private val permission = PermissionCardState(PermissionRequestId("per_1"), SessionId("ses_2"), fromSubagent = true, action = "bash")

    private fun formsOf(count: Int) = FormsState(
        cards = (1..count).map { n -> FormCardState(formId = FormId("frm_$n"), sessionId = SessionId("ses_1")) },
    )

    @Suppress("DEPRECATION") // Resources constructor for the test-only string override.
    @Composable
    private fun ChatTheme(largeText: Boolean, content: @Composable () -> Unit) {
        PhopencodeTheme {
            if (!largeText) return@PhopencodeTheme content()
            // Robolectric does not measure glyphs, so force the line breaks of a narrow banner.
            val base = LocalResources.current
            val wrapped = remember(base) {
                object : Resources(base.assets, base.displayMetrics, base.configuration) {
                    override fun getString(id: Int): String = when (id) {
                        R.string.chat_composer_image_rejected -> "Could not attach\nthis image.\nChoose a smaller\nPNG, JPEG or\nWebP image."
                        else -> base.getString(id)
                    }
                }
            }
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                LocalResources provides wrapped,
                content = content,
            )
        }
    }

    private fun setChat(
        forms: FormsState,
        status: StatusState = StatusState(ChatStatus.Idle),
        onBack: (() -> Unit)? = null,
        actions: ActionsState = ActionsState(),
        composer: ComposerState = ComposerState(),
        largeText: Boolean = false,
        permissions: PermissionsState = PermissionsState(cards = listOf(permission)),
        followLatest: Boolean = true,
    ) {
        compose.setContent {
            ChatTheme(largeText) {
                view = LocalView.current
                ChatScreen(
                    route = route,
                    status = status,
                    onStatusIntent = {},
                    usage = UsageState(),
                    onUsageIntent = {},
                    timeline = TimelineState(loading = false, items = prompts, followLatest = followLatest),
                    onTimelineIntent = { timelineIntents += it },
                    reasoning = ReasoningState(),
                    onReasoningIntent = {},
                    tool = ToolState(),
                    onToolIntent = {},
                    composer = composer,
                    onComposerIntent = {},
                    forms = forms,
                    onFormIntent = {},
                    permissions = permissions,
                    onPermissionIntent = {},
                    subagents = SubagentState(),
                    onSubagentIntent = {},
                    palette = PaletteState(),
                    onPaletteIntent = {},
                    switcher = SwitcherState(),
                    onSwitcherIntent = {},
                    actions = actions,
                    onActionsIntent = {},
                    modifier = chatModifier.value,
                    onBack = onBack,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun bounds(tag: String): Rect = with(compose.density) {
        val dp = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        Rect(dp.left.toPx(), dp.top.toPx(), dp.right.toPx(), dp.bottom.toPx())
    }

    private fun px(dp: Dp): Float = with(compose.density) { dp.toPx() }

    private fun assertFullyInside(tag: String, outer: Rect) {
        val inner = bounds(tag)
        assertTrue(inner.height > 0f, "$tag has no height: $inner")
        assertTrue(
            inner.top >= outer.top - 1f && inner.bottom <= outer.bottom + 1f,
            "$tag at $inner is not fully inside the window $outer",
        )
    }

    /** The field can be fully on screen but leave less than a line inside its decoration. */
    private fun assertEditableLineFits() {
        val node = compose.onNodeWithTag(COMPOSER_FIELD_TAG).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        checkNotNull(node.config[SemanticsActions.GetTextLayoutResult].action).invoke(layouts)
        val layout = layouts.single()
        val padding = TextFieldDefaults.contentPaddingWithoutLabel()
        val viewport = with(node.layoutInfo.density) {
            node.boundsInRoot.height - padding.calculateTopPadding().roundToPx() - padding.calculateBottomPadding().roundToPx()
        }
        // Use an interior line of the multi-line draft, without first/last line trimming.
        val line = layout.getLineBottom(1) - layout.getLineTop(1)
        val caret = layout.getCursorRect(layout.getLineStart(1)).height
        assertTrue(viewport + 1f >= maxOf(line, caret), "Editable viewport $viewport px clips a $line px line or $caret px caret")
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h720dp")
    fun `double size text keeps a whole editable line above the IME and Send`() {
        chatModifier.value = Modifier.imePadding()
        setChat(
            FormsState(),
            composer = ComposerState(enabled = true, draft = "Draft\n".repeat(12)),
            largeText = true,
            permissions = PermissionsState(),
        )
        val field = compose.onNodeWithTag(COMPOSER_FIELD_TAG)
        field.performTouchInput { click() }
        for (room in listOf(132.dp, 240.dp, 272.dp, 320.dp)) {
            compose.runOnIdle {
                val keyboard = view.height - px(room).toInt()
                view.dispatchApplyWindowInsets(
                    WindowInsets.Builder().setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, keyboard))
                        .setVisible(WindowInsets.Type.ime(), true).build(),
                )
            }
            field.assertIsFocused().assertIsDisplayed()
            assertNear(px(room), bounds(ChatSlotTags.COMPOSER).bottom, "composer with $room above the IME")
            assertEditableLineFits()
            compose.onNodeWithTag(COMPOSER_ACTION_TAG).assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
        }
    }

    @Test
    fun `the scaled line and caret get the space when only the unpadded composer fits`() {
        // A 48dp line, 32dp of field decoration and 48dp actions fit, but adding 24dp does not.
        compose.setContent {
            ChatTheme(largeText = true) {
                Composer(ComposerState(enabled = true, draft = "Draft\n".repeat(12)), {}, Modifier.height(132.dp))
            }
        }
        val field = compose.onNodeWithTag(COMPOSER_FIELD_TAG)
        field.performTouchInput { click() }
        field.assertIsFocused().assertIsDisplayed()
        assertEditableLineFits()
        assertNear(px(132.dp - 48.dp), bounds(COMPOSER_FIELD_TAG).height, "draft above Send")
        compose.onNodeWithTag(COMPOSER_ACTION_TAG).assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w411dp-h891dp")
    fun `first tap and reopen put the action row immediately above the IME without stacking the navigation bar`() {
        // The host consumes the IME, the destination also handles safe drawing (including
        // status, navigation and IME). Dispatch actual platform insets to the Compose view.
        chatModifier.value = Modifier.imePadding()
        setChat(FormsState(), composer = ComposerState(enabled = true), permissions = PermissionsState())
        val field = compose.onNodeWithTag(COMPOSER_FIELD_TAG)
        val status = px(28.dp).toInt()
        val nav = px(48.dp).toInt()
        fun frame(keyboard: Dp) {
            val ime = px(keyboard).toInt()
            compose.runOnIdle {
                view.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, status, 0, 0))
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, nav))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, ime))
                        .setVisible(WindowInsets.Type.ime(), ime != 0)
                        .build(),
                )
            }
            val window = bounds("placeholder:$route")
            assertNear(status.toFloat(), window.top, "status bar")
            val bottom = (view.height - maxOf(nav, ime)).toFloat()
            val card = bounds(ChatSlotTags.COMPOSER)
            assertNear(bottom, card.bottom, "composer with $keyboard IME")
            assertFullyInside(COMPOSER_FIELD_TAG, card)
            assertFullyInside(COMPOSER_ACTION_TAG, card)
            assertTrue(bottom - bounds(COMPOSER_ACTION_TAG).bottom <= px(16.dp) + 1f)
            compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
        }
        frame(0.dp)
        repeat(2) {
            field.performTouchInput { click() }
            for (height in listOf(100.dp, 320.dp, 460.dp, 0.dp)) {
                frame(height)
                field.assertIsFocused()
            }
        }
        assertTrue(TimelineIntent.Scrolled(atLatest = false) !in timelineIntents)
    }

    @Test
    @Config(qualifiers = "tr-w360dp-h720dp")
    fun `a long focused draft scrolls inside the field when the keyboard leaves little room without pending cards`() {
        setChat(
            FormsState(),
            composer = ComposerState(enabled = true, running = true, draft = "line\n".repeat(20)),
            permissions = PermissionsState(),
            followLatest = false,
        )
        val anchor = prompts[2].key
        compose.onNodeWithTag(TIMELINE_LIST_TAG).performScrollToKey(anchor.value)
        fun anchorOffset() = bounds(timelineItemTag(anchor)).top - bounds(ChatSlotTags.TIMELINE).top
        val before = anchorOffset()
        val field = compose.onNodeWithTag(COMPOSER_FIELD_TAG)
        field.performTouchInput { click() }
        val initialHeight = bounds(COMPOSER_FIELD_TAG).height
        for (height in listOf(320.dp, 264.dp, 240.dp, 640.dp)) {
            chatModifier.value = Modifier.height(height)
            field.assertIsFocused().assertIsDisplayed()
            val window = bounds("placeholder:$route")
            val card = bounds(ChatSlotTags.COMPOSER)
            assertNear(window.bottom, card.bottom, "composer with $height available")
            assertFullyInside(COMPOSER_FIELD_TAG, card)
            assertEditableLineFits()
            compose.onNodeWithTag(COMPOSER_ACTION_TAG).assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
            if (height <= 320.dp) assertTrue(bounds(COMPOSER_FIELD_TAG).height < initialHeight)
            assertTrue(bounds(ChatSlotTags.TIMELINE).height > 0f)
            assertNear(before, anchorOffset(), "reading position")
        }
        assertTrue(TimelineIntent.Scrolled(atLatest = true) !in timelineIntents)
    }

    @Test
    fun `a fully covered timeline waits to catch up until it has a viewport again`() {
        chatModifier.value = Modifier.height(120.dp)
        setChat(FormsState(), permissions = PermissionsState())
        val list = compose.onNodeWithTag(TIMELINE_LIST_TAG).fetchSemanticsNode()
        assertTrue(list.layoutInfo.height == 0)
        assertTrue(list.config[SemanticsProperties.VerticalScrollAxisRange].value() == 0f)

        chatModifier.value = Modifier
        compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
        assertTrue(TimelineIntent.Scrolled(atLatest = false) !in timelineIntents)
    }

    @Test
    fun `a short window keeps the timeline usable and the cards reachable`() = assertShortWindow(onBack = null)

    @Test
    fun `a short chat opened from Sessions keeps permissions and forms reachable`() = assertShortWindow(onBack = {})

    @Test
    fun `an attached image leaves permissions and forms reachable on a short window`() {
        val image = PendingImage(byteArrayOf(1), "image/png", "photo.png")
        assertShortWindow(onBack = {}, composer = ComposerState(enabled = true, draft = "Look", images = listOf(image)))
    }

    @Test
    @Config(qualifiers = "en-w280dp-h420dp")
    fun `a wrapped image error leaves the draft and Send reachable with a pending permission`() {
        val forms = FormsState()
        setChat(
            forms,
            composer = ComposerState(enabled = true, draft = "Look", attachmentError = AttachmentError.Image),
            largeText = true,
        )

        compose.onNodeWithText("Could not attach", substring = true).assertIsDisplayed()
        val send = compose.onNodeWithTag(COMPOSER_ACTION_TAG)
        send.assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
        compose.onNodeWithTag(COMPOSER_FIELD_TAG).performScrollTo().assertIsDisplayed()
        send.assertIsDisplayed().assertTouchSizeIsAtLeast(48.dp)
        assertCardsReachable(forms, bounds("placeholder:$route"))
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp")
    fun `the disconnected strip leaves pending cards reachable with 272 dp above the composer`() {
        val forms = formsOf(2)
        setChat(forms, StatusState(ChatStatus.Disconnected), onBack = {})
        val composer = compose.onNodeWithTag(ChatSlotTags.COMPOSER).getUnclippedBoundsInRoot()
        chatModifier.value = Modifier.height(composer.bottom - composer.top + 272.dp)

        compose.onNodeWithTag(ChatSlotTags.STATUS).assertIsDisplayed()
        assertCardsReachable(forms, bounds("placeholder:$route"))
        assertTrue(bounds(ChatSlotTags.TIMELINE).height >= px(120.dp) - 1f)
    }

    @Test
    @Config(qualifiers = "en-w240dp-h640dp")
    fun `a busy status cannot take the last space for scrolling pending cards`() {
        val forms = formsOf(2)
        setChat(forms, StatusState(ChatStatus.Disconnected), onBack = {}, actions = ActionsState(compacting = true))
        val composer = compose.onNodeWithTag(ChatSlotTags.COMPOSER).getUnclippedBoundsInRoot()
        val banner = compose.onNodeWithTag(ChatSlotTags.STATUS).getUnclippedBoundsInRoot()
        chatModifier.value = Modifier.width(240.dp).height(composer.bottom - composer.top + (banner.bottom - banner.top) + 180.dp)
        assertCardsReachable(forms, bounds("placeholder:$route"))
    }

    private fun assertShortWindow(onBack: (() -> Unit)?, composer: ComposerState = ComposerState()) {
        val forms = formsOf(2)
        setChat(forms, onBack = onBack, composer = composer)
        val window = bounds("placeholder:$route")
        val timeline = bounds(ChatSlotTags.TIMELINE)

        val minimum = px(min(120.dp, with(compose.density) { window.height.toDp() } / 3))
        assertTrue(timeline.height >= minimum - 1f, "timeline is ${timeline.height}px, under $minimum px in $window")

        assertFullyInside(ChatSlotTags.SWITCHER, window)
        assertFullyInside(ChatSlotTags.COMPOSER, window)
        assertCardsReachable(forms, window)
        compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
    }

    private fun assertCardsReachable(forms: FormsState, window: Rect) {
        val area = bounds(ChatSlotTags.INTERACTIONS)
        assertTrue(area.height > 0f, "No room to scroll pending cards in $window")
        val cards = listOf(ChatSlotTags.permission(permission.requestId)) + forms.cards.map { ChatSlotTags.form(it.formId) }
        cards.forEach { tag ->
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            val card = bounds(tag)
            assertTrue(card.top < area.bottom && card.bottom > area.top, "$tag at $card is outside the cards' area $area")
        }
    }

    @Test
    @Config(qualifiers = "en-w411dp-h891dp")
    fun `a tall window gives the cards half the height and the timeline the rest`() {
        setChat(formsOf(8))
        val window = bounds("placeholder:$route")
        val usage = bounds(ChatSlotTags.USAGE)
        val timeline = bounds(ChatSlotTags.TIMELINE)
        val area = bounds(ChatSlotTags.INTERACTIONS)
        val composer = bounds(ChatSlotTags.COMPOSER)

        assertTrue(abs(area.height - window.height / 2) <= 1f, "cards take ${area.height}px, not half of $window")
        assertTrue(abs(timeline.top - usage.bottom) <= 1f, "timeline at $timeline does not start under the usage bar $usage")
        assertTrue(abs(timeline.bottom - area.top) <= 1f, "timeline at $timeline does not reach the cards at $area")
        // The switcher's chips sit inside the composer's card.
        assertTrue(abs(area.bottom - composer.top) <= 1f, "cards at $area do not sit on the composer at $composer")
        assertFullyInside(ChatSlotTags.COMPOSER, window)
        assertFullyInside(ChatSlotTags.SWITCHER, window)
        compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
    }

    // A long error in the status banner

    private val hugeFailure = StatusState(ChatStatus.Failed(StructuredError(type = "provider.transport", message = HUGE_ERROR_TEXT)))

    /**
     * With an error of several thousand characters in the banner, the banner keeps to its share of
     * the window, the timeline keeps at least [timelineAtLeast] and its latest row on screen, the
     * composer stays whole, and the whole error can be scrolled to inside the banner.
     */
    private fun assertLongErrorLeavesTheChat(timelineAtLeast: (window: Dp) -> Dp) {
        setChat(FormsState(), hugeFailure)
        val window = bounds("placeholder:$route")
        val banner = bounds(STATUS_FAILED_TAG)
        val timeline = bounds(ChatSlotTags.TIMELINE)

        assertTrue(banner.height <= compose.failedCapPx() + 1f, "banner is ${banner.height}px, over its cap in $window")
        val minimum = px(timelineAtLeast(with(compose.density) { window.height.toDp() }))
        assertTrue(timeline.height >= minimum - 1f, "timeline is ${timeline.height}px, under $minimum px in $window")
        assertTrue(abs(timeline.top - banner.bottom) <= px(8.dp) + 1f, "timeline at $timeline does not follow the banner $banner")
        compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
        assertFullyInside(ChatSlotTags.COMPOSER, window)
        assertFullyInside(STATUS_FAILED_TAG, window)

        compose.assertHugeFailureScrollsToItsEnd()
        compose.onNodeWithTag(timelineItemTag(latest.key)).assertIsDisplayed()
    }

    /**
     * A short window has no room for both the banner and the timeline's usual least height beside
     * the top bar and the composer; the timeline still keeps rows: at least one row's height.
     */
    private val atLeastARow: (Dp) -> Dp = { 48.dp }

    @Test
    fun `a long error on a short window leaves the timeline on screen`() {
        assertLongErrorLeavesTheChat(atLeastARow)
    }

    @Test
    @Config(qualifiers = "en-w411dp-h891dp")
    fun `a long error on a tall window leaves the timeline on screen`() {
        assertLongErrorLeavesTheChat(::timelineMinHeight)
    }

    @Test
    @Config(qualifiers = "tr-w320dp-h320dp")
    fun `a long error leaves the timeline on screen in Turkish too`() {
        assertLongErrorLeavesTheChat(atLeastARow)
    }
}
