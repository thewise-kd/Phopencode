package io.github.thewisekd.phopencode.feature.chat.ui.composer

import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.api.Prompt
import io.github.thewisekd.phopencode.core.api.PromptDelivery
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.core.ui.component.ErrorBanner
import io.github.thewisekd.phopencode.core.ui.icon.PhopencodeIcons
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.AttachmentError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import io.github.thewisekd.phopencode.feature.chat.ui.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/** The delivery chips' visible height; their touch target is the full 48dp. */
private val CHIP_HEIGHT = 32.dp

/** The check mark on the chosen delivery chip. */
private val CHECK_SIZE = 18.dp

/** How faint a delivery chip is while it cannot be tapped. */
private const val DISABLED_ALPHA = 0.38f

/** Reserve one scaled draft line and the action row before either layer of card padding. */
internal class ComposerHeights(val minimumPx: Int, private val paddedMinimumPx: Int) {
    fun isCompact(maxHeightPx: Int): Boolean = maxHeightPx < paddedMinimumPx
}

@Composable
internal fun composerHeights(): ComposerHeights {
    val spacing = PhopencodeTheme.spacing
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    val padding = TextFieldDefaults.contentPaddingWithoutLabel()
    return with(LocalDensity.current) {
        val field = ceil(lineHeight.toPx()).toInt() + padding.calculateTopPadding().roundToPx() +
            padding.calculateBottomPadding().roundToPx()
        val controls = spacing.touchTarget.roundToPx() + maxOf(TextFieldDefaults.MinHeight.roundToPx(), field)
        ComposerHeights(controls, controls + 2 * (spacing.sm.roundToPx() + spacing.xs.roundToPx()))
    }
}

/**
 * Writes and sends a prompt, and stops the running work (P6.6). Draws [state], sends [onIntent]; the
 * presenter decides everything.
 *
 * One rounded card holds it all: while running, the delivery choice, steer or queue, as two small
 * chips, the only time it goes along; a still note while a prompt is sent or the work stops; the
 * field, with a hint for `/` and `@` while empty; and under it [controls], as the chat's agent and
 * model chips, with the round button at the end.
 *
 * The button sends or stops, in the same place: while the work runs with nothing typed and no skill or image
 * attached it is Stop, in the error tone, enabled by [ComposerState.canStop]; otherwise it is Send,
 * enabled by [ComposerState.canSend], so a prompt typed while running is sent with the chosen
 * delivery rather than stopping the work. It is an icon, named for a screen reader. Sending and
 * stopping are still messages, not core/ui's `Loading`: its spinner never stops, and the app's
 * ActivityScenario tests would never come to rest. A dismissible error scrolls with the draft
 * when the composer has a height limit; otherwise it sits above the card.
 *
 * The field grows with the draft up to [COMPOSER_MAX_LINES] lines or its viewport, then scrolls
 * inside. On a short window scroll up for the delivery choice or tap the image count to reveal
 * the thumbnails. New errors show first.
 * The host handles the IME and `ChatScreen` applies the remaining `safeDrawingPadding`.
 * The composer only needs the space it is given.
 *
 * The draft is user data: it is drawn, never logged.
 */
@Composable
fun Composer(
    state: ComposerState,
    onIntent: (ComposerIntent) -> Unit,
    modifier: Modifier = Modifier,
    controls: @Composable RowScope.() -> Unit = {},
) {
    val spacing = PhopencodeTheme.spacing
    BoxWithConstraints(modifier) {
        val bounded = constraints.hasBoundedHeight
        val compact = composerHeights().isCompact(constraints.maxHeight)
        Column(
            modifier = Modifier.padding(horizontal = spacing.md, vertical = if (compact) 0.dp else spacing.sm),
            verticalArrangement = Arrangement.spacedBy(spacing.sm),
        ) {
            if (!bounded) ComposerError(state, onIntent)
            Surface(
                modifier = Modifier.fillMaxWidth().testTag(COMPOSER_CARD_TAG),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(vertical = if (compact) 0.dp else spacing.xs)) {
                    val imageStrip = remember { BringIntoViewRequester() }
                    val scope = rememberCoroutineScope()
                    var imagesVisible by remember(state.images.isNotEmpty()) { mutableStateOf(false) }
                    // Measure Send first. An unbounded parent already handles scrolling.
                    DraftContent(
                        state = state,
                        onIntent = onIntent,
                        modifier = if (bounded) Modifier.weight(1f, fill = false) else Modifier,
                        imageStrip = imageStrip,
                        onImagesVisible = { imagesVisible = it },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = spacing.sm, end = spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                    ) {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { controls() }
                        AttachImage(
                            state = state,
                            imagesVisible = imagesVisible,
                            showImages = { scope.launch { imageStrip.bringIntoView() } },
                            pickImage = { onIntent(ComposerIntent.PickImage) },
                        )
                        SendOrStop(state, onIntent)
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftContent(
    state: ComposerState,
    onIntent: (ComposerIntent) -> Unit,
    modifier: Modifier,
    imageStrip: BringIntoViewRequester,
    onImagesVisible: (Boolean) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val bounded = constraints.hasBoundedHeight
        val viewport = constraints.maxHeight
        val fieldLimit = if (bounded) Modifier.heightIn(max = maxHeight) else Modifier
        val content = if (bounded) {
            // Anchor the field as the IME shrinks the viewport, without fighting a user's
            // scroll. A new inline error instead starts at the top so it can be dismissed.
            // Return to the draft when the last thumbnail is removed, even with delivery chips.
            val scroll = key(state.attachmentError, state.error, state.images.isEmpty()) { rememberScrollState() }
            Modifier.verticalScroll(scroll, reverseScrolling = state.attachmentError == null && state.error == null)
        } else Modifier
        Column(content) {
            if (bounded) ComposerError(state, onIntent)
            if (state.running) DeliveryChoice(state, onIntent)
            when {
                state.sending -> StillProgress(stringResource(R.string.chat_composer_sending))
                state.stopping -> StillProgress(stringResource(R.string.chat_composer_stopping))
                state.readingImage -> StillProgress(stringResource(R.string.chat_composer_reading_image))
            }
            if (state.images.isNotEmpty()) {
                ImageChips(
                    state = state,
                    onIntent = onIntent,
                    modifier = Modifier.bringIntoViewRequester(imageStrip).onGloballyPositioned {
                        onImagesVisible(it.boundsInRoot().height >= minOf(viewport, it.size.height))
                    },
                )
            }
            // Keep the caret in the field's own viewport even when its parent scrolls.
            // Never save internal editing state: drafts belong to the in-memory presenter.
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                Field(state, onIntent, fieldLimit)
            }
        }
    }
}

@Composable
private fun ComposerError(state: ComposerState, onIntent: (ComposerIntent) -> Unit) {
    val attachmentError = state.attachmentError
    if (attachmentError != null) {
        ErrorBanner(
            message = when (attachmentError) {
                AttachmentError.Image -> stringResource(R.string.chat_composer_image_rejected)
                AttachmentError.Limit -> stringResource(R.string.chat_composer_image_limit, Prompt.MAX_IMAGES)
                AttachmentError.File -> stringResource(R.string.chat_composer_file_rejected)
            },
            onDismiss = { onIntent(ComposerIntent.DismissError) },
        )
    } else state.error?.let { error ->
        val reason = error.sendFailure?.message(error.imagesRemoved) ?: stringResource(error.reason.reasonRes())
        ErrorBanner(
            message = when {
                error.imagesRemoved -> stringResource(R.string.chat_composer_images_removed, reason)
                error.sendFailure != null -> reason
                else -> stringResource(R.string.chat_composer_error, stringResource(error.action.failedRes()), reason)
            },
            onDismiss = { onIntent(ComposerIntent.DismissError) },
        )
    }
}

@Composable
private fun SendFailure.message(imagesRemoved: Boolean): String = when (this) {
    is SendFailure.Http -> when {
        status != 413 -> stringResource(R.string.chat_composer_http_error, status)
        imagesRemoved -> stringResource(R.string.chat_composer_images_too_large, status)
        else -> stringResource(R.string.chat_composer_message_too_large, status)
    }
    SendFailure.Network -> stringResource(R.string.chat_composer_network_error)
    SendFailure.Timeout -> stringResource(R.string.chat_composer_timeout)
    SendFailure.MalformedResponse -> stringResource(R.string.chat_composer_unreadable_reply)
    SendFailure.VersionTooOld -> stringResource(R.string.chat_composer_server_too_old)
    SendFailure.ImageUnavailable -> stringResource(R.string.chat_composer_image_unavailable)
}

/** Reveal clipped thumbnails before offering another pick, even at the attachment limit. */
@Composable
private fun AttachImage(state: ComposerState, imagesVisible: Boolean, showImages: () -> Unit, pickImage: () -> Unit) {
    val count = state.images.size
    val reveal = count > 0 && !imagesVisible
    val action = stringResource(if (reveal) R.string.chat_composer_show_images else R.string.chat_composer_attach_image)
    val description = if (count > 0) stringResource(R.string.chat_composer_image_count, count) else null
    IconButton(
        onClick = if (reveal) showImages else pickImage,
        enabled = !state.sending && (reveal || (state.enabled && !state.readingImage && count < Prompt.MAX_IMAGES)),
        modifier = Modifier.size(48.dp).testTag(COMPOSER_ATTACH_TAG).semantics {
            if (description != null) {
                stateDescription = description
                liveRegion = LiveRegionMode.Polite
            }
        },
    ) {
        if (count == 0) {
            Icon(PhopencodeIcons.Attach, action)
        } else {
            // Keep the single digit inside the round icon, even with large system fonts.
            Box(Modifier.size(32.dp)) {
                Icon(PhopencodeIcons.Attach, action, Modifier.align(Alignment.BottomStart))
                Badge(Modifier.align(Alignment.TopEnd).size(18.dp).clearAndSetSemantics {}) {
                    val digit = with(LocalDensity.current) { 12.dp.toSp() }
                    Text(count.toString(), fontSize = digit, lineHeight = digit, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ImageChips(state: ComposerState, onIntent: (ComposerIntent) -> Unit, modifier: Modifier) {
    Row(modifier.horizontalScroll(rememberScrollState()).padding(horizontal = PhopencodeTheme.spacing.sm)) {
        state.images.forEachIndexed { index, image ->
            key(image) {
                IconButton(
                    onClick = { onIntent(ComposerIntent.RemoveImage(image)) },
                    enabled = !state.sending,
                    modifier = Modifier.size(48.dp),
                ) {
                    Box {
                        val thumbnail by produceState<ImageBitmap?>(null, image) {
                            value = withContext(Dispatchers.Default) { thumbnail(image) }
                        }
                        thumbnail?.let {
                            Image(it, null, Modifier.size(40.dp).clip(MaterialTheme.shapes.small), contentScale = ContentScale.Crop)
                        }
                        Surface(
                            modifier = Modifier.align(Alignment.TopEnd),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.inverseSurface,
                        ) {
                            Icon(PhopencodeIcons.Close, stringResource(R.string.chat_composer_remove_image, index + 1), Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

/** Decode a small preview directly from memory, never through an image loader or disk cache. */
private fun thumbnail(image: PendingImage): ImageBitmap? {
    val bytes = image.bytes
    try {
        if (bytes.isEmpty()) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val edge = maxOf(options.outWidth, options.outHeight)
        if (edge !in 1..2048) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (edge / options.inSampleSize > 192) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    } finally {
        bytes.fill(0)
    }
}

/** The field: filled, on the card's color, with no label and a hint while empty. */
@Composable
private fun Field(state: ComposerState, onIntent: (ComposerIntent) -> Unit, modifier: Modifier) {
    val clear = Color.Transparent
    TextField(
        value = state.draft,
        onValueChange = { onIntent(ComposerIntent.DraftChanged(it)) },
        modifier = modifier.fillMaxWidth().testTag(COMPOSER_FIELD_TAG),
        enabled = state.enabled && !state.sending,
        placeholder = { Text(stringResource(R.string.chat_composer_field_hint)) },
        minLines = 1,
        maxLines = COMPOSER_MAX_LINES,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = clear,
            unfocusedContainerColor = clear,
            disabledContainerColor = clear,
            errorContainerColor = clear,
            focusedIndicatorColor = clear,
            unfocusedIndicatorColor = clear,
            disabledIndicatorColor = clear,
            errorIndicatorColor = clear,
        ),
    )
}

/**
 * The round button: Stop while the work runs and there is nothing to send; Send otherwise.
 */
@Composable
private fun SendOrStop(state: ComposerState, onIntent: (ComposerIntent) -> Unit) {
    val stops = state.running && !state.hasContent
    val colors = MaterialTheme.colorScheme
    FilledIconButton(
        onClick = { onIntent(if (stops) ComposerIntent.Stop else ComposerIntent.Send) },
        enabled = if (stops) state.canStop else state.canSend,
        modifier = Modifier.testTag(COMPOSER_ACTION_TAG),
        colors = if (stops) {
            IconButtonDefaults.filledIconButtonColors(containerColor = colors.error, contentColor = colors.onError)
        } else {
            IconButtonDefaults.filledIconButtonColors()
        },
    ) {
        Icon(
            imageVector = if (stops) PhopencodeIcons.Stop else PhopencodeIcons.Send,
            contentDescription = stringResource(if (stops) R.string.chat_composer_stop else R.string.chat_composer_send),
        )
    }
}

/**
 * Steer or queue, for a prompt sent while the work runs: two small chips, one choice, read as a
 * group of radio buttons. Locked while a prompt is on its way.
 */
@Composable
private fun DeliveryChoice(state: ComposerState, onIntent: (ComposerIntent) -> Unit) {
    val spacing = PhopencodeTheme.spacing
    Row(
        modifier = Modifier.padding(horizontal = spacing.md).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PromptDelivery.entries.forEach { delivery ->
            DeliveryChip(
                label = stringResource(delivery.labelRes()),
                selected = state.delivery == delivery,
                enabled = state.enabled && !state.sending,
                onClick = { onIntent(ComposerIntent.DeliveryChanged(delivery)) },
            )
        }
    }
}

@Composable
private fun DeliveryChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val spacing = PhopencodeTheme.spacing
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Surface(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(shape)
            .then(if (selected) Modifier else Modifier.border(BorderStroke(1.dp, colors.outlineVariant), shape))
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        shape = shape,
        color = if (selected) colors.secondaryContainer else Color.Transparent,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.heightIn(min = CHIP_HEIGHT).padding(horizontal = spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            if (selected) {
                Icon(PhopencodeIcons.Check, contentDescription = null, modifier = Modifier.size(CHECK_SIZE))
            }
            Text(text = label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * A still progress message, small. TalkBack hears the message, an indeterminate progress and a
 * polite live region, as for core/ui's `Loading`, but nothing animates.
 */
@Composable
private fun StillProgress(message: String) {
    val spacing = PhopencodeTheme.spacing
    Text(
        text = message,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.lg, vertical = spacing.xs)
            .clearAndSetSemantics {
                contentDescription = message
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                liveRegion = LiveRegionMode.Polite
            },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@StringRes
private fun PromptDelivery.labelRes(): Int = when (this) {
    PromptDelivery.Steer -> R.string.chat_composer_delivery_steer
    PromptDelivery.Queue -> R.string.chat_composer_delivery_queue
}

@StringRes
private fun ComposerAction.failedRes(): Int = when (this) {
    ComposerAction.Send -> R.string.chat_composer_failed_send
    ComposerAction.Stop -> R.string.chat_composer_failed_stop
}

@StringRes
private fun ChatFailure.reasonRes(): Int = when (this) {
    ChatFailure.NotConnected -> R.string.chat_composer_reason_not_connected
    ChatFailure.Unreachable -> R.string.chat_composer_reason_unreachable
    ChatFailure.Unauthorized -> R.string.chat_composer_reason_unauthorized
    ChatFailure.NotFound -> R.string.chat_composer_reason_not_found
    ChatFailure.Conflict -> R.string.chat_composer_reason_conflict
    ChatFailure.Rejected -> R.string.chat_composer_reason_rejected
    ChatFailure.ServerFailed -> R.string.chat_composer_reason_server_failed
    ChatFailure.Unknown -> R.string.chat_composer_reason_unknown
}
