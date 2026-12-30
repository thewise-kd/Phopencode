package io.github.thewisekd.phopencode.feature.chat.logic.composer

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api.OpencodeClient
import io.github.thewisekd.phopencode.core.api.Prompt
import io.github.thewisekd.phopencode.core.api.PromptImage
import io.github.thewisekd.phopencode.core.model.SessionStatus
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.feature.chat.logic.contract.AttachmentError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatAvailability
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSession
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSessionState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PromptAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * The composer of one chat (P6.5): the draft, sending it, and stopping the running work.
 *
 * - [ComposerState.enabled] while the chat's availability is `Live` with the session loaded, and
 *   [ComposerState.running] while its status is running or retrying.
 * - **Send** hands the trimmed draft to `MessageApi.prompt` through [ChatSession.call], so only to
 *   the server the chat is bound to. While the session runs, [ComposerState.delivery] goes along
 *   (steer interjects, queue waits for the end of the running work); while idle no delivery is sent
 *   and the server's default applies. One tap sends once: [ComposerState.sending] is set before the
 *   call starts, and a Send while it is set is ignored. Nothing is retried, since a prompt is not
 *   safe to repeat. The draft cannot change while the prompt is on its way and is cleared only once
 *   the server accepted it, with [ComposerEvent.Sent]; a failed send keeps it and shows the error.
 * - **Attachments** go along as the prompt's files, agents and skills, by kind and in the order
 *   attached, a skill by its ID; one already held is not added again. Like the draft, they cannot
 *   change while a prompt is on its way, and are cleared only once the server accepted it. With a
 *   skill attached, a blank draft is sent as an empty text.
 * - **Images** may also be sent alone. Wipe them and their wire copies after every attempt,
 *   even on failure. A destination owns its images until then, removal or scope cancellation.
 * - **SendSkill** is a send of the palette's `/<skill id> text`: [ComposerIntent.SendSkill]'s text
 *   with its skill after those attached, through the same path, only while the draft is still the
 *   one it came from.
 * - **Stop** calls `SessionApi.stop` through [ChatSession.call], once, only while something runs.
 *
 * Nothing runs in the constructor: following the session starts after a `yield()`. Nothing here
 * logs; the draft is user data and [ComposerState] prints it masked.
 *
 * @param session The chat's session; prompts and stops go through `ChatSession.call`, so only to
 *   the server the chat is bound to.
 * @param scope The screen's scope; the work started here stops with it.
 * @param initialSkillId The skill chosen when creating the session, for the first prompt only.
 * @param onInitialSkillConsumed Records that a restored chat must no longer seed the skill.
 */
class DefaultComposerPresenter(
    private val session: ChatSession,
    private val scope: CoroutineScope,
    initialSkillId: String? = null,
    private val onInitialSkillConsumed: () -> Unit = {},
) : ComposerPresenter {
    // Empty snapshots leave this pending: the first prompt might still come from another client.
    private var pendingSkill = initialSkillId?.takeIf { it.isNotBlank() }?.let { PromptAttachment.Skill(it) }

    private val mutableState = MutableStateFlow(ComposerState(attachments = listOfNotNull(pendingSkill)))

    override val state: StateFlow<ComposerState> = mutableState.asStateFlow()

    private val eventChannel = Channel<ComposerEvent>(Channel.UNLIMITED)

    override val events: Flow<ComposerEvent> = eventChannel.receiveAsFlow()

    init {
        scope.coroutineContext.job.invokeOnCompletion {
            mutableState.getAndUpdate { it.copy(images = emptyList()) }.images.forEach(PendingImage::close)
        }
        scope.launch {
            yield()
            session.state.collect(::follow)
        }
    }

    override fun onIntent(intent: ComposerIntent) {
        when (intent) {
            ComposerIntent.PickImage -> Unit // Handled by the graph.
            ComposerIntent.ReadingImage -> mutableState.update {
                if (it.sending) it else it.copy(readingImage = true, attachmentError = null)
            }
            is ComposerIntent.ImageResult -> receive(image = intent.image)
            is ComposerIntent.Handoff -> receive(image = intent.payload.image, payload = intent.payload)
            is ComposerIntent.RemoveImage -> {
                val removed = claim({ !it.sending && intent.image in it.images }) {
                    it.copy(images = it.images - intent.image, attachmentError = null)
                }
                if (removed != null) intent.image.close()
            }
            is ComposerIntent.DraftChanged -> edit {
                if (it.sending || (intent.expectedRevision != null && intent.expectedRevision != it.revision)) it
                else it.copy(draft = intent.draft)
            }
            is ComposerIntent.Attach -> edit {
                val attachment = intent.attachment
                when {
                    it.sending || attachment in it.attachments -> it
                    attachment is PromptAttachment.File && attachment.path.trimStart().startsWith("data:", ignoreCase = true) ->
                        it.copy(attachmentError = AttachmentError.File)
                    else -> it.copy(attachments = it.attachments + attachment)
                }
            }
            is ComposerIntent.Detach -> updateAttachments {
                if (it.sending) it else it.copy(attachments = it.attachments - intent.attachment)
            }
            is ComposerIntent.DeliveryChanged -> edit { it.copy(delivery = intent.delivery) }
            ComposerIntent.Send -> send({ it.canSend }) { it.draft.trim() to it.attachments }
            is ComposerIntent.SendPrompt -> send({ it.canSubmit(intent.from, intent.revision) }) { it.draft.trim() to it.attachments }
            is ComposerIntent.SendSkill -> send({ it.canSubmit(intent.from, intent.revision) }) {
                intent.text.trim() to it.attachments.let { held -> if (intent.skill in held) held else held + intent.skill }
            }
            ComposerIntent.Stop -> stop()
            ComposerIntent.DismissError -> mutableState.update { it.copy(error = null, attachmentError = null) }
        }
    }

    private fun ComposerState.canSubmit(from: String, revision: Long): Boolean =
        canSend && draft == from && this.revision == revision

    /** Publish the new revision atomically with an edit, including edits from handoffs and session history. */
    private inline fun edit(change: (ComposerState) -> ComposerState): ComposerState =
        mutableState.updateAndGet { it.revised(change(it)) }

    private fun ComposerState.revised(next: ComposerState): ComposerState =
        if (draft != next.draft || attachments != next.attachments || images != next.images || delivery != next.delivery) {
            next.copy(revision = revision + 1)
        } else {
            next
        }

    /** A return from another screen only edits the draft; it never submits through the palette. */
    private fun receive(image: PendingImage?, payload: ChatHandoffPayload? = null) {
        val fromPicker = payload == null
        val file = payload?.filePath?.let { PromptAttachment.File(it) }
        val snippet = payload?.text?.takeUnless { it.isBlank() }
        val next = edit { state ->
            if (!scope.isActive || state.sending) return@edit state
            val error = when {
                fromPicker && image == null -> AttachmentError.Image
                image != null && state.images.size >= Prompt.MAX_IMAGES -> AttachmentError.Limit
                else -> null
            }
            state.copy(
                draft = when {
                    snippet == null -> state.draft
                    state.draft.isBlank() -> snippet
                    state.draft.endsWith("\n\n") -> state.draft + snippet
                    state.draft.endsWith('\n') -> state.draft + "\n" + snippet
                    else -> state.draft + "\n\n" + snippet
                },
                attachments = if (file == null || file in state.attachments) state.attachments else state.attachments + file,
                images = if (image != null && error == null && image !in state.images) state.images + image else state.images,
                attachmentError = error,
                readingImage = state.readingImage && !fromPicker,
            )
        }
        if (image != null && image !in next.images) image.close()
    }

    private fun follow(chat: ChatSessionState) {
        val loaded = chat.session
        updateAttachments(chat) {
            it.copy(
                enabled = chat.availability == ChatAvailability.Live && loaded != null,
                running = loaded?.status.let { status -> status == SessionStatus.Running || status is SessionStatus.Retrying },
            )
        }
    }

    /** Retire the automatic attachment exactly once, never a later manual attachment of the same skill. */
    @Synchronized
    private fun updateAttachments(chat: ChatSessionState = session.state.value, change: (ComposerState) -> ComposerState) {
        val skill = pendingSkill
        val loaded = chat.session
        val hasHistory = loaded != null && (loaded.messages.isNotEmpty() || loaded.inbox.isNotEmpty())
        val next = edit {
            val changed = change(it)
            // Keep an in-flight prompt intact. Completion rechecks history, even on failure.
            if (skill != null && hasHistory && !changed.sending) {
                changed.copy(attachments = changed.attachments - skill)
            } else {
                changed
            }
        }
        if (skill != null && skill !in next.attachments) {
            pendingSkill = null
            onInitialSkillConsumed()
        }
    }

    /**
     * Sends what [content] makes of the claimed state, its text and attachments, if [allowed] holds;
     * the draft and the attachments clear once the server accepted it.
     */
    private inline fun send(
        allowed: (ComposerState) -> Boolean,
        content: (ComposerState) -> Pair<String, List<PromptAttachment>>,
    ) {
        val claimed = claim(allowed) { it.copy(sending = true, error = null, attachmentError = null) } ?: return
        val (text, attached) = content(claimed)
        scope.launch {
            val failure = try {
                submit(claimed, text, attached)
            } finally {
                claimed.images.forEach(PendingImage::close)
            }
            updateAttachments {
                if (failure == null) {
                    it.copy(draft = "", attachments = emptyList(), images = emptyList(), sending = false)
                } else {
                    it.copy(sending = false, images = emptyList(), error = failure)
                }
            }
            // Unlimited, so this never fails while the presenter lives: no accepted prompt goes unannounced.
            if (failure == null) eventChannel.trySend(ComposerEvent.Sent)
        }
    }

    private suspend fun submit(state: ComposerState, text: String, attached: List<PromptAttachment>): ComposerError? {
        val images = mutableListOf<PromptImage>()
        try {
            for (image in state.images) {
                val bytes = image.bytes
                if (bytes.isEmpty()) {
                    return ComposerError(ComposerAction.Send, ChatFailure.Rejected, SendFailure.ImageUnavailable, imagesRemoved = true)
                }
                images += PromptImage(bytes, image.mimeType, image.fileName)
            }
            val prompt = Prompt(
                text = text,
                files = attached.filterIsInstance<PromptAttachment.File>().map { it.path },
                agents = attached.filterIsInstance<PromptAttachment.Agent>().map { it.id },
                skills = attached.filterIsInstance<PromptAttachment.Skill>().map { it.id },
                delivery = state.delivery.takeIf { state.running },
                images = images,
            )
            return attempt(ComposerAction.Send, hasImages = images.isNotEmpty()) { client ->
                client.messages.prompt(session.sessionId, prompt)
            }
        } finally {
            images.forEach(PromptImage::clear)
        }
    }

    private fun stop() {
        claim({ it.canStop }) { it.copy(stopping = true, error = null, attachmentError = null) } ?: return
        scope.launch {
            val failure = attempt(ComposerAction.Stop) { client -> client.sessions.stop(session.sessionId) }
            mutableState.update { it.copy(stopping = false, error = failure ?: it.error) }
        }
    }

    /**
     * Sets [next] if [allowed] holds, atomically, so that two taps cannot both start the work.
     * Returns the state the work starts from, or null when it is not allowed.
     */
    private inline fun claim(allowed: (ComposerState) -> Boolean, next: (ComposerState) -> ComposerState): ComposerState? {
        while (true) {
            val current = mutableState.value
            if (!allowed(current)) return null
            if (mutableState.compareAndSet(current, current.revised(next(current)))) return current
        }
    }

    /** Runs [block] on the bound server; null when it succeeded, else why it failed. */
    private suspend fun attempt(
        action: ComposerAction,
        hasImages: Boolean = false,
        block: suspend (OpencodeClient) -> Unit,
    ): ComposerError? {
        var promptStarted = false
        return try {
            session.call { client ->
                promptStarted = action == ComposerAction.Send
                block(client)
            }
            null
        } catch (e: ApiException) {
            val diagnostic = when {
                action != ComposerAction.Send -> null
                // A closed client may have lost the reply to an already accepted prompt.
                promptStarted && e.error == ApiError.Closed -> SendFailure.Network
                else -> e.error.sendFailure()
            }
            ComposerError(action, ChatFailure.of(e.error), diagnostic, imagesRemoved = hasImages)
        }
    }

    private fun ApiError.sendFailure(): SendFailure? = when (this) {
        is ApiError.Server -> SendFailure.Http(status)
        is ApiError.Unexpected -> status?.let { SendFailure.Http(it) }
        ApiError.Network -> SendFailure.Network
        ApiError.Timeout -> SendFailure.Timeout
        ApiError.MalformedResponse -> SendFailure.MalformedResponse
        is ApiError.VersionTooOld -> SendFailure.VersionTooOld
        else -> null
    }
}
