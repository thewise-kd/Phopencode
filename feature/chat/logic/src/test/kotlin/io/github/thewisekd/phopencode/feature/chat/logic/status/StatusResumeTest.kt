package io.github.thewisekd.phopencode.feature.chat.logic.status

import io.github.thewisekd.phopencode.core.model.Session
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionError
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ActiveChatSession
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatConnection
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatStatus
import io.github.thewisekd.phopencode.feature.chat.logic.contract.OTHER_PROFILE
import io.github.thewisekd.phopencode.feature.chat.logic.contract.PROFILE
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Reconnect while no connection stands (P15.16): the chat asks the manager to resume the connection
 * that last stood, once, and so never reaches a server that did not stand last.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StatusResumeTest {
    private val sessionId = SessionId("ses_status_resume")

    private suspend fun TestScope.connected(): ChatConnection {
        val connection = ChatConnection(backgroundScope)
        connection.arrange = { it.sessions.seed(Session(id = sessionId, title = "Bound")) }
        connection.connect()
        runCurrent()
        assertIs<ConnectionState.Connected>(connection.manager.state.value)
        return connection
    }

    private fun TestScope.chat(connection: ChatConnection): DefaultStatusPresenter {
        val chat = ActiveChatSession(sessionId, connection.manager, backgroundScope)
        val presenter = DefaultStatusPresenter(chat, connection.manager, backgroundScope)
        runCurrent()
        return presenter
    }

    /** The standing connection drops, and every attempt to make it again fails until they run out. */
    private fun TestScope.exhaust(connection: ChatConnection) {
        val seed = connection.arrange
        connection.arrange = { throw IllegalStateException("the server is away") }
        connection.manager.reconnect()
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        val ended = assertIs<ConnectionState.Error>(connection.manager.state.value)
        assertIs<ConnectionError.Unexpected>(ended.error)
        connection.arrange = seed
    }

    private fun ChatConnection.made(): Int = synchronized(clients) { clients.size }

    @Test
    fun `reconnect after the connection ended resumes the bound server's connection once`() = runTest {
        val connection = connected()
        val presenter = chat(connection)
        exhaust(connection)
        assertEquals(ChatStatus.Disconnected, presenter.state.value.status)
        val before = connection.made()

        presenter.onIntent(StatusIntent.Reconnect)
        runCurrent()

        assertIs<ConnectionState.Connected>(connection.manager.state.value)
        assertEquals(PROFILE.id, (connection.manager.state.value as ConnectionState.Connected).server.profileId)
        assertEquals(before + 1, connection.made(), "one new connection")
        assertEquals(ChatStatus.Idle, presenter.state.value.status)
    }

    @Test
    fun `reconnect pressed twice while the resumed connection is made starts one`() = runTest {
        val connection = connected()
        val presenter = chat(connection)
        exhaust(connection)
        val before = connection.made()

        presenter.onIntent(StatusIntent.Reconnect)
        presenter.onIntent(StatusIntent.Reconnect)
        runCurrent()

        assertIs<ConnectionState.Connected>(connection.manager.state.value)
        assertEquals(before + 1, connection.made())
    }

    @Test
    fun `reconnect resumes only the profile that last stood, which shows as another server`() = runTest {
        val connection = connected()
        val presenter = chat(connection)
        connection.switchTo(OTHER_PROFILE)
        runCurrent()
        exhaust(connection)

        presenter.onIntent(StatusIntent.Reconnect)
        runCurrent()

        val now = assertIs<ConnectionState.Connected>(connection.manager.state.value)
        assertEquals(OTHER_PROFILE.id, now.server.profileId, "never the bound server's profile")
        assertEquals(ChatStatus.OtherServer, presenter.state.value.status)
    }

    @Test
    fun `reconnect after a disconnect connects nothing`() = runTest {
        val connection = connected()
        val presenter = chat(connection)
        connection.manager.disconnect()
        runCurrent()
        val before = connection.made()

        presenter.onIntent(StatusIntent.Reconnect)
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(ConnectionState.Idle, connection.manager.state.value)
        assertEquals(before, connection.made())
    }
}
