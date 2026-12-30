package io.github.thewisekd.phopencode.feature.chat.logic.contract

import io.github.thewisekd.phopencode.core.api.PromptDelivery
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PromptAttachment

/**
 * Writing and sending a prompt, and stopping the running work (P6.5, P6.6).
 *
 * Where it comes from: [running] from `SessionState.status` of the chat's [ChatSession]; [enabled]
 * while its availability is `Live` with the session loaded. Sending is `MessageApi.prompt` with the
 * draft as `Prompt.text`, through `ChatSession.call`; while the session runs, [delivery] goes along
 * as `Prompt.delivery` (steer interjects, queue waits for the end), else the server's default.
 * [attachments] go along as `Prompt.files`, `Prompt.agents` and `Prompt.skills`, by kind, in the
 * order attached; a skill by its ID. A draft with a skill attached may be blank: it goes as an empty
 * `Prompt.text`, which the server takes, and the skill does the asking. The draft and the attachments are cleared only once the server accepted the
 * prompt: a failed send keeps them, and neither changes while a prompt is on its way. Stopping is
 * `SessionApi.stop`. [images] also allow empty text, but are discarded after every send attempt.
 *
 * @property draft The text as typed. Prints masked.
 * @property attachments What goes along with the draft, each once, in the order attached (P7.8
 *   picks them from the palette). Print as a count.
 * @property delivery How a prompt sent while running is handed over.
 * @property enabled The session is loaded and its server connected.
 * @property running The session's work is running.
 * @property sending A prompt is on its way; the draft waits.
 * @property stopping A stop is on its way.
 * @property error The last send or stop failed.
 * @property revision Identifies the text, attachments, images and delivery at a Send tap, without
 *   handing the palette any attachment data. Editing back to the same text is a new revision.
 */
data class ComposerState(
    val draft: String = "",
    val attachments: List<PromptAttachment> = emptyList(),
    val delivery: PromptDelivery = PromptDelivery.Steer,
    val enabled: Boolean = false,
    val running: Boolean = false,
    val sending: Boolean = false,
    val stopping: Boolean = false,
    val error: ComposerError? = null,
    val images: List<PendingImage> = emptyList(),
    val attachmentError: AttachmentError? = null,
    val readingImage: Boolean = false,
    val revision: Long = 0,
) {
    /**
     * Whether [ComposerIntent.Send] would send; while running it sends with [delivery]. A blank
     * draft is sent only with a skill or image attached.
     */
    val canSend: Boolean
        get() = enabled && !sending && !readingImage && hasContent

    /** Something to send: text, a skill or an image. */
    val hasContent: Boolean
        get() = draft.isNotBlank() || images.isNotEmpty() || attachments.any { it is PromptAttachment.Skill }

    /** Whether [ComposerIntent.Stop] would stop anything. */
    val canStop: Boolean
        get() = enabled && running && !stopping

    override fun toString(): String =
        "ComposerState(draft=***, attachments=${attachments.size}, delivery=$delivery, enabled=$enabled, " +
            "running=$running, sending=$sending, stopping=$stopping, error=$error)"
}

enum class AttachmentError { Image, Limit, File }

enum class ComposerAction {
    Send,
    Stop,
}

data class ComposerError(
    val action: ComposerAction,
    val reason: ChatFailure,
    val imageFailure: ImageSendFailure? = null,
) {
    val imagesRemoved: Boolean get() = imageFailure != null
}

/** Extra context for a failed prompt whose images were discarded. Never retain server text. */
sealed interface ImageSendFailure {
    data class Http(val status: Int) : ImageSendFailure
    data object Network : ImageSendFailure
    data object Timeout : ImageSendFailure
    data object MalformedResponse : ImageSendFailure
    data object VersionTooOld : ImageSendFailure
    data object Unavailable : ImageSendFailure

    /** [ComposerError.reason] already describes the failure. */
    data object Other : ImageSendFailure
}

sealed interface ComposerIntent {
    /** Ownership of any image passes to the composer, even on rejection. */
    data class Handoff(val payload: ChatHandoffPayload) : ComposerIntent

    /** The graph handles this by opening the system photo picker. */
    data object PickImage : ComposerIntent

    data object ReadingImage : ComposerIntent

    /** Transfers ownership of the selected image. Null indicates a read or picker failure. */
    data class ImageResult(val image: PendingImage?) : ComposerIntent

    data class RemoveImage(val image: PendingImage) : ComposerIntent

    /** Palette command completions may replace only the revision they came from. */
    data class DraftChanged(val draft: String, val expectedRevision: Long? = null) : ComposerIntent {
        override fun toString(): String = "DraftChanged(***)"
    }

    /** Adds [attachment] after the others; one already held is ignored. */
    data class Attach(val attachment: PromptAttachment) : ComposerIntent

    /** Takes [attachment] off; one not held is ignored. */
    data class Detach(val attachment: PromptAttachment) : ComposerIntent

    data class DeliveryChanged(val delivery: PromptDelivery) : ComposerIntent

    /** Sends [ComposerState.draft], trimmed. */
    data object Send : ComposerIntent

    /** The palette resolved a slash word as a plain prompt. Send only the original revision. */
    data class SendPrompt(val from: String, val revision: Long) : ComposerIntent {
        override fun toString(): String = "SendPrompt(***)"
    }

    /**
     * Sends [text] with [skill] after the attachments held, once, as [Send] does, with the same
     * delivery, guards, errors and clearing, but only while [ComposerState.draft] is still [from]:
     * the draft `/<skill id> text` the palette worked out (`PaletteEvent.SendSkill`). [text] may be
     * empty. Prints masked.
     */
    data class SendSkill(val from: String, val text: String, val skill: PromptAttachment.Skill, val revision: Long) : ComposerIntent {
        override fun toString(): String = "SendSkill(from=***, text=***, skill=$skill)"
    }

    data object Stop : ComposerIntent

    data object DismissError : ComposerIntent
}

sealed interface ComposerEvent {
    /** The server accepted a prompt; the chat brings the timeline back to the newest item. */
    data object Sent : ComposerEvent
}

interface ComposerPresenter : Presenter<ComposerState, ComposerIntent, ComposerEvent>
