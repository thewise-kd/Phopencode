package io.github.thewisekd.phopencode.feature.sessions.logic.list

import io.github.thewisekd.phopencode.core.model.Session
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.testing.api.FakeOpencodeClient
import io.github.thewisekd.phopencode.feature.sessions.logic.contract.SessionListIntent
import io.github.thewisekd.phopencode.feature.sessions.logic.contract.SessionsFailure
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Retry while not connected (P15.16) when the presenter misses the manager's states: a resumed
 * reconnect that fails before the presenter runs again must still leave the list not connected.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionListResumeTest {
    /** Runs what is dispatched to it only on [release], so a collector misses the states in between. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun release(): Boolean {
            if (queue.isEmpty()) return false
            while (queue.isNotEmpty()) queue.removeFirst().run()
            return true
        }
    }

    private fun session(id: String, at: Long) = Session(
        id = SessionId(id),
        title = "Title $id",
        directory = "/srv/app",
        updatedAt = Instant.fromEpochSeconds(at),
    )

    /** Runs the presenter and the manager until neither has anything left to do now. */
    private fun TestScope.settle(held: HeldDispatcher) {
        runCurrent()
        while (held.release()) runCurrent()
    }

    @Test
    fun `a resumed reconnect that fails before the list sees it leaves the list not connected, and Retry works again`() = runTest {
        // One attempt per run: a resumed reconnect that fails ends in an error at once, and may be
        // resumed again.
        val connection = SessionsConnection(backgroundScope, maxAttempts = 1)
        connection.server.sessions.seed(session("a", 1))
        connection.connect()
        runCurrent()
        val held = HeldDispatcher()
        val presenter = DefaultSessionListPresenter(
            directory = null,
            connection = connection.manager,
            scope = CoroutineScope(backgroundScope.coroutineContext + held),
        )
        settle(held)
        assertEquals(listOf("a"), presenter.state.value.rows.map { it.id.value })

        connection.dropForGood()
        settle(held)
        advanceTimeBy(10.seconds)
        settle(held)
        val ended = assertIs<ConnectionState.Error>(connection.manager.state.value)
        assertEquals(SessionsFailure.NotConnected, presenter.state.value.error)

        // The resumed attempt fails while the presenter runs nothing: it never sees it connect.
        connection.failNextConnect()
        presenter.onIntent(SessionListIntent.Retry)
        runCurrent()
        assertEquals(ended, connection.manager.state.value, "the resumed reconnect failed")
        settle(held)

        assertEquals(SessionsFailure.NotConnected, presenter.state.value.error)
        assertFalse(presenter.state.value.loading, "nothing loads while not connected")

        val next = FakeOpencodeClient()
        next.sessions.seed(session("b", 2))
        connection.server = next
        presenter.onIntent(SessionListIntent.Retry)
        settle(held)

        assertIs<ConnectionState.Connected>(connection.manager.state.value)
        assertNull(presenter.state.value.error)
        assertEquals(listOf("b"), presenter.state.value.rows.map { it.id.value })
    }

    @Test
    fun `retry with an empty list shows loading, never the empty state, while the resumed reconnect is made`() = runTest {
        val connection = SessionsConnection(backgroundScope)
        connection.connect()
        runCurrent()
        val held = HeldDispatcher()
        val presenter = DefaultSessionListPresenter(
            directory = null,
            connection = connection.manager,
            scope = CoroutineScope(backgroundScope.coroutineContext + held),
        )
        settle(held)
        assertTrue(presenter.state.value.isEmpty, "an empty server")

        connection.dropForGood()
        settle(held)
        advanceTimeBy(60.seconds)
        settle(held)
        assertIs<ConnectionState.Error>(connection.manager.state.value)
        assertEquals(SessionsFailure.NotConnected, presenter.state.value.error)
        val next = FakeOpencodeClient()
        next.sessions.seed(session("b", 2))
        connection.server = next

        presenter.onIntent(SessionListIntent.Retry)
        // The presenter runs while the manager has not gone past its first step.
        held.release()
        assertIs<ConnectionState.Ssh>(connection.manager.state.value)
        val waiting = presenter.state.value
        assertTrue(waiting.loading, "loading while the reconnect is made")
        assertNull(waiting.error)
        assertFalse(waiting.isEmpty, "never the empty state")

        settle(held)

        assertIs<ConnectionState.Connected>(connection.manager.state.value)
        assertFalse(presenter.state.value.loading)
        assertEquals(listOf("b"), presenter.state.value.rows.map { it.id.value })
    }
}
