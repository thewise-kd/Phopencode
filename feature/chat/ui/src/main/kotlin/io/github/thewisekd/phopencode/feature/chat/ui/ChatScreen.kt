package io.github.thewisekd.phopencode.feature.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import io.github.thewisekd.phopencode.core.model.FormId
import io.github.thewisekd.phopencode.core.model.PermissionRequestId
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.ui.R as UiR
import io.github.thewisekd.phopencode.core.ui.icon.PhopencodeIcons
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineKey
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionsState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherState
import io.github.thewisekd.phopencode.feature.chat.ui.actions.MessageActions
import io.github.thewisekd.phopencode.feature.chat.ui.actions.SessionActionStatus
import io.github.thewisekd.phopencode.feature.chat.ui.actions.SessionActionsMenu
import io.github.thewisekd.phopencode.feature.chat.ui.actions.topBarActionColors
import io.github.thewisekd.phopencode.feature.chat.ui.composer.Composer
import io.github.thewisekd.phopencode.feature.chat.ui.form.FormCard
import io.github.thewisekd.phopencode.feature.chat.ui.form.FormListError
import io.github.thewisekd.phopencode.feature.chat.ui.palette.AttachmentChips
import io.github.thewisekd.phopencode.feature.chat.ui.palette.CommandPalette
import io.github.thewisekd.phopencode.feature.chat.ui.permission.PermissionCard
import io.github.thewisekd.phopencode.feature.chat.ui.permission.PermissionListError
import io.github.thewisekd.phopencode.feature.chat.ui.reasoning.ReasoningCard
import io.github.thewisekd.phopencode.feature.chat.ui.status.StatusBanner
import io.github.thewisekd.phopencode.feature.chat.ui.subagent.SubagentBadge
import io.github.thewisekd.phopencode.feature.chat.ui.subagent.SubagentHeader
import io.github.thewisekd.phopencode.feature.chat.ui.switcher.AgentModelSwitcher
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.NoUserActions
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.Timeline
import io.github.thewisekd.phopencode.feature.chat.ui.timeline.UserActionsSlot
import io.github.thewisekd.phopencode.feature.chat.ui.tool.ToolCard
import io.github.thewisekd.phopencode.feature.chat.ui.usage.UsageBar
import kotlin.math.ceil

/** The tags of the chat's slots, for tests: each part's root carries its slot's tag. */
object ChatSlotTags {
    const val BACK: String = "chat:slot:back"
    const val USAGE: String = "chat:slot:usage"
    const val STATUS: String = "chat:slot:status"
    const val TIMELINE: String = "chat:slot:timeline"
    const val COMPOSER: String = "chat:slot:composer"
    const val SUBAGENTS: String = "chat:slot:subagents"
    const val SUBAGENT_HEADER: String = "chat:slot:subagent_header"
    const val ACTIONS: String = "chat:slot:actions"
    const val OPEN_FILES: String = "chat:slot:open_files"
    const val OPEN_GIT: String = "chat:slot:open_git"
    const val PALETTE: String = "chat:slot:palette"
    const val ATTACHMENTS: String = "chat:slot:attachments"
    const val SWITCHER: String = "chat:slot:switcher"
    const val FORMS_ERROR: String = "chat:slot:forms_error"
    const val PERMISSIONS_ERROR: String = "chat:slot:permissions_error"
    const val INTERACTIONS: String = "chat:slot:interactions"

    fun reasoning(key: TimelineKey): String = "chat:slot:reasoning:${key.value}"

    fun tool(key: TimelineKey): String = "chat:slot:tool:${key.value}"

    fun form(id: FormId): String = "chat:slot:form:${id.value}"

    fun permission(id: PermissionRequestId): String = "chat:slot:permission:${id.value}"

    fun messageActions(key: TimelineKey): String = "chat:slot:message_actions:${key.value}"
}

/**
 * The chat: places each part, drawn by its own task, in its slot. Decides nothing; every part draws
 * its presenter's state and sends that presenter's intents.
 *
 * From top to bottom, all inside the screen's insets, keyboard included, so the composer stays
 * above it:
 * - the top bar ([TopBar]): the way back when [onBack] is given, the session's title over its usage
 *   line, which opens the usage page, the subagent badge, the buttons to the session's files and git
 *   (see [FolderButtons]) and the session's action menu at its end;
 * - the status banner;
 * - the timeline, where a long press on a prompt opens its actions;
 * - the pending permission requests, then the pending forms, of this session and its subagents, at
 *   most half the screen and scrolling beyond that;
 * - the command palette and the attachment chips;
 * - the composer, with the agent and model switcher's chips in its card.
 *
 * On a short window, as in landscape or with the keyboard open, the pending cards and composer
 * content can scroll separately to leave room for the timeline: see [ChatColumn].
 *
 * When [StatusState.blocksChat] holds, as for a session the active server does not have, the
 * status takes the place of the others.
 *
 * In the timeline, a reasoning or tool item draws the card of its key from [reasoning] or [tool];
 * a key without a card draws nothing. Taking an attachment off a chip sends
 * [ComposerIntent.Detach].
 *
 * The root keeps the `placeholder:<route>` tag the app's navigation test looks for.
 */
@Composable
fun ChatScreen(
    route: ChatRoute.Chat,
    status: StatusState,
    onStatusIntent: (StatusIntent) -> Unit,
    usage: UsageState,
    onUsageIntent: (UsageIntent) -> Unit,
    timeline: TimelineState,
    onTimelineIntent: (TimelineIntent) -> Unit,
    reasoning: ReasoningState,
    onReasoningIntent: (ReasoningIntent) -> Unit,
    tool: ToolState,
    onToolIntent: (ToolIntent) -> Unit,
    composer: ComposerState,
    onComposerIntent: (ComposerIntent) -> Unit,
    forms: FormsState,
    onFormIntent: (FormIntent) -> Unit,
    permissions: PermissionsState,
    onPermissionIntent: (PermissionIntent) -> Unit,
    subagents: SubagentState,
    onSubagentIntent: (SubagentIntent) -> Unit,
    palette: PaletteState,
    onPaletteIntent: (PaletteIntent) -> Unit,
    switcher: SwitcherState,
    onSwitcherIntent: (SwitcherIntent) -> Unit,
    actions: ActionsState,
    onActionsIntent: (ActionsIntent) -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    Box(modifier.fillMaxSize().safeDrawingPadding().testTag("placeholder:$route")) {
        if (status.blocksChat) {
            StatusBanner(status, onStatusIntent, Modifier.fillMaxSize().testTag(ChatSlotTags.STATUS))
        } else {
            val showInteractions = hasInteractions(forms, permissions)
            ChatColumn(
                top = {
                    ChatHeader(status, onStatusIntent) {
                        TopBar(
                            onBack = onBack,
                            title = subagents.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_usage_title_fallback),
                            usage = usage,
                            onUsageIntent = onUsageIntent,
                            subagents = subagents,
                            onSubagentIntent = onSubagentIntent,
                            actions = actions,
                            onActionsIntent = onActionsIntent,
                            showInteractions = showInteractions,
                            emptyTimeline = timeline.isEmpty,
                        )
                    }
                },
                timeline = {
                    ChatTimeline(
                        timeline = timeline,
                        onTimelineIntent = onTimelineIntent,
                        reasoning = reasoning,
                        onReasoningIntent = onReasoningIntent,
                        tool = tool,
                        onToolIntent = onToolIntent,
                        userActions = { item, dismiss ->
                            MessageActions(
                                messageId = item.messageId,
                                state = actions,
                                onIntent = onActionsIntent,
                                onDismiss = dismiss,
                                modifier = Modifier.testTag(ChatSlotTags.messageActions(item.key)),
                                text = item.text,
                            )
                        },
                    )
                },
                interactions = {
                    if (showInteractions) Interactions(forms, onFormIntent, permissions, onPermissionIntent)
                },
                bottom = {
                    CommandPalette(palette, onPaletteIntent, Modifier.fillMaxWidth().testTag(ChatSlotTags.PALETTE))
                    AttachmentChips(
                        attachments = composer.attachments,
                        onDetach = { onComposerIntent(ComposerIntent.Detach(it)) },
                        modifier = Modifier.fillMaxWidth().testTag(ChatSlotTags.ATTACHMENTS),
                    )
                    Composer(
                        state = composer,
                        onIntent = onComposerIntent,
                        modifier = Modifier.fillMaxWidth().testTag(ChatSlotTags.COMPOSER),
                        controls = {
                            AgentModelSwitcher(switcher, onSwitcherIntent, Modifier.testTag(ChatSlotTags.SWITCHER))
                        },
                    )
                },
            )
        }
    }
}

/** The preferred height for the title over its usage line. */
private val TOP_BAR_HEIGHT: Dp = 56.dp

private val TOP_BAR_BUTTON_WIDTH: Dp = 48.dp
private val PREFERRED_TITLE_WIDTH: Dp = 192.dp

@Composable
private fun ChatHeader(status: StatusState, onStatusIntent: (StatusIntent) -> Unit, bar: @Composable () -> Unit) {
    Layout(content = {
        bar()
        StatusBanner(status, onStatusIntent, Modifier.fillMaxWidth().testTag(ChatSlotTags.STATUS))
    }) { (top, strip), constraints ->
        val bannerRoom = (constraints.maxHeight - top.minIntrinsicHeight(constraints.maxWidth)).coerceAtLeast(0)
        val banner = strip.measure(constraints.copy(maxHeight = bannerRoom))
        val toolbar = top.measure(constraints.copy(maxHeight = constraints.maxHeight - banner.height))
        layout(constraints.maxWidth, toolbar.height + banner.height) {
            toolbar.placeRelative(0, 0)
            banner.placeRelative(0, toolbar.height)
        }
    }
}

/**
 * Files, Git and the session menu can move together to a second line if the timeline
 * and a scrollable row of pending cards still fit above the composer.
 */
@Composable
private fun TopBar(
    onBack: (() -> Unit)?,
    title: String,
    usage: UsageState,
    onUsageIntent: (UsageIntent) -> Unit,
    subagents: SubagentState,
    onSubagentIntent: (SubagentIntent) -> Unit,
    actions: ActionsState,
    onActionsIntent: (ActionsIntent) -> Unit,
    showInteractions: Boolean,
    emptyTimeline: Boolean,
) {
    val spacing = PhopencodeTheme.spacing
    val colors = MaterialTheme.colorScheme
    Layout(
        modifier = Modifier.fillMaxWidth().background(colors.surfaceContainerLow).horizontalScroll(rememberScrollState()),
        content = {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(TOP_BAR_BUTTON_WIDTH).testTag(ChatSlotTags.BACK)) {
                    Icon(
                        imageVector = PhopencodeIcons.Back,
                        contentDescription = stringResource(UiR.string.ui_common_navigate_back),
                        tint = colors.onSurface,
                    )
                }
            } else {
                Box(Modifier.width(spacing.xs))
            }
            UsageBar(
                state = usage,
                onIntent = onUsageIntent,
                modifier = Modifier.testTag(ChatSlotTags.USAGE),
                title = title,
            )
            SubagentBadge(
                subagents,
                onSubagentIntent,
                Modifier.widthIn(min = if (subagents.totalCount > 0) TOP_BAR_BUTTON_WIDTH else 0.dp)
                    .testTag(ChatSlotTags.SUBAGENTS),
                compact = true,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                FolderButtons(actions, onActionsIntent)
                SessionActionsMenu(
                    actions,
                    onActionsIntent,
                    Modifier.testTag(ChatSlotTags.ACTIONS),
                    buttonModifier = Modifier.size(TOP_BAR_BUTTON_WIDTH),
                    showStatus = false,
                )
            }
            Box { SessionActionStatus(actions, Modifier.padding(horizontal = spacing.sm)) }
        },
        measurePolicy = TopBarMeasurePolicy(spacing.touchTarget, showInteractions, emptyTimeline),
    )
}

private class TopBarMeasurePolicy(
    private val touchTarget: Dp,
    private val showInteractions: Boolean,
    private val emptyTimeline: Boolean,
) : MeasurePolicy {
    // The banner can scroll, but the title and usage line must both fit at the current font scale.
    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int {
        val (_, heading) = measurables
        return maxOf(TOP_BAR_HEIGHT.roundToPx(), heading.maxIntrinsicHeight(width))
    }

    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val (navigation, heading, count, buttons, progress) = measurables
        // fillMaxWidth fixes the viewport; horizontalScroll relaxes only its maximum.
        val viewport = constraints.minWidth
        val loose = constraints.copy(minWidth = 0)
        val back = navigation.measure(loose)
        val trailing = buttons.measure(loose)
        val target = TOP_BAR_BUTTON_WIDTH.roundToPx()
        val badge = count.measure(loose.copy(maxWidth = maxOf(target, (viewport - back.width) / 2)))
        val leading = back.width + badge.width
        val minHeading = maxOf(heading.maxIntrinsicHeight(maxOf(target, viewport - leading)), back.height, badge.height)
        val preferredHeight = TOP_BAR_HEIGHT.roundToPx()
        val headingHeight = maxOf(preferredHeight, minHeading)
        val timelineBudget = constraints.maxHeight - TIMELINE_MIN_HEIGHT.roundToPx()
        val wrapBudget = timelineBudget - touchTarget.roundToPx()
        val status = progress.measure(loose.copy(maxWidth = viewport))
        val inlineSpace = viewport - leading - trailing.width - status.width
        val wrap = inlineSpace < minOf(viewport / 2, PREFERRED_TITLE_WIDTH.roundToPx()) &&
            headingHeight + maxOf(trailing.height, status.height) <= wrapBudget
        // Only the empty welcome can give up its last space to a status row. Otherwise scroll the bar sideways.
        val statusBudget = when {
            wrap || showInteractions -> wrapBudget
            emptyTimeline -> constraints.maxHeight
            else -> timelineBudget
        }
        val controlsHeight = if (wrap) headingHeight + trailing.height else maxOf(minHeading, trailing.height)
        val statusSpace = viewport - trailing.width - (if (wrap) 0 else leading + target)
        val separateStatus = status.width > 0 && status.width > statusSpace && controlsHeight + status.height <= statusBudget
        val statusHeight = if (separateStatus) status.height else 0
        val actionsWidth = trailing.width + if (separateStatus) 0 else status.width
        val fixedWidth = leading + if (wrap) 0 else actionsWidth
        val width = maxOf(viewport, fixedWidth + target, actionsWidth)
        val titleWidth = width - fixedWidth
        val titleRoom = if (separateStatus) statusBudget - statusHeight else constraints.maxHeight
        val label = heading.measure(
            Constraints.fixedWidth(titleWidth).copy(minHeight = minOf(preferredHeight, titleRoom), maxHeight = titleRoom),
        )
        val actionsHeight = if (separateStatus) trailing.height else maxOf(trailing.height, status.height)
        val firstHeight = maxOf(back.height, label.height, badge.height, if (wrap) 0 else actionsHeight)
        val height = firstHeight + (if (wrap) actionsHeight else 0) + statusHeight
        return layout(width, height) {
            back.placeRelative(0, (firstHeight - back.height) / 2)
            label.placeRelative(back.width, (firstHeight - label.height) / 2)
            badge.placeRelative(back.width + label.width, (firstHeight - badge.height) / 2)
            val centerY = if (wrap) firstHeight + actionsHeight / 2 else firstHeight / 2
            trailing.placeRelative(width - trailing.width, centerY - trailing.height / 2)
            if (separateStatus) {
                status.placeRelative(0, height - status.height)
            } else {
                status.placeRelative(width - actionsWidth, centerY - status.height / 2)
            }
        }
    }
}

/**
 * The buttons to the session's folder, [ActionsState.directory]: its files, sending
 * [ActionsIntent.OpenFiles], and its git, sending [ActionsIntent.OpenGit]. Icon buttons named for a
 * screen reader, each a full touch target; they cannot be tapped until the folder is known, but
 * always keep their place, as the action menu's button does.
 */
@Composable
private fun FolderButtons(actions: ActionsState, onActionsIntent: (ActionsIntent) -> Unit) {
    val known = actions.directory != null
    val colors = topBarActionColors()
    IconButton(
        onClick = { onActionsIntent(ActionsIntent.OpenFiles) },
        enabled = known,
        colors = colors,
        modifier = Modifier.size(TOP_BAR_BUTTON_WIDTH).testTag(ChatSlotTags.OPEN_FILES),
    ) {
        Icon(imageVector = PhopencodeIcons.Folder, contentDescription = stringResource(R.string.chat_actions_open_files))
    }
    IconButton(
        onClick = { onActionsIntent(ActionsIntent.OpenGit) },
        enabled = known,
        colors = colors,
        modifier = Modifier.size(TOP_BAR_BUTTON_WIDTH).testTag(ChatSlotTags.OPEN_GIT),
    ) {
        Icon(imageVector = PhopencodeIcons.Git, contentDescription = stringResource(R.string.chat_actions_open_git))
    }
}

/**
 * A subagent's session, opened as `ChatRoute.ChildSession`: read only, so no composer, palette or
 * switcher. Decides nothing, like [ChatScreen].
 *
 * From top to bottom: the subagent header, with the way back to the parent and to its own
 * subagents; the status banner; the timeline; the pending permission requests and forms of this
 * session and its subagents. When [StatusState.blocksChat] holds, the status takes the place of the
 * others.
 *
 * The root keeps the `placeholder:<route>` tag the app's navigation test looks for.
 */
@Composable
fun ChildSessionScreen(
    route: ChatRoute.ChildSession,
    status: StatusState,
    onStatusIntent: (StatusIntent) -> Unit,
    subagents: SubagentState,
    onSubagentIntent: (SubagentIntent) -> Unit,
    timeline: TimelineState,
    onTimelineIntent: (TimelineIntent) -> Unit,
    reasoning: ReasoningState,
    onReasoningIntent: (ReasoningIntent) -> Unit,
    tool: ToolState,
    onToolIntent: (ToolIntent) -> Unit,
    forms: FormsState,
    onFormIntent: (FormIntent) -> Unit,
    permissions: PermissionsState,
    onPermissionIntent: (PermissionIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().safeDrawingPadding().testTag("placeholder:$route")) {
        if (status.blocksChat) {
            StatusBanner(status, onStatusIntent, Modifier.fillMaxSize().testTag(ChatSlotTags.STATUS))
        } else {
            ChatColumn(
                top = {
                    SubagentHeader(
                        subagents,
                        onSubagentIntent,
                        Modifier.fillMaxWidth().testTag(ChatSlotTags.SUBAGENT_HEADER),
                    )
                    StatusBanner(status, onStatusIntent, Modifier.fillMaxWidth().testTag(ChatSlotTags.STATUS))
                },
                timeline = {
                    ChatTimeline(
                        timeline = timeline,
                        onTimelineIntent = onTimelineIntent,
                        reasoning = reasoning,
                        onReasoningIntent = onReasoningIntent,
                        tool = tool,
                        onToolIntent = onToolIntent,
                        userActions = NoUserActions,
                    )
                },
                interactions = {
                    if (hasInteractions(forms, permissions)) Interactions(forms, onFormIntent, permissions, onPermissionIntent)
                },
                bottom = {},
            )
        }
    }
}

/**
 * The timeline's least height on a short window: 120dp, a few lines of a reply and room to scroll,
 * but never more than a third of [window], so even a tiny window keeps two thirds for the rest.
 */
internal fun timelineMinHeight(window: Dp): Dp = min(TIMELINE_MIN_HEIGHT, window / 3)

private val TIMELINE_MIN_HEIGHT: Dp = 120.dp

/**
 * The chat's column: [top], [timeline], [interactions] and [bottom], stacked in that order, each
 * child of [top] and [bottom] at its own height and the timeline filling what is left.
 *
 * Measure the composer first, keeping one scaled draft line above the actions even when the
 * timeline has to shrink. Leave space for the bar, [timelineMinHeight] and, with pending
 * cards, a row to scroll them. If a banner or additional controls eat into that space, share
 * what remains between the timeline and cards. On a tall window the cards get up to half.
 */
@Composable
private fun ChatColumn(
    top: @Composable () -> Unit,
    timeline: @Composable () -> Unit,
    interactions: @Composable () -> Unit,
    bottom: @Composable () -> Unit,
) {
    val spacing = PhopencodeTheme.spacing
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    val fieldPadding = TextFieldDefaults.contentPaddingWithoutLabel()
    Layout(
        contents = listOf(top, timeline, interactions, bottom),
        modifier = Modifier.fillMaxSize(),
    ) { (tops, timelines, cards, bottoms), constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val target = spacing.touchTarget.roundToPx()
        val timelineFloor = timelineMinHeight(height.toDp()).roundToPx()
        fun upTo(max: Int) = Constraints(maxWidth = width, maxHeight = max.coerceAtLeast(0))
        var left = height
        val bottomPlaced = arrayOfNulls<Placeable>(bottoms.size)
        for (i in bottoms.indices.reversed()) {
            val budget = if (i == bottoms.lastIndex) {
                val pending = if (cards.isEmpty()) 0 else target
                val preferred = height - TOP_BAR_HEIGHT.roundToPx() - timelineFloor - pending
                val field = ceil(lineHeight.toPx()).toInt() + fieldPadding.calculateTopPadding().roundToPx() +
                    fieldPadding.calculateBottomPadding().roundToPx()
                val controls = target + maxOf(TextFieldDefaults.MinHeight.roundToPx(), field)
                // Match Composer: once it leaves compact mode, its two padding layers also
                // have to fit. Otherwise crossing the threshold takes space from the caret.
                val compact = maxOf(controls, preferred).toDp() < (spacing.touchTarget + spacing.sm + spacing.xs) * 2
                val padding = if (compact) 0 else 2 * (spacing.sm.roundToPx() + spacing.xs.roundToPx())
                maxOf(preferred, controls + padding)
            } else left
            bottomPlaced[i] = bottoms[i].measure(upTo(minOf(left, budget))).also { left -= it.height }
        }
        val topPlaced = tops.map { child -> child.measure(upTo(left)).also { left -= it.height } }
        left = left.coerceAtLeast(0)
        // If the header grew, allow a partially visible row rather than losing the timeline.
        val cardRow = if (cards.isEmpty()) 0 else minOf(target / 2, left / 3)
        val floor = timelineFloor.coerceAtMost(left - cardRow)
        var cap = minOf(height / 2, left - floor)
        val cardPlaced = cards.map { child ->
            child.measure(upTo(cap)).also {
                cap -= it.height
                left -= it.height
            }
        }
        val rest = left.coerceAtLeast(0)
        val timelinePlaced = timelines.map { it.measure(Constraints(maxWidth = width, minHeight = rest, maxHeight = rest)) }
        layout(width, height) {
            var y = 0
            (topPlaced + timelinePlaced + cardPlaced + bottomPlaced.filterNotNull()).forEach {
                it.placeRelative(0, y)
                y += it.height
            }
        }
    }
}

/** The timeline with its reasoning and tool cards, taking the height the other parts leave. */
@Composable
private fun ChatTimeline(
    timeline: TimelineState,
    onTimelineIntent: (TimelineIntent) -> Unit,
    reasoning: ReasoningState,
    onReasoningIntent: (ReasoningIntent) -> Unit,
    tool: ToolState,
    onToolIntent: (ToolIntent) -> Unit,
    userActions: UserActionsSlot,
) {
    Timeline(
        state = timeline,
        onIntent = onTimelineIntent,
        reasoningCard = { item ->
            reasoning.cards[item.key]?.let { card ->
                ReasoningCard(item.key, card, onReasoningIntent, Modifier.testTag(ChatSlotTags.reasoning(item.key)))
            }
        },
        toolCard = { item ->
            tool.cards[item.key]?.let { card ->
                ToolCard(item.key, card, onToolIntent, Modifier.testTag(ChatSlotTags.tool(item.key)))
            }
        },
        modifier = Modifier.fillMaxSize().testTag(ChatSlotTags.TIMELINE),
        userActions = userActions,
    )
}

private fun hasInteractions(forms: FormsState, permissions: PermissionsState): Boolean =
    forms.cards.isNotEmpty() || permissions.cards.isNotEmpty() || forms.error != null || permissions.error != null

/**
 * The pending permission requests, then the pending forms, oldest first, each in its card's slot
 * and keyed by its ID, so a card keeps what it remembers as others come and go, with each list's
 * failure after it. At most as tall as [ChatColumn] lets it be, scrolling beyond that; nothing
 * when there is nothing to show.
 */
@Composable
private fun Interactions(
    forms: FormsState,
    onFormIntent: (FormIntent) -> Unit,
    permissions: PermissionsState,
    onPermissionIntent: (PermissionIntent) -> Unit,
) {
    val formsError = forms.error
    val permissionsError = permissions.error
    Column(
        Modifier
            .fillMaxWidth()
            .testTag(ChatSlotTags.INTERACTIONS)
            .verticalScroll(rememberScrollState()),
    ) {
        permissions.cards.forEach { card ->
            key(card.requestId.value) {
                PermissionCard(
                    card,
                    onPermissionIntent,
                    Modifier.fillMaxWidth().testTag(ChatSlotTags.permission(card.requestId)),
                )
            }
        }
        if (permissionsError != null) {
            PermissionListError(
                permissionsError,
                onPermissionIntent,
                Modifier.fillMaxWidth().testTag(ChatSlotTags.PERMISSIONS_ERROR),
            )
        }
        forms.cards.forEach { card ->
            key(card.formId.value) {
                FormCard(card, onFormIntent, Modifier.fillMaxWidth().testTag(ChatSlotTags.form(card.formId)))
            }
        }
        if (formsError != null) {
            FormListError(formsError, onFormIntent, Modifier.fillMaxWidth().testTag(ChatSlotTags.FORMS_ERROR))
        }
    }
}
