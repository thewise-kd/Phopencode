package io.github.thewisekd.phopencode.feature.chat.logic.composer

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api.InboxContent
import io.github.thewisekd.phopencode.core.api.InboxItem
import io.github.thewisekd.phopencode.core.api.MessageApi
import io.github.thewisekd.phopencode.core.api.OpencodeClient
import io.github.thewisekd.phopencode.core.api.Prompt
import io.github.thewisekd.phopencode.core.api.PromptDelivery
import io.github.thewisekd.phopencode.core.model.Message
import io.github.thewisekd.phopencode.core.model.MessageId
import io.github.thewisekd.phopencode.core.model.Session
import io.github.thewisekd.phopencode.core.model.SessionActivity
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.model.SessionStatus
import io.github.thewisekd.phopencode.core.model.Skill
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.core.session.reducer.SessionState
import io.github.thewisekd.phopencode.core.session.sync.SyncPhase
import io.github.thewisekd.phopencode.core.testing.api.FakeOpencodeClient
import io.github.thewisekd.phopencode.feature.chat.logic.contract.AttachmentError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatAvailability
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSession
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSessionState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PromptAttachment
import io.github.thewisekd.phopencode.feature.chat.logic.palette.DefaultPalettePresenter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * A [ChatSession] the test drives: its state is set by hand, and [call] runs on [client] only while
 * [connected], as `ActiveChatSession` runs it only on the bound server.
 */
private class FakeChatSession(override val sessionId: SessionId) : ChatSession {
    val client = FakeOpencodeClient()

    val mutableState = MutableStateFlow(ChatSessionState())

    override val state: StateFlow<ChatSessionState> = mutableState

    @Volatile
    var connected = true

    var calls = 0
    var closeAfterEnqueue = false

    /** Every prompt the presenter handed over, as it handed it over. */
    val sent = mutableListOf<Prompt>()

    private val recording = object : OpencodeClient by client {
        override val messages: MessageApi = object : MessageApi by client.messages {
            override suspend fun prompt(sessionId: SessionId, prompt: Prompt): InboxItem {
                sent += prompt
                val item = client.messages.prompt(sessionId, prompt)
                if (closeAfterEnqueue) throw ApiException(ApiError.Closed, requestEnqueued = true)
                return item
            }
        }
    }

    override suspend fun <T> call(block: suspend (OpencodeClient) -> T): T {
        calls++
        if (!connected) throw ApiException(ApiError.Closed)
        return block(recording)
    }

    fun live(
        status: SessionStatus = SessionStatus.Idle,
        messages: List<Message> = emptyList(),
        inbox: List<InboxItem> = emptyList(),
    ) {
        mutableState.value = ChatSessionState(
            availability = ChatAvailability.Live,
            session = SessionState(
                Session(id = sessionId, title = "Chat"),
                status = status,
                messages = messages,
                inbox = inbox,
            ),
            phase = SyncPhase.Live,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultComposerPresenterTest {
    private val sessionId = SessionId("ses_composer")
    private val text = "fix the " + "build please"

    private fun TestScope.setup(
        status: SessionStatus = SessionStatus.Idle,
        initialSkillId: String? = null,
        onInitialSkillConsumed: () -> Unit = {},
    ): Pair<FakeChatSession, DefaultComposerPresenter> {
        val chat = FakeChatSession(sessionId)
        chat.client.sessions.seed(Session(id = sessionId, title = "Chat"))
        chat.live(status)
        val presenter = DefaultComposerPresenter(chat, backgroundScope, initialSkillId, onInitialSkillConsumed)
        runCurrent()
        return chat to presenter
    }

    private fun TestScope.events(presenter: DefaultComposerPresenter): List<ComposerEvent> {
        val seen = mutableListOf<ComposerEvent>()
        backgroundScope.launch { presenter.events.collect { seen += it } }
        return seen
    }

    private suspend fun FakeChatSession.prompts() = client.messages.inbox(sessionId)

    private fun FakeChatSession.promptCalls() = client.control.calls.count { it == "messages.prompt" }

    private fun FakeChatSession.stopCalls() = client.control.calls.count { it == "sessions.stop" }

    @Test
    fun `nothing runs in the constructor`() = runTest {
        val chat = FakeChatSession(sessionId)
        chat.live()
        val presenter = DefaultComposerPresenter(session = chat, scope = backgroundScope)

        assertEquals(ComposerState(), presenter.state.value)

        runCurrent()

        assertTrue(presenter.state.value.enabled)
    }

    @Test
    fun `the composer is enabled only while the session is live and loaded`() = runTest {
        val (chat, presenter) = setup()
        assertTrue(presenter.state.value.enabled)

        val loaded = chat.mutableState.value
        for (availability in listOf(
            ChatAvailability.Waiting,
            ChatAvailability.Reconnecting,
            ChatAvailability.NotConnected,
            ChatAvailability.OtherServer,
            ChatAvailability.Failed(ChatFailure.Unauthorized),
        )) {
            chat.mutableState.value = loaded.copy(availability = availability)
            runCurrent()
            assertFalse(presenter.state.value.enabled, "$availability")
        }

        chat.mutableState.value = ChatSessionState(availability = ChatAvailability.Live, session = null)
        runCurrent()
        assertFalse(presenter.state.value.enabled)

        chat.mutableState.value = loaded
        runCurrent()
        assertTrue(presenter.state.value.enabled)
    }

    @Test
    fun `running follows the session's status`() = runTest {
        val (chat, presenter) = setup()
        assertFalse(presenter.state.value.running)

        chat.live(SessionStatus.Running)
        runCurrent()
        assertTrue(presenter.state.value.running)
        assertTrue(presenter.state.value.canStop)

        chat.live(SessionStatus.Retrying(attempt = 1))
        runCurrent()
        assertTrue(presenter.state.value.running)

        chat.live(SessionStatus.Idle)
        runCurrent()
        assertFalse(presenter.state.value.running)
        assertFalse(presenter.state.value.canStop)
    }

    @Test
    fun `the draft follows typing`() = runTest {
        val (_, presenter) = setup()

        presenter.onIntent(ComposerIntent.DraftChanged(text))

        assertEquals(text, presenter.state.value.draft)
        assertTrue(presenter.state.value.canSend)
    }

    @Test
    fun `a send while idle goes trimmed with the server's default delivery and clears the draft`() = runTest {
        val (chat, presenter) = setup()
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DraftChanged("  $text \n"))

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt(text)), chat.sent)
        assertEquals(InboxContent.User(text), chat.prompts().single().content)
        with(presenter.state.value) {
            assertEquals("", draft)
            assertFalse(sending)
            assertNull(error)
        }
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)
    }

    @Test
    fun `every accepted prompt is announced, even when nobody collects for a while`() = runTest {
        val (chat, presenter) = setup()
        val count = 100

        repeat(count) {
            presenter.onIntent(ComposerIntent.DraftChanged("$text $it"))
            presenter.onIntent(ComposerIntent.Send)
            runCurrent()
        }
        assertEquals(count, chat.sent.size)

        val seen = events(presenter)
        runCurrent()

        assertEquals(List<ComposerEvent>(count) { ComposerEvent.Sent }, seen)
    }

    @Test
    fun `the draft stays until the server accepts the prompt, and repeated taps send once`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.stall()

        presenter.onIntent(ComposerIntent.Send)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        with(presenter.state.value) {
            assertTrue(sending)
            assertFalse(canSend)
            assertEquals(text, draft)
        }
        assertEquals(1, chat.promptCalls())

        chat.client.control.resume()
        runCurrent()

        assertEquals(1, chat.promptCalls())
        assertEquals(1, chat.prompts().size)
        assertEquals("", presenter.state.value.draft)
        assertFalse(presenter.state.value.sending)
    }

    @Test
    fun `the draft cannot change while a prompt is on its way`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.stall()
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        presenter.onIntent(ComposerIntent.DraftChanged("$text and more"))
        assertEquals(text, presenter.state.value.draft)

        chat.client.control.resume()
        runCurrent()
        assertEquals("", presenter.state.value.draft)
    }

    @Test
    fun `a failed send keeps the text and shows the error`() = runTest {
        val (chat, presenter) = setup()
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.failNext(ApiError.Network)

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        with(presenter.state.value) {
            assertEquals(text, draft)
            assertFalse(sending)
            assertEquals(ComposerError(ComposerAction.Send, ChatFailure.Unreachable, SendFailure.Network), error)
            assertTrue(canSend)
        }
        assertTrue(seen.isEmpty())
        assertEquals(1, chat.promptCalls())

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(2, chat.promptCalls())
        assertEquals("", presenter.state.value.draft)
        assertNull(presenter.state.value.error)
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)
    }

    @Test
    fun `closed before dispatch keeps the text without an uncertain delivery warning`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.connected = false

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(text, presenter.state.value.draft)
        assertEquals(ComposerError(ComposerAction.Send, ChatFailure.NotConnected), presenter.state.value.error)
        assertTrue(chat.sent.isEmpty())
        assertEquals(0, chat.promptCalls())
    }

    @Test
    fun `client closed after binding but before enqueue does not warn about uncertain delivery`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.failNext(ApiError.Closed)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(text, chat.sent.single().text)
        assertTrue(chat.prompts().isEmpty())
        assertEquals(ComposerError(ComposerAction.Send, ChatFailure.NotConnected), presenter.state.value.error)
    }

    @Test
    fun `closed after enqueue warns to check history without resending`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.closeAfterEnqueue = true
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(1, chat.prompts().size)
        assertEquals(text, chat.sent.single().text)
        assertEquals(text, presenter.state.value.draft)
        assertEquals(SendFailure.Network, presenter.state.value.error?.sendFailure)
    }

    @Test
    fun `the error can be dismissed`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.failNext(ApiError.Timeout)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        presenter.onIntent(ComposerIntent.DismissError)

        assertNull(presenter.state.value.error)
        assertEquals(text, presenter.state.value.draft)
    }

    @Test
    fun `nothing is sent while disabled or blank`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged("   "))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        chat.mutableState.value = chat.mutableState.value.copy(availability = ChatAvailability.Reconnecting)
        runCurrent()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(0, chat.calls)
        assertEquals(text, presenter.state.value.draft)
    }

    @Test
    fun `while running a prompt steers by default`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        presenter.onIntent(ComposerIntent.DraftChanged(text))

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt(text, delivery = PromptDelivery.Steer)), chat.sent)
        assertEquals(PromptDelivery.Steer, chat.prompts().single().delivery)
        assertEquals("", presenter.state.value.draft)
    }

    @Test
    fun `while running a prompt can be queued`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        presenter.onIntent(ComposerIntent.DeliveryChanged(PromptDelivery.Queue))
        presenter.onIntent(ComposerIntent.DraftChanged(text))

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(PromptDelivery.Queue, presenter.state.value.delivery)
        assertEquals(listOf(Prompt(text, delivery = PromptDelivery.Queue)), chat.sent)
        assertEquals(PromptDelivery.Queue, chat.prompts().single().delivery)
    }

    @Test
    fun `a queue choice is not sent when the session is idle`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Idle)
        presenter.onIntent(ComposerIntent.DeliveryChanged(PromptDelivery.Queue))
        presenter.onIntent(ComposerIntent.DraftChanged(text))

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt(text, delivery = null)), chat.sent)
    }

    @Test
    fun `stop interrupts the running work once`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        chat.client.sessions.setActivity(sessionId, SessionActivity.Running)
        chat.client.control.stall()

        presenter.onIntent(ComposerIntent.Stop)
        presenter.onIntent(ComposerIntent.Stop)
        runCurrent()

        assertTrue(presenter.state.value.stopping)
        assertFalse(presenter.state.value.canStop)

        chat.client.control.resume()
        runCurrent()

        assertEquals(1, chat.stopCalls())
        assertFalse(presenter.state.value.stopping)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `nothing is stopped when nothing runs`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Idle)

        presenter.onIntent(ComposerIntent.Stop)
        runCurrent()

        assertEquals(0, chat.calls)
    }

    @Test
    fun `a failed stop shows the error even after a rejected photo`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        presenter.onIntent(ComposerIntent.ImageResult(null))
        assertEquals(AttachmentError.Image, presenter.state.value.attachmentError)
        chat.client.control.failNext(ApiError.Server(500))

        presenter.onIntent(ComposerIntent.Stop)
        runCurrent()

        assertFalse(presenter.state.value.stopping)
        assertNull(presenter.state.value.attachmentError)
        assertEquals(ComposerError(ComposerAction.Stop, ChatFailure.ServerFailed), presenter.state.value.error)
    }

    @Test
    fun `the typed text stays out of the printed state`() = runTest {
        val (_, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))

        assertFalse(presenter.state.value.toString().contains(text))
        assertFalse(presenter.toString().contains(text))
    }

    private val file = PromptAttachment.File("src/" + "secret-plan.md")
    private val agent = PromptAttachment.Agent("explore")
    private val skill = PromptAttachment.Skill("review")

    private fun image() = PendingImage(byteArrayOf(1, 2, 3), "image/png", "private.png")

    @Test
    fun `handoffs append without sending, preserve draft and attachments, and go with the next prompt`() = runTest {
        val (chat, presenter) = setup()
        val image = image()
        presenter.onIntent(ComposerIntent.DraftChanged("$text\n"))
        presenter.onIntent(ComposerIntent.Attach(agent))
        presenter.onIntent(ComposerIntent.Handoff(ChatHandoffPayload("excerpt", file.path, image)))
        presenter.onIntent(ComposerIntent.Handoff(ChatHandoffPayload(filePath = file.path)))
        runCurrent()
        assertEquals(0, chat.promptCalls())
        with(presenter.state.value) {
            assertEquals("$text\n\nexcerpt", draft)
            assertEquals(listOf(agent, file), attachments)
            assertEquals(listOf(image), images)
            assertFalse(toString().contains(image.fileName))
            assertFalse(toString().contains("excerpt"))
        }

        chat.client.control.stall()
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        val prompt = chat.sent.single()
        assertEquals("$text\n\nexcerpt", prompt.text)
        assertEquals(listOf(file.path), prompt.files)
        assertEquals(listOf(agent.id), prompt.agents)
        assertContentEquals(byteArrayOf(1, 2, 3), prompt.images.single().bytes)
        assertEquals(image.fileName, prompt.images.single().name)
        assertEquals(image.mimeType, prompt.images.single().mimeType)
        chat.client.control.resume()
        runCurrent()
        assertTrue(image.bytes.isEmpty())
        assertTrue(prompt.images.single().bytes.all { it == 0.toByte() })
        assertTrue(presenter.state.value.images.isEmpty())
    }

    @Test
    fun `images alone can be sent and there is a hard limit across picker and handoff`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        val images = List(4) { image() }
        images.forEach { presenter.onIntent(ComposerIntent.ImageResult(it)) }
        val fifth = image()
        presenter.onIntent(ComposerIntent.Handoff(ChatHandoffPayload(image = fifth)))
        assertTrue(fifth.bytes.isEmpty())
        assertEquals(AttachmentError.Limit, presenter.state.value.attachmentError)
        assertEquals(images, presenter.state.value.images)
        assertTrue(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        val sent = chat.sent.single()
        assertEquals("", sent.text)
        assertEquals(PromptDelivery.Steer, sent.delivery)
        assertEquals(4, sent.images.size)
        assertTrue(images.all { it.bytes.isEmpty() })
        assertFalse(presenter.state.value.canSend)
    }

    @Test
    fun `remove, rejected selection and screen close never retain discarded images`() = runTest {
        val (_, presenter) = setup()
        val one = image()
        val two = image()
        presenter.onIntent(ComposerIntent.ImageResult(one))
        presenter.onIntent(ComposerIntent.ImageResult(two))
        presenter.onIntent(ComposerIntent.RemoveImage(one))
        assertTrue(one.bytes.isEmpty())
        assertEquals(listOf(two), presenter.state.value.images)
        presenter.onIntent(ComposerIntent.ImageResult(null))
        assertEquals(AttachmentError.Image, presenter.state.value.attachmentError)
        presenter.onIntent(ComposerIntent.DismissError)
        assertNull(presenter.state.value.attachmentError)
        backgroundScope.cancel()
        runCurrent()
        assertTrue(two.bytes.isEmpty())
        val late = image()
        presenter.onIntent(ComposerIntent.ImageResult(late))
        assertTrue(late.bytes.isEmpty())
    }

    @Test
    fun `cancelling an in-flight prompt wipes the network copy and the draft image`() = runTest {
        val (chat, presenter) = setup()
        val image = image()
        chat.client.control.stall()
        presenter.onIntent(ComposerIntent.ImageResult(image))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        val bytes = chat.sent.single().images.single().bytes
        backgroundScope.cancel()
        runCurrent()
        assertTrue(image.bytes.isEmpty())
        assertTrue(bytes.all { it == 0.toByte() })
    }

    @Test
    fun `failed prompts wipe images but preserve typed text`() = runTest {
        val (chat, presenter) = setup()
        val image = image()
        presenter.onIntent(ComposerIntent.ImageResult(image))
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.failNext(ApiError.Network)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertTrue(chat.sent.single().images.single().bytes.all { it == 0.toByte() })
        assertTrue(image.bytes.isEmpty())
        assertTrue(presenter.state.value.images.isEmpty())
        assertEquals(text, presenter.state.value.draft)
        assertEquals(ChatFailure.Unreachable, presenter.state.value.error?.reason)
        assertTrue(presenter.state.value.error!!.imagesRemoved)
        assertEquals(SendFailure.Network, presenter.state.value.error?.sendFailure)
    }

    @Test
    fun `text and image sends preserve safe diagnostics without retrying or announcing a send`() = runTest {
        val (chat, presenter) = setup()
        val sent = events(presenter)
        val echo = "private.png data:image/png;base64,private"
        val failures = listOf(
            ApiError.Server(502, echo) to SendFailure.Http(502),
            ApiError.Unexpected(413, echo) to SendFailure.Http(413),
            ApiError.Unexpected(429, echo) to SendFailure.Http(429),
            ApiError.Network to SendFailure.Network,
            ApiError.Timeout to SendFailure.Timeout,
            ApiError.MalformedResponse to SendFailure.MalformedResponse,
            ApiError.VersionTooOld(echo) to SendFailure.VersionTooOld,
            ApiError.BadRequest(echo) to null,
            ApiError.Unexpected(detail = echo) to null,
        )
        for ((error, diagnostic) in failures) {
            val photo = image()
            presenter.onIntent(ComposerIntent.ImageResult(photo))
            chat.client.control.failNext(error)
            presenter.onIntent(ComposerIntent.Send)
            runCurrent()

            val state = presenter.state.value
            assertEquals(ComposerError(ComposerAction.Send, ChatFailure.of(error), diagnostic, imagesRemoved = true), state.error)
            assertFalse(state.toString().contains(echo))
            assertTrue(photo.bytes.isEmpty())
            assertTrue(state.images.isEmpty())
            assertFalse(state.canSend)
        }
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        for ((error, diagnostic) in failures) {
            chat.client.control.failNext(error)
            presenter.onIntent(ComposerIntent.Send)
            runCurrent()
            assertEquals(ComposerError(ComposerAction.Send, ChatFailure.of(error), diagnostic), presenter.state.value.error)
            assertEquals(text, presenter.state.value.draft)
        }
        assertEquals(2 * failures.size, chat.calls)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `missing local image bytes reject the whole prompt before contacting the server`() = runTest {
        val (chat, presenter) = setup()
        val first = image()
        val missing = image()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.ImageResult(first))
        presenter.onIntent(ComposerIntent.ImageResult(missing))
        missing.close()
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(0, chat.calls)
        assertEquals(SendFailure.ImageUnavailable, presenter.state.value.error?.sendFailure)
        assertTrue(presenter.state.value.error!!.imagesRemoved)
        assertTrue(first.bytes.isEmpty())
        assertTrue(presenter.state.value.images.isEmpty())
        assertEquals(text, presenter.state.value.draft)
    }

    @Test
    fun `a delayed skill lookup cannot send a photo picked after Send`() = runTest {
        val (chat, presenter) = setup()
        val palette = DefaultPalettePresenter(route = ChatRoute.Chat(sessionId.value), scope = backgroundScope, session = chat)
        chat.client.catalog.setSkills(listOf(Skill(id = "review", name = "review", path = "review.md", content = "review")))
        presenter.onIntent(ComposerIntent.DraftChanged("/review"))
        chat.client.control.stall()
        val draft = presenter.state.value
        palette.onIntent(PaletteIntent.Submit(draft.draft, draft.revision))
        runCurrent()
        assertTrue(palette.state.value.running)

        val photo = image()
        presenter.onIntent(ComposerIntent.ReadingImage)
        presenter.onIntent(ComposerIntent.ImageResult(photo))
        chat.client.control.resume()
        val event = palette.events.first() as PaletteEvent.SendSkill
        presenter.onIntent(ComposerIntent.SendSkill(event.from, event.text, event.skill, event.revision))
        runCurrent()

        assertTrue(chat.sent.isEmpty())
        assertEquals(listOf(photo), presenter.state.value.images)
        assertTrue(presenter.state.value.canSend)

        val retry = presenter.state.value
        palette.onIntent(PaletteIntent.Submit(retry.draft, retry.revision))
        val fresh = palette.events.first() as PaletteEvent.SendSkill
        presenter.onIntent(ComposerIntent.SendSkill(fresh.from, fresh.text, fresh.skill, fresh.revision))
        runCurrent()
        assertEquals(1, chat.sent.single().images.size)
    }

    @Test
    fun `a delayed prompt or command cannot use a changed draft even with identical text`() = runTest {
        val (chat, presenter) = setup()
        val draft = "/hello"
        presenter.onIntent(ComposerIntent.DraftChanged(draft))
        val photo = image()
        val edits = listOf(
            ComposerIntent.Handoff(ChatHandoffPayload(image = photo)),
            ComposerIntent.RemoveImage(photo),
            ComposerIntent.Attach(file),
            ComposerIntent.Detach(file),
            ComposerIntent.DeliveryChanged(PromptDelivery.Queue),
            ComposerIntent.DraftChanged("/other"),
        )
        for (edit in edits) {
            val revision = presenter.state.value.revision
            presenter.onIntent(edit)
            presenter.onIntent(ComposerIntent.DraftChanged(draft))
            presenter.onIntent(ComposerIntent.SendPrompt(draft, revision))
            presenter.onIntent(ComposerIntent.DraftChanged("", expectedRevision = revision))
            runCurrent()
            assertTrue(chat.sent.isEmpty())
            assertEquals(draft, presenter.state.value.draft)
        }
        presenter.onIntent(ComposerIntent.SendPrompt(draft, presenter.state.value.revision))
        runCurrent()
        assertEquals(draft, chat.sent.single().text)
    }

    @Test
    fun `a slow picker read never sends a partial draft or submits automatically when done`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.ReadingImage)
        assertFalse(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        presenter.onIntent(ComposerIntent.SendSkill(text, text, skill, presenter.state.value.revision))
        presenter.onIntent(ComposerIntent.ImageResult(image()))
        runCurrent()
        assertTrue(presenter.state.value.canSend)
        assertEquals(0, chat.promptCalls())
    }

    @Test
    fun `a palette data URI is rejected as a file and never reaches Prompt`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.Attach(PromptAttachment.File("  dAtA:private")))
        assertEquals(AttachmentError.File, presenter.state.value.attachmentError)
        assertTrue(presenter.state.value.attachments.isEmpty())
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(listOf(Prompt(text)), chat.sent)
    }

    @Test
    fun `attachments go along as the prompt's files, agents and skills, and clear once accepted`() = runTest {
        val (chat, presenter) = setup()
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Attach(file))
        presenter.onIntent(ComposerIntent.Attach(agent))
        presenter.onIntent(ComposerIntent.Attach(skill))
        presenter.onIntent(ComposerIntent.Attach(PromptAttachment.File("README.md")))
        assertEquals(listOf(file, agent, skill, PromptAttachment.File("README.md")), presenter.state.value.attachments)

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(
            listOf(Prompt(text, files = listOf(file.path, "README.md"), agents = listOf("explore"), skills = listOf("review"))),
            chat.sent,
        )
        assertEquals(emptyList(), presenter.state.value.attachments)
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)
    }

    @Test
    fun `the same attachment is held once`() = runTest {
        val (_, presenter) = setup()

        presenter.onIntent(ComposerIntent.Attach(file))
        presenter.onIntent(ComposerIntent.Attach(PromptAttachment.File(file.path)))
        presenter.onIntent(ComposerIntent.Attach(agent))
        presenter.onIntent(ComposerIntent.Attach(agent))

        assertEquals(listOf(file, agent), presenter.state.value.attachments)
    }

    @Test
    fun `an attachment can be taken off`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.Attach(file))
        presenter.onIntent(ComposerIntent.Attach(skill))

        presenter.onIntent(ComposerIntent.Detach(file))
        presenter.onIntent(ComposerIntent.Detach(agent))
        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)

        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(listOf(Prompt(text, skills = listOf("review"))), chat.sent)
    }

    @Test
    fun `a failed send keeps the attachments`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Attach(file))
        chat.client.control.failNext(ApiError.Network)

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf<PromptAttachment>(file), presenter.state.value.attachments)
        assertEquals(text, presenter.state.value.draft)

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(listOf(file.path), chat.sent.last().files)
        assertEquals(emptyList(), presenter.state.value.attachments)
    }

    @Test
    fun `the attachments cannot change while a prompt is on its way`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Attach(file))
        chat.client.control.stall()
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        presenter.onIntent(ComposerIntent.Attach(agent))
        presenter.onIntent(ComposerIntent.Detach(file))
        assertEquals(listOf<PromptAttachment>(file), presenter.state.value.attachments)

        chat.client.control.resume()
        runCurrent()
        assertEquals(listOf(file.path), chat.sent.single().files)
        assertEquals(emptyList(), presenter.state.value.attachments)
    }

    @Test
    fun `attached paths stay out of the printed state and intents`() = runTest {
        val (_, presenter) = setup()
        presenter.onIntent(ComposerIntent.Attach(file))

        assertFalse(presenter.state.value.toString().contains(file.path))
        assertFalse(ComposerIntent.Attach(file).toString().contains(file.path))
        assertFalse(ComposerIntent.Detach(file).toString().contains(file.path))
    }

    // Skills (P9.33)

    @Test
    fun `a skill attached with nothing typed can be sent, with an empty text`() = runTest {
        val (chat, presenter) = setup()
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DraftChanged("   "))
        assertFalse(presenter.state.value.canSend)

        presenter.onIntent(ComposerIntent.Attach(skill))
        assertTrue(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt("", skills = listOf("review"))), chat.sent)
        assertEquals("", presenter.state.value.draft)
        assertEquals(emptyList(), presenter.state.value.attachments)
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)
    }

    @Test
    fun `only a skill lets a blank draft be sent`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.Attach(file))
        presenter.onIntent(ComposerIntent.Attach(agent))

        assertFalse(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(0, chat.promptCalls())

        chat.mutableState.value = chat.mutableState.value.copy(availability = ChatAvailability.NotConnected)
        runCurrent()
        presenter.onIntent(ComposerIntent.Attach(skill))
        assertFalse(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(0, chat.calls)
    }

    @Test
    fun `a sent skill goes with the rest of the draft and the attachments held, and clears them once accepted`() = runTest {
        val (chat, presenter) = setup(SessionStatus.Running)
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DeliveryChanged(PromptDelivery.Queue))
        presenter.onIntent(ComposerIntent.DraftChanged("/granny-workflow do X"))
        presenter.onIntent(ComposerIntent.Attach(file))
        presenter.onIntent(ComposerIntent.Attach(PromptAttachment.Skill("pdf")))

        presenter.onIntent(
            ComposerIntent.SendSkill(
                from = "/granny-workflow do X", text = "do X", skill = PromptAttachment.Skill("granny-workflow"),
                revision = presenter.state.value.revision,
            ),
        )
        runCurrent()

        assertEquals(
            listOf(
                Prompt(
                    "do X",
                    files = listOf(file.path),
                    skills = listOf("pdf", "granny-workflow"),
                    delivery = PromptDelivery.Queue,
                ),
            ),
            chat.sent,
        )
        assertEquals("", presenter.state.value.draft)
        assertEquals(emptyList(), presenter.state.value.attachments)
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)
    }

    @Test
    fun `a sent skill already attached goes once, and an empty text is sent empty`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged("/review"))
        presenter.onIntent(ComposerIntent.Attach(skill))

        presenter.onIntent(ComposerIntent.SendSkill("/review", "", skill, presenter.state.value.revision))
        runCurrent()

        assertEquals(listOf(Prompt("", skills = listOf("review"))), chat.sent)
    }

    @Test
    fun `a sent skill goes only while the composer holds the draft it came from`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged("/review now and more"))

        presenter.onIntent(ComposerIntent.SendSkill("/review now", "now", skill, presenter.state.value.revision))
        runCurrent()

        assertEquals(0, chat.calls)
        assertEquals("/review now and more", presenter.state.value.draft)
        assertFalse(presenter.state.value.sending)
    }

    @Test
    fun `a sent skill that fails keeps the draft and the attachments and shows the error`() = runTest {
        val (chat, presenter) = setup()
        val seen = events(presenter)
        presenter.onIntent(ComposerIntent.DraftChanged("/review now"))
        presenter.onIntent(ComposerIntent.Attach(file))
        chat.client.control.failNext(ApiError.Server(500))

        presenter.onIntent(ComposerIntent.SendSkill("/review now", "now", skill, presenter.state.value.revision))
        runCurrent()

        assertEquals("/review now", presenter.state.value.draft)
        assertEquals(listOf<PromptAttachment>(file), presenter.state.value.attachments)
        assertEquals(ComposerError(ComposerAction.Send, ChatFailure.ServerFailed, SendFailure.Http(500)), presenter.state.value.error)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a sent skill is sent once, and not while disabled`() = runTest {
        val (chat, presenter) = setup()
        presenter.onIntent(ComposerIntent.DraftChanged("/review"))
        chat.client.control.stall()
        val intent = ComposerIntent.SendSkill("/review", "", skill, presenter.state.value.revision)

        presenter.onIntent(intent)
        presenter.onIntent(intent)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertTrue(presenter.state.value.sending)
        chat.client.control.resume()
        runCurrent()
        assertEquals(1, chat.promptCalls())

        chat.mutableState.value = chat.mutableState.value.copy(availability = ChatAvailability.NotConnected)
        runCurrent()
        presenter.onIntent(ComposerIntent.DraftChanged("/review"))
        presenter.onIntent(intent.copy(revision = presenter.state.value.revision))
        runCurrent()
        assertEquals(1, chat.promptCalls())
    }

    @Test
    fun `a sent skill's draft and text stay out of what prints`() {
        val intent = ComposerIntent.SendSkill(from = "/review " + text, text = text, skill = skill, revision = 1)

        assertFalse(intent.toString().contains(text))
    }

    // Initial skill from session creation (P16.8)

    @Test
    fun `an initial skill starts attached, goes with the first prompt, and clears for the next`() = runTest {
        val chat = FakeChatSession(sessionId)
        chat.client.sessions.seed(Session(id = sessionId, title = "Chat"))
        chat.live()
        val presenter = DefaultComposerPresenter(session = chat, scope = backgroundScope, initialSkillId = "review")
        val seen = events(presenter)

        // Present before the collector runs, while still disabled.
        assertEquals(ComposerState(attachments = listOf(skill)), presenter.state.value)
        runCurrent()
        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)
        assertTrue(presenter.state.value.canSend)

        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt(text, skills = listOf("review"))), chat.sent)
        assertEquals(emptyList(), presenter.state.value.attachments)
        assertEquals(listOf<ComposerEvent>(ComposerEvent.Sent), seen)

        presenter.onIntent(ComposerIntent.DraftChanged("follow up"))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(Prompt("follow up"), chat.sent.last())
    }

    @Test
    fun `an initial skill can be sent with nothing typed`() = runTest {
        val (chat, presenter) = setup(initialSkillId = "review")

        assertTrue(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt("", skills = listOf("review"))), chat.sent)
        assertEquals(emptyList(), presenter.state.value.attachments)
    }

    @Test
    fun `an initial skill can be detached before sending`() = runTest {
        val (chat, presenter) = setup(initialSkillId = "review")

        presenter.onIntent(ComposerIntent.Detach(skill))
        assertEquals(emptyList(), presenter.state.value.attachments)
        assertFalse(presenter.state.value.canSend)

        presenter.onIntent(ComposerIntent.DraftChanged(text))
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf(Prompt(text)), chat.sent)
    }

    @Test
    fun `a failed first send keeps the initial skill for retry`() = runTest {
        var consumed = 0
        val (chat, presenter) = setup(initialSkillId = "review") { consumed++ }
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.client.control.failNext(ApiError.Network)

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)
        assertEquals(ComposerError(ComposerAction.Send, ChatFailure.Unreachable, SendFailure.Network), presenter.state.value.error)
        assertEquals(0, consumed)
        assertTrue(chat.prompts().isEmpty())

        presenter.onIntent(ComposerIntent.Send)
        runCurrent()

        assertEquals(List(2) { Prompt(text, skills = listOf("review")) }, chat.sent)
        assertEquals(InboxContent.User(text, skills = listOf("review")), chat.prompts().single().content)
        assertEquals(1, consumed)
        assertEquals(emptyList(), presenter.state.value.attachments)
    }

    @Test
    fun `history arriving after an empty snapshot supersedes only the automatic skill`() = runTest {
        var consumed = 0
        val (chat, presenter) = setup(initialSkillId = "review") { consumed++ }
        val other = PromptAttachment.Skill("explain")
        presenter.onIntent(ComposerIntent.Attach(other))
        presenter.onIntent(ComposerIntent.DraftChanged(text))
        chat.live(status = SessionStatus.Running)
        runCurrent()
        assertEquals(0, consumed)
        assertEquals(listOf<PromptAttachment>(skill, other), presenter.state.value.attachments)

        chat.live(messages = listOf(Message.User(id = MessageId("m1"), sessionId = sessionId, text = "remote")))
        runCurrent()
        assertEquals(1, consumed)
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(listOf(Prompt(text, skills = listOf("explain"))), chat.sent)
        assertEquals(1, consumed)
    }

    @Test
    fun `late inbox removes the untouched skill but a manual reattachment survives further updates`() = runTest {
        val (chat, presenter) = setup(initialSkillId = "review")
        val item = InboxItem(MessageId("m1"), sessionId, content = InboxContent.User("remote"), delivery = null)
        chat.live(inbox = listOf(item))
        runCurrent()
        assertFalse(presenter.state.value.canSend)
        presenter.onIntent(ComposerIntent.Attach(skill))
        chat.live(SessionStatus.Running, inbox = listOf(item))
        runCurrent()
        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)
    }

    @Test
    fun `a skill reattached after success is no longer pending when its own inbox update arrives`() = runTest {
        val (chat, presenter) = setup(initialSkillId = "review")
        presenter.onIntent(ComposerIntent.Send)
        runCurrent()
        presenter.onIntent(ComposerIntent.Attach(skill))
        chat.live(inbox = chat.prompts())
        runCurrent()
        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)
    }

    @Test
    fun `a blank initial skill is ignored`() = runTest {
        val (_, spaces) = setup(initialSkillId = "   ")
        val (_, empty) = setup(initialSkillId = "")

        assertEquals(emptyList(), spaces.state.value.attachments)
        assertFalse(spaces.state.value.canSend)
        assertEquals(emptyList(), empty.state.value.attachments)
        assertFalse(empty.state.value.canSend)
    }

    @Test
    fun `sending the same skill through the palette deduplicates an initial skill`() = runTest {
        val (chat, presenter) = setup(initialSkillId = "review")
        presenter.onIntent(ComposerIntent.DraftChanged("/review now"))

        presenter.onIntent(ComposerIntent.SendSkill("/review now", "now", skill, presenter.state.value.revision))
        runCurrent()

        assertEquals(listOf(Prompt("now", skills = listOf("review"))), chat.sent)
        assertEquals(emptyList(), presenter.state.value.attachments)
    }

    @Test
    fun `an initial skill is dropped when a restored session already has messages or inbox items`() = runTest {
        val withMessages = FakeChatSession(sessionId)
        withMessages.live(messages = listOf(Message.User(id = MessageId("m1"), sessionId = sessionId, text = "hi")))
        val presenterAfterMessages = DefaultComposerPresenter(
            session = withMessages,
            scope = backgroundScope,
            initialSkillId = "review",
        )
        runCurrent()
        assertEquals(emptyList(), presenterAfterMessages.state.value.attachments)

        val withInbox = FakeChatSession(sessionId)
        withInbox.live(
            inbox = listOf(
                InboxItem(
                    id = MessageId("m2"),
                    sessionId = sessionId,
                    content = InboxContent.User(text = "queued"),
                    delivery = PromptDelivery.Queue,
                ),
            ),
        )
        val presenterAfterInbox = DefaultComposerPresenter(
            session = withInbox,
            scope = backgroundScope,
            initialSkillId = "review",
        )
        runCurrent()
        assertEquals(emptyList(), presenterAfterInbox.state.value.attachments)
    }

    @Test
    fun `recreating the composer after a successful send does not attach the skill a second time`() = runTest {
        val (chat, first) = setup(initialSkillId = "review")
        first.onIntent(ComposerIntent.Send)
        runCurrent()
        val accepted = chat.prompts().single()

        chat.mutableState.value = ChatSessionState()
        val restored = DefaultComposerPresenter(session = chat, scope = backgroundScope, initialSkillId = "review")
        runCurrent()
        assertFalse(restored.state.value.canSend)
        chat.live(inbox = listOf(accepted))
        runCurrent()
        assertFalse(restored.state.value.canSend)

        restored.onIntent(ComposerIntent.DraftChanged("follow up"))
        restored.onIntent(ComposerIntent.Send)
        runCurrent()
        assertEquals(listOf(Prompt("", skills = listOf("review")), Prompt("follow up")), chat.sent)
    }

    @Test
    fun `a skill detached and manually re-attached before sync stays even if the session has messages`() = runTest {
        val chat = FakeChatSession(sessionId)
        val presenter = DefaultComposerPresenter(session = chat, scope = backgroundScope, initialSkillId = "review")

        val original = presenter.state.value.attachments.single()
        presenter.onIntent(ComposerIntent.Detach(original))
        presenter.onIntent(ComposerIntent.Attach(original))
        chat.live(messages = listOf(Message.User(id = MessageId("m1"), sessionId = sessionId, text = "hi")))
        runCurrent()

        assertEquals(listOf<PromptAttachment>(skill), presenter.state.value.attachments)
    }
}
