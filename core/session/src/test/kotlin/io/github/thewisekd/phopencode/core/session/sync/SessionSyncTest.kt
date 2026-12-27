package io.github.thewisekd.phopencode.core.session.sync

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api.MessageQuery
import io.github.thewisekd.phopencode.core.api.Page
import io.github.thewisekd.phopencode.core.api.PageCursor
import io.github.thewisekd.phopencode.core.api.ServerEvent
import io.github.thewisekd.phopencode.core.api.SessionUpdate
import io.github.thewisekd.phopencode.core.api.SortOrder
import io.github.thewisekd.phopencode.core.model.MessageId
import io.github.thewisekd.phopencode.core.model.PermissionDecision
import io.github.thewisekd.phopencode.core.model.SessionActivity
import io.github.thewisekd.phopencode.core.model.SessionStatus
import io.github.thewisekd.phopencode.core.session.reducer.SessionReducer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class SessionSyncTest {
    private val fetchCalls = listOf(
        "sessions.get",
        "messages.inbox",
        "messages.list",
        "interactions.listForms",
        "interactions.listPermissions",
        "sessions.activeStatuses",
    )

    // Fetching on connect and reconnect

    @Test
    fun `on connect the session, every message page and the pending items are fetched`() = runTest {
        val f = SyncFixture(pageSize = 2)
        f.seedMessages(user(1), assistant(2, "answer two"), user(3), assistant(4, "answer four"), user(5))
        f.client.interactions.seedForm(form(1))
        f.client.interactions.seedForm(form(9, OTHER_SESSION))
        f.client.interactions.seedPermission(permission(1))
        f.client.sessions.setActivity(SESSION, SessionActivity.Running)
        assertEquals(SyncPhase.Connecting, f.phase)
        assertNull(f.sync.state.value.session)

        f.start(backgroundScope)
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(
            listOf(user(1), assistant(2, "answer two"), user(3), assistant(4, "answer four"), user(5)),
            f.session.messages,
        )
        assertEquals("first title", f.session.session.title)
        assertEquals(listOf(form(1)), f.session.forms)
        assertEquals(listOf(permission(1)), f.session.permissions)
        assertEquals(SessionStatus.Running, f.session.status)
        assertTrue(f.client.control.calls.count { it == "messages.list" } >= 3, "follows every cursor")
    }

    @Test
    fun `on reconnect messages and pending items are fetched again`() = runTest {
        val f = SyncFixture()
        f.start(backgroundScope)
        runCurrent()
        val before = f.client.control.calls.size

        f.client.events.drop()
        runCurrent()
        assertEquals(SyncPhase.Offline(ApiError.Network), f.phase)
        assertEquals(before, f.client.control.calls.size, "nothing is fetched while down")

        f.client.events.reconnect()
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertTrue(f.callsSince(before).containsAll(fetchCalls), "fetched again: ${f.callsSince(before)}")
    }

    // A missed event

    @Test
    fun `a missed event leaves the state equal to the fetched truth`() = runTest {
        val f = SyncFixture()
        f.seedMessages(user(1), assistant(2, "two"), user(3), assistant(4, "four"))
        f.client.interactions.seedForm(form(1))
        f.client.interactions.seedPermission(permission(1))
        f.client.sessions.setActivity(SESSION, SessionActivity.Running)
        f.start(backgroundScope)
        runCurrent()
        assertEquals(4, f.session.messages.size)

        f.client.events.drop()
        runCurrent()
        // While the stream is down, each of these sends an event that nobody receives.
        f.client.sessions.update(SESSION, SessionUpdate(title = "renamed"))
        f.client.interactions.replyForm(SESSION, form(1).id, emptyMap())
        f.client.interactions.replyPermission(SESSION, permission(1).id, PermissionDecision.Once)
        f.client.messages.stageRevert(SESSION, MessageId("msg_3"))
        f.client.messages.commitRevert(SESSION)
        f.client.interactions.seedForm(form(2))
        f.client.sessions.setActivity(SESSION, null)
        f.client.events.reconnect()
        runCurrent()

        val truth = SessionReducer(
            SESSION,
            f.client.sessions.get(SESSION),
            f.client.messages.list(SESSION, MessageQuery(order = SortOrder.Ascending)).items,
        ).state
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(listOf(user(1), assistant(2, "two")), f.session.messages)
        assertEquals(truth.messages, f.session.messages)
        assertEquals(truth.session, f.session.session)
        assertEquals("renamed", f.session.session.title)
        assertNull(f.session.session.revert)
        assertEquals(listOf(form(2)), f.session.forms)
        assertEquals(emptyList(), f.session.permissions)
        assertEquals(SessionStatus.Idle, f.session.status)
    }

    @Test
    fun `a missed event of a running message is healed by the fetched message`() = runTest {
        val f = SyncFixture()
        f.start(backgroundScope)
        runCurrent()
        f.emit(ServerEvent.StepStarted(SESSION, MessageId("msg_2"), meta = meta("evt_step", 2)))
        f.emit(ServerEvent.TextStarted(SESSION, MessageId("msg_2"), 0, meta("evt_start", 2)))
        f.emit(ServerEvent.TextDelta(SESSION, MessageId("msg_2"), 0, "Hel", meta("evt_d1", 2)))
        runCurrent()
        assertEquals("Hel", f.session.messages.single().firstText())

        f.client.events.drop()
        runCurrent()
        // The rest of the text and the step's end are missed; the server stored the message.
        f.seedMessages(assistant(2, "Hello there"))
        f.client.events.reconnect()
        runCurrent()

        assertEquals(listOf(assistant(2, "Hello there")), f.session.messages)
    }

    // Duplicates

    @Test
    fun `a duplicate event has no effect`() = runTest {
        val f = SyncFixture()
        f.start(backgroundScope)
        runCurrent()
        val delta = ServerEvent.TextDelta(SESSION, MessageId("msg_2"), 0, "Hi", meta("evt_delta", 2))
        val form = ServerEvent.FormCreated(form(5), meta("evt_form", 2))
        val reply = ServerEvent.FormReplied(SESSION, form(5).id, meta = meta("evt_reply", 3))

        f.emit(delta)
        f.emit(form)
        runCurrent()
        val once = f.sync.state.value
        f.emit(delta)
        f.emit(form)
        runCurrent()

        assertSame(once, f.sync.state.value)
        assertEquals("Hi", f.session.messages.single().firstText())

        f.emit(reply)
        f.emit(form)
        runCurrent()
        assertEquals(emptyList(), f.session.forms)
    }

    @Test
    fun `an event repeated after a reconnect has no effect`() = runTest {
        val f = SyncFixture()
        f.start(backgroundScope)
        runCurrent()
        val delta = ServerEvent.TextDelta(SESSION, MessageId("msg_2"), 0, "Hi", meta("evt_delta", 2))
        val asked = ServerEvent.PermissionAsked(permission(4), meta("evt_asked", 2))
        f.emit(delta)
        f.emit(asked)
        runCurrent()

        f.client.events.drop()
        runCurrent()
        // Meanwhile the server settled the request and stored the message.
        f.seedMessages(assistant(2, "Hi"))
        f.client.events.reconnect()
        runCurrent()
        val synced = f.sync.state.value
        f.emit(delta)
        f.emit(asked)
        runCurrent()

        assertSame(synced, f.sync.state.value)
        assertEquals(listOf(assistant(2, "Hi")), f.session.messages)
        assertEquals(emptyList(), f.session.permissions)
    }

    // Events during the fetch

    @Test
    fun `events arriving during the fetch are applied on top of it`() = runTest {
        val f = SyncFixture()
        f.seedMessages(user(1))
        f.client.interactions.seedPermission(permission(1))
        // The step below runs on the server, which says so when asked.
        f.client.sessions.setActivity(SESSION, SessionActivity.Running)
        f.client.control.stall()
        f.start(backgroundScope)
        runCurrent()
        assertEquals(SyncPhase.Syncing, f.phase)

        f.emit(ServerEvent.PermissionReplied(SESSION, permission(1).id, PermissionDecision.Once, meta("evt_p", 2)))
        f.emit(ServerEvent.FormCreated(form(2), meta("evt_f", 2)))
        f.emit(ServerEvent.StepStarted(SESSION, MessageId("msg_3"), meta = meta("evt_s", 3)))
        f.emit(ServerEvent.TextDelta(SESSION, MessageId("msg_3"), 0, "streamed", meta("evt_d", 3)))
        f.emit(ServerEvent.SessionRenamed(OTHER_SESSION, "not ours", meta("evt_o", 3)))
        runCurrent()
        assertNull(f.sync.state.value.session, "nothing half-built is shown")

        f.client.control.resume()
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(listOf(MessageId("msg_1"), MessageId("msg_3")), f.session.messages.map { it.id })
        assertEquals("streamed", f.session.messages[1].firstText())
        assertEquals(listOf(form(2)), f.session.forms)
        assertEquals(emptyList(), f.session.permissions)
        assertEquals("first title", f.session.session.title)
        assertEquals(SessionStatus.Running, f.session.status)
    }

    @Test
    fun `during a resync the previous state stays and takes live events`() = runTest {
        val f = SyncFixture()
        f.seedMessages(user(1))
        f.start(backgroundScope)
        runCurrent()

        f.client.events.drop()
        runCurrent()
        f.client.control.stall()
        f.client.events.reconnect()
        runCurrent()
        assertEquals(SyncPhase.Syncing, f.phase)
        f.emit(ServerEvent.FormCreated(form(3), meta("evt_f", 3)))
        runCurrent()

        assertEquals(listOf(user(1)), f.session.messages)
        assertEquals(listOf(form(3)), f.session.forms)

        f.client.control.resume()
        runCurrent()
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(listOf(form(3)), f.session.forms, "the buffered event is applied to the fetched truth too")
    }

    // Failures

    @Test
    fun `a fetch failing midway keeps the previous state and retries from the start`() = runTest {
        val f = SyncFixture(pageSize = 2)
        f.seedMessages(user(1))
        f.start(backgroundScope)
        runCurrent()
        val previous = f.sync.state.value.session

        f.client.events.drop()
        runCurrent()
        f.seedMessages(assistant(2, "two"), user(3), assistant(4, "four"), user(5))
        f.messages.arm(failOn = 2)
        val before = f.client.control.calls.size
        f.client.events.reconnect()
        runCurrent()

        val retrying = assertIs<SyncPhase.Retrying>(f.phase)
        assertEquals(ApiError.Network, retrying.error)
        assertEquals(1, retrying.attempt)
        assertSame(previous, f.sync.state.value.session, "no page of the failed attempt is merged")

        advanceTimeBy(1.seconds - 1.seconds / 1000)
        runCurrent()
        assertIs<SyncPhase.Retrying>(f.phase)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(listOf(user(1), assistant(2, "two"), user(3), assistant(4, "four"), user(5)), f.session.messages)
        assertEquals(2, f.callsSince(before).count { it == "sessions.get" }, "the retry starts over")
    }

    @Test
    fun `retries wait longer each time up to the maximum`() = runTest {
        val f = SyncFixture()
        f.client.control.failNext(ApiError.Server(503), times = 4)
        f.start(backgroundScope)
        runCurrent()
        val start = testScheduler.currentTime
        val attempts = mutableListOf<Pair<Int, Long>>()
        while (f.phase != SyncPhase.Live) {
            val phase = assertIs<SyncPhase.Retrying>(f.phase)
            if (attempts.lastOrNull()?.first != phase.attempt) {
                attempts += phase.attempt to testScheduler.currentTime - start
            }
            advanceTimeBy(100)
            runCurrent()
        }

        assertEquals(listOf(1, 2, 3, 4), attempts.map { it.first })
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L), attempts.map { it.second })
        assertEquals(11_000L, testScheduler.currentTime - start)
    }

    @Test
    fun `a fetch error that retrying cannot help ends the sync`() = runTest {
        val f = SyncFixture()
        f.client.control.failNext(ApiError.Unauthorized)
        val run = backgroundScope.async { assertFailsWith<ApiException> { f.sync.run() } }
        runCurrent()

        assertEquals(ApiError.Unauthorized, run.await().error)
        assertEquals(SyncPhase.Failed(ApiError.Unauthorized), f.phase)
        assertEquals(0, f.client.events.activeConnections.value)
    }

    @Test
    fun `a stream that fails ends the sync with its error`() = runTest {
        val f = SyncFixture()
        val run = backgroundScope.async { assertFailsWith<ApiException> { f.sync.run() } }
        runCurrent()
        f.client.events.fail(ApiError.Unauthorized)
        runCurrent()

        assertEquals(ApiError.Unauthorized, run.await().error)
        assertEquals(SyncPhase.Failed(ApiError.Unauthorized), f.phase)
    }

    // Repeated reconnects

    @Test
    fun `repeated reconnects each fetch the newest truth`() = runTest {
        val f = SyncFixture()
        f.start(backgroundScope)
        runCurrent()

        for (n in 1..3) {
            f.client.events.drop()
            runCurrent()
            f.seedMessages(user(n))
            f.client.events.reconnect()
            runCurrent()
            assertEquals(SyncPhase.Live, f.phase)
            assertEquals((1..n).map { user(it) }, f.session.messages)
        }
        assertEquals(4, f.client.control.calls.count { it == "sessions.get" })
        assertEquals(1, f.client.events.activeConnections.value)
    }

    @Test
    fun `a reconnect during a fetch abandons it for a new one`() = runTest {
        val f = SyncFixture()
        f.seedMessages(user(1))
        f.client.control.stall()
        f.start(backgroundScope)
        runCurrent()
        f.emit(ServerEvent.FormCreated(form(7), meta("evt_old", 1)))
        runCurrent()

        f.client.events.drop()
        runCurrent()
        assertEquals(SyncPhase.Offline(ApiError.Network), f.phase)
        assertNull(f.sync.state.value.session)
        f.seedMessages(user(2))
        f.client.events.reconnect()
        runCurrent()
        f.client.control.resume()
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(listOf(user(1), user(2)), f.session.messages)
        assertEquals(emptyList(), f.session.forms, "an event of the abandoned attempt is not applied")
        assertEquals(2, f.client.control.calls.count { it == "sessions.get" })
    }

    // Cancellation

    @Test
    fun `cancelling during a fetch leaves nothing running`() = runTest {
        val f = SyncFixture()
        f.client.control.stall()
        val job = f.start(backgroundScope)
        runCurrent()
        f.client.control.awaitRunningCalls(1)

        job.cancel()
        runCurrent()
        val calls = f.client.control.calls.size
        f.client.control.resume()
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        assertEquals(0, f.client.events.activeConnections.value)
        assertEquals(calls, f.client.control.calls.size, "no call is made after cancelling")
    }

    @Test
    fun `cancelling while waiting to retry leaves nothing running`() = runTest {
        val f = SyncFixture()
        f.client.control.failNext(ApiError.Timeout)
        val job = f.start(backgroundScope)
        runCurrent()
        assertIs<SyncPhase.Retrying>(f.phase)

        job.cancel()
        runCurrent()
        val calls = f.client.control.calls.size
        advanceTimeBy(60.seconds)
        runCurrent()

        assertTrue(job.isCompleted)
        assertEquals(0, f.client.events.activeConnections.value)
        assertEquals(calls, f.client.control.calls.size)
    }

    @Test
    fun `the state prints no message content`() = runTest {
        val f = SyncFixture()
        f.seedMessages(user(1, "secret prompt text"))
        f.start(backgroundScope)
        runCurrent()

        val printed = f.sync.state.value.toString()
        assertTrue("secret" !in printed, printed)
        assertTrue("first title" !in printed, printed)
    }

    // Pagination caps

    @Test
    fun `history at the page and message caps succeeds`() = runTest {
        // FakeMessageApi mirrors opencode: the last non-empty page still carries a cursor, so 5
        // messages at pageSize 2 take 4 pages (2 + 2 + 1 + empty end page).
        val f = SyncFixture(pageSize = 2, maxPages = 4, maxMessages = 5)
        f.seedMessages(user(1), assistant(2, "two"), user(3), assistant(4, "four"), user(5))

        f.start(backgroundScope)
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(5, f.session.messages.size)
        assertEquals(4, f.client.control.calls.count { it == "messages.list" })
    }

    private suspend fun TestScope.assertLimitFailure(f: SyncFixture): ApiException {
        val run = backgroundScope.async { assertFailsWith<ApiException> { f.sync.run() } }
        runCurrent()
        assertEquals(SyncPhase.Failed(ApiError.MalformedResponse), f.phase)
        assertNull(f.sync.state.value.session)
        assertEquals(0, f.client.events.activeConnections.value)
        assertEquals(1, f.client.control.calls.count { it == "sessions.get" })
        return run.await().also { assertEquals(ApiError.MalformedResponse, it.error) }
    }

    @Test
    fun `infinite distinct cursors stop at maxPages without retrying`() = runTest {
        val f = SyncFixture(pageSize = 2, maxPages = 3, maxMessages = 100)
        var calls = 0
        f.messages.listOverride = {
            calls++
            Page(items = listOf(user(calls)), nextCursor = PageCursor("cursor_$calls"))
        }

        assertLimitFailure(f)
        assertEquals(3, calls, "stopped at maxPages without looping")
    }

    @Test
    fun `too many messages across pages fail with MalformedResponse`() = runTest {
        val f = SyncFixture(pageSize = 2, maxPages = 10, maxMessages = 4)
        f.seedMessages(user(1), user(2), user(3), user(4), user(5))

        assertLimitFailure(f)
    }

    @Test
    fun `a single oversized page ignoring limit fails with MalformedResponse`() = runTest {
        val f = SyncFixture(pageSize = 2, maxPages = 10, maxMessages = 3)
        f.messages.listOverride = {
            Page(items = listOf(user(1), user(2), user(3), user(4)), nextCursor = null)
        }

        assertLimitFailure(f)
    }

    @Test
    fun `oversized responses shrink the page at the current cursor without consuming the page budget`() = runTest {
        val f = SyncFixture(pageSize = 4, maxPages = 3)
        val queries = mutableListOf<MessageQuery>()
        val second = PageCursor("second")
        val third = PageCursor("third")
        f.messages.listOverride = { query ->
            queries += query
            when (query.cursor) {
                null -> Page(items = listOf(user(1), user(2)), nextCursor = second)
                second -> {
                    if (query.limit == 4) throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
                    Page(items = listOf(user(3), user(4)), nextCursor = third)
                }
                third -> Page(items = listOf(user(5)))
                else -> error("unexpected cursor")
            }
        }

        f.start(backgroundScope)
        runCurrent()
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals((1..5).map { user(it) }, f.session.messages)
        assertEquals(listOf(null, second, second, third), queries.map { it.cursor })
        assertEquals(listOf(4, 4, 2, 2), queries.map { it.limit })
        assertEquals(1, f.client.control.calls.count { it == "sessions.get" })
    }

    @Test
    fun `two large messages do not force the rest of the history into single-message pages`() = runTest {
        val size = SessionSync.DEFAULT_PAGE_SIZE
        val f = SyncFixture(pageSize = size)
        val history = (1..302).map { user(it) }
        val limits = mutableListOf<Int>()
        f.messages.listOverride = { query ->
            val offset = query.cursor?.value?.toInt() ?: 0
            val limit = checkNotNull(query.limit)
            limits += limit
            // Only the first two messages together exceed the byte limit.
            if (offset == 0 && limit > 1) throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
            val end = minOf(offset + limit, history.size)
            Page(items = history.subList(offset, end), nextCursor = PageCursor(end.toString()))
        }

        f.start(backgroundScope)
        runCurrent()

        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(history, f.session.messages)
        assertTrue(limits.all { it in 1..size })
        assertEquals(size, limits.last(), "recovered the configured limit")
        assertTrue(limits.size < 30, "requests including retries: $limits")
    }

    @Test
    fun `a failed probe capped at five retries the same cursor at the working limit of four`() = runTest {
        val f = SyncFixture(pageSize = 5, maxPages = 5)
        val history = (1..16).map { user(it) }
        val requests = mutableListOf<Pair<Int, Int>>()
        f.messages.listOverride = { query ->
            val offset = query.cursor?.value?.toInt() ?: 0
            val limit = checkNotNull(query.limit)
            requests += offset to limit
            if (limit > 4) throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
            val end = minOf(offset + limit, history.size)
            val next = if (end == history.size) null else PageCursor(end.toString())
            Page(items = history.subList(offset, end), nextCursor = next)
        }

        f.start(backgroundScope)
        runCurrent()

        assertTrue(listOf(4 to 4, 8 to 5, 8 to 4) in requests.windowed(3), "requests: $requests")
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(history, f.session.messages)
    }

    @Test
    fun `persistently oversized pages back off growth probes and still stop at the page cap`() = runTest {
        val f = SyncFixture(pageSize = 8, maxPages = 64)
        var pages = 0
        val oversizedAt = mutableListOf<Int>()
        f.messages.listOverride = { query ->
            assertEquals(pages, query.cursor?.value?.toInt() ?: 0)
            if (query.limit != 1) {
                oversizedAt += pages
                throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
            }
            pages++
            Page(items = listOf(user(pages)), nextCursor = PageCursor(pages.toString()))
        }

        assertTrue(assertLimitFailure(f).responseTooLarge)
        assertEquals(64, pages)
        assertTrue(oversizedAt.size <= 12, "too many oversized requests: $oversizedAt")
        val probes = oversizedAt.filter { it > 0 }
        assertTrue(probes.size >= 2, "growth must resume after a failed probe: $probes")
        assertTrue(probes[1] - probes[0] > probes[0], "the second probe should wait longer: $probes")
    }

    @Test
    fun `page growth recovers within the page budget after two failed probes`() = runTest {
        val f = SyncFixture(pageSize = 8, maxPages = 32)
        val history = (1..96).map { user(it) }
        val failedProbes = mutableSetOf<Int>()
        f.messages.listOverride = { query ->
            val offset = query.cursor?.value?.toInt() ?: 0
            val limit = checkNotNull(query.limit)
            if (limit > 1 && (offset == 0 || failedProbes.size < 2 || offset in failedProbes)) {
                if (offset > 0) failedProbes += offset
                throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
            }
            val end = minOf(offset + limit, history.size)
            val next = if (end == history.size) null else PageCursor(end.toString())
            Page(items = history.subList(offset, end), nextCursor = next)
        }

        f.start(backgroundScope)
        runCurrent()

        assertEquals(2, failedProbes.size)
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(history, f.session.messages)
    }

    @Test
    fun `a single message over the byte limit ends the sync without restarting`() = runTest {
        val f = SyncFixture(pageSize = 5)
        val limits = mutableListOf<Int>()
        f.messages.listOverride = { query ->
            limits += checkNotNull(query.limit)
            throw ApiException(ApiError.MalformedResponse, responseTooLarge = true)
        }

        assertTrue(assertLimitFailure(f).responseTooLarge)
        assertEquals(listOf(5, 2, 1), limits)
    }

    @Test
    fun `an ordinary malformed page still retries the fetch after backoff`() = runTest {
        val f = SyncFixture()
        f.messages.arm(failOn = 1, error = ApiError.MalformedResponse)
        f.start(backgroundScope)
        runCurrent()
        assertEquals(ApiError.MalformedResponse, assertIs<SyncPhase.Retrying>(f.phase).error)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(SyncPhase.Live, f.phase)
        assertEquals(2, f.client.control.calls.count { it == "sessions.get" })
    }
}
