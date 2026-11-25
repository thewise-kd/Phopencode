package io.github.thewisekd.phopencode.core.remote.connection

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ServerEvent
import io.github.thewisekd.phopencode.core.remote.detect.DetectFailure
import io.github.thewisekd.phopencode.core.remote.detect.ServerLookup
import io.github.thewisekd.phopencode.core.remote.detect.ServerSource
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshConnectOptions
import io.github.thewisekd.phopencode.core.ssh.api.SshConnector
import io.github.thewisekd.phopencode.core.ssh.api.SshCredential
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import io.github.thewisekd.phopencode.core.storage_api.HostEndpoint
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * P9.40: the signals the app gives [ConnectionManager] through [ConnectionSignals]: the default
 * network coming and going, and the app coming to the foreground.
 */
class ConnectionSignalsTest {
    /** Two networks, as the platform names them; only compared for equality. */
    private val wifi = Any()
    private val mobile = Any()

    /** Holds every SSH connect after [hold] until [release]. */
    private class GatedConnector(private val real: SshConnector) : SshConnector {
        @Volatile
        private var gate: CompletableDeferred<Unit>? = null

        fun hold() {
            gate = CompletableDeferred()
        }

        fun release() {
            gate?.complete(Unit)
            gate = null
        }

        override suspend fun connect(
            target: SshTarget,
            credential: SshCredential,
            hostKeyVerifier: HostKeyVerifier,
            options: SshConnectOptions,
        ): SshSession {
            gate?.await()
            return real.connect(target, credential, hostKeyVerifier, options)
        }
    }

    private suspend fun TestScope.connected(fx: Fixture): ConnectionState.Connected {
        fx.seedSecrets()
        fx.trustServerKey()
        fx.manager.connect(profile())
        runCurrent()
        return assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    /** Connected, then dropped with every retry failing until the attempts run out. */
    private suspend fun TestScope.exhausted(fx: Fixture) {
        connected(fx)
        repeat(3) { fx.connector.failNext(SshException.ConnectionFailed()) }
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
    }

    private fun waitingForNetwork(attempt: Int, cause: ConnectionError) = ConnectionState.Reconnecting(
        attempt,
        options.reconnect.delayBefore(attempt),
        cause,
        waitingForNetwork = true,
    )

    private companion object {
        const val MAIN_THREAD = "test-main"
        val UNFIXABLE = ConnectionError.ServerDetectionFailed(DetectFailure.ToolsUnavailable)
        val RUNNING = ServerLookup.Running("127.0.0.1", 4096, 100, ServerSource.ProcessScan)
    }

    private val options = ConnectionOptions(
        reconnect = ReconnectPolicy(delays = listOf(1.seconds, 2.seconds, 4.seconds), maxAttempts = 3),
    )

    @Test
    fun `until told otherwise the network counts as available`() = runTest {
        val fx = Fixture(this)
        connected(fx)

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
        assertFalse(assertIs<ConnectionState.Reconnecting>(fx.manager.state.value).waitingForNetwork)

        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `while the network is gone no attempt is made, and the wait counts no attempt`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)

        advanceTimeBy(30.minutes)
        runCurrent()
        assertEquals(1, fx.connector.attempts.size, "no attempt while offline")
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.states.takeLast(4).first())
    }

    @Test
    fun `the network going away during the timer turns the wait into a wait for the network`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)

        fx.manager.networkLost(wifi)
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(1, fx.connector.attempts.size)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `offline stretches between failed attempts never use attempts up`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        repeat(3) { fx.connector.failNext(SshException.ConnectionFailed()) }
        fx.connector.sessions.single().loseConnection()
        runCurrent()

        repeat(5) {
            fx.manager.networkLost(wifi)
            advanceTimeBy(10.minutes)
            runCurrent()
            fx.manager.networkAvailable(wifi)
            runCurrent()
        }

        // Each return of the network made one attempt at once; three failed, the attempts ran out.
        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
    }

    @Test
    fun `an attempt that fails after the network went away is made again, uncounted, once it is back`() = runTest {
        lateinit var gated: GatedConnector
        val fx = Fixture(this, options = options, wrapConnector = { GatedConnector(it).also { gated = it } })
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()

        gated.hold()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.manager.state.value)

        fx.manager.networkLost(wifi)
        fx.connector.failNext(SshException.ConnectionFailed())
        gated.release()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Unreachable), fx.manager.state.value)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertTrue(ConnectionState.Ssh(reconnectAttempt = 2) !in fx.states, "states: ${fx.states}")
    }

    @Test
    fun `a reconnect asked for right after the network went away makes no attempt`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)

        // Back to back: the request and the loss reach the waiting run together.
        fx.manager.networkLost(wifi)
        fx.manager.reconnect()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(1, fx.connector.attempts.size, "no attempt while offline")

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.states.takeLast(4).first())
    }

    @Test
    fun `a timer that runs out right after the network went away makes no attempt`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()

        advanceTimeBy(1.seconds - 1.milliseconds)
        fx.manager.networkLost(wifi)
        advanceTimeBy(2.milliseconds)
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `a quick loss and return of the network during the timer starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)

        // Back to back, with no yield: the waiting run never sees the network gone.
        fx.manager.networkLost(wifi)
        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
    }

    /**
     * Runs [signal] once, inline, the moment the manager publishes the first [ConnectionState.Reconnecting]:
     * after the publish and before the run has started its wait.
     */
    private fun TestScope.onFirstReconnecting(fx: Fixture, signal: () -> Unit) {
        var done = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fx.manager.state.collect {
                if (it is ConnectionState.Reconnecting && !done) {
                    done = true
                    signal()
                }
            }
        }
    }

    @Test
    fun `a quick loss and return right after the wait is published starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        onFirstReconnecting(fx) {
            fx.manager.networkLost(wifi)
            fx.manager.networkAvailable(wifi)
        }

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `a switch right after the wait is published starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        onFirstReconnecting(fx) { fx.manager.networkAvailable(mobile) }

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `the foreground right after the wait is published starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        onFirstReconnecting(fx) { fx.manager.appForegrounded() }

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `a loss right after the wait is published makes no attempt`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        onFirstReconnecting(fx) { fx.manager.networkLost(wifi) }

        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `a foreground while the attempts ran out and the network is gone makes no attempt until it is back`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        fx.manager.networkAvailable(wifi)

        // Back to back: lost, foreground, and a quick visit of the network that ends offline.
        fx.manager.networkLost(wifi)
        fx.manager.appForegrounded()
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `the wait for the network never misses a quick return`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)

        // Back to back: a short visit ends offline again, so still no attempt.
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)

        // Back to back: lost again, then back for good.
        fx.manager.networkAvailable(mobile)
        fx.manager.networkLost(mobile)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `a new network while waiting on the timer starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertIs<ConnectionState.Reconnecting>(fx.manager.state.value)

        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `the same network again while waiting on the timer changes nothing`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `coming to the foreground while reconnecting starts the next attempt at once`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.connector.failNext(SshException.ConnectionFailed())
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(2, 2.seconds, ConnectionError.Unreachable), fx.manager.state.value)

        fx.manager.appForegrounded()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(3, fx.connector.attempts.size)
    }

    @Test
    fun `coming to the foreground while the network is gone makes no attempt`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Disconnected), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)

        // Nor does the foreground signal linger: the network's return makes one attempt, which stands.
        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `coming to the foreground after the retries ran out reconnects with a fresh attempt count`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)

        fx.manager.appForegrounded()
        runCurrent()

        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.states.takeLast(4).first())
    }

    @Test
    fun `the reconnect from the foreground has its own full set of attempts`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        repeat(3) { fx.connector.failNext(SshException.ConnectionFailed()) }

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(2, 2.seconds, ConnectionError.Unreachable), fx.manager.state.value)
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(7, fx.connector.attempts.size)
        fx.assertNothingOpen()
    }

    @Test
    fun `repeated foreground signals start one reconnect`() = runTest {
        lateinit var gated: GatedConnector
        val fx = Fixture(this, options = options, wrapConnector = { GatedConnector(it).also { gated = it } })
        exhausted(fx)
        gated.hold()

        repeat(3) {
            fx.manager.appForegrounded()
            runCurrent()
        }
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.manager.state.value)

        gated.release()
        runCurrent()
        fx.manager.appForegrounded()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertEquals(2, fx.connector.sessions.size, "one session from the foreground")
    }

    @Test
    fun `retries that ran out while the network is gone resume as a wait for the network`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never reconnects after a disconnect`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.disconnect()

        fx.manager.appForegrounded()
        fx.manager.networkAvailable(wifi)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never reconnects after a disconnect while waiting for the network`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        fx.manager.disconnect()

        fx.manager.networkAvailable(wifi)
        fx.manager.appForegrounded()
        runCurrent()
        advanceTimeBy(1.minutes)
        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never retries an error retrying cannot help`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.clients.failures += ApiError.Unauthorized
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Api(ApiError.Unauthorized)), fx.manager.state.value)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Api(ApiError.Unauthorized)), fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never retries a first connect that never stood`() = runTest {
        val fx = Fixture(this)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.connector.failNext(SshException.ConnectionFailed())
        fx.manager.connect(profile())
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never retries a host key decision`() = runTest {
        val fx = Fixture(this)
        fx.seedSecrets()
        fx.manager.connect(profile())
        runCurrent()
        assertTrue(fx.manager.rejectHostKey(SERVER_KEY))
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.HostKeyRejected(SERVER_KEY)), fx.manager.state.value)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.HostKeyRejected(SERVER_KEY)), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never reconnects after a close`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        fx.manager.close()

        fx.manager.appForegrounded()
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertEquals(ConnectionState.Closed, fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
    }

    /** Connected, then dropped with every retry failing on a server step the user cannot fix. */
    private suspend fun TestScope.exhaustedUnfixable(fx: Fixture) {
        connected(fx)
        fx.tools.server = ServerLookup.Failed(DetectFailure.ToolsUnavailable)
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(ConnectionState.Error(UNFIXABLE), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
        fx.tools.server = RUNNING
    }

    @Test
    fun `the foreground reconnects after the attempts ran out on a failure the user cannot fix`() = runTest {
        val fx = Fixture(this)
        exhaustedUnfixable(fx)

        fx.manager.appForegrounded()
        runCurrent()

        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.states.takeLast(4).first())
    }

    @Test
    fun `repeated foreground signals after a failure the user cannot fix start one reconnect`() = runTest {
        lateinit var gated: GatedConnector
        val fx = Fixture(this, options = options, wrapConnector = { GatedConnector(it).also { gated = it } })
        exhaustedUnfixable(fx)
        // Each failed attempt reached the server step, so each made a session.
        val sessions = fx.connector.sessions.size
        gated.hold()

        repeat(3) {
            fx.manager.appForegrounded()
            runCurrent()
        }
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.manager.state.value)

        gated.release()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertEquals(sessions + 1, fx.connector.sessions.size, "one session from the foreground")
    }

    @Test
    fun `the foreground after a failure the user cannot fix waits for a network that is gone`() = runTest {
        val fx = Fixture(this)
        exhaustedUnfixable(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(waitingForNetwork(1, UNFIXABLE), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
    }

    @Test
    fun `the foreground never retries a login refused during a reconnect`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.connector.failNext(SshException.AuthenticationFailed())
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.AuthenticationFailed), fx.manager.state.value)

        fx.manager.appForegrounded()
        fx.manager.networkAvailable(wifi)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.AuthenticationFailed), fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
        assertFalse(fx.manager.resume())
    }

    @Test
    fun `the foreground never retries a stray cancellation`() = runTest {
        var stray = false
        val fx = Fixture(this, wrapConnector = { real -> StrayConnector(real) { stray } })
        connected(fx)
        stray = true
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unexpected()), fx.manager.state.value)
        stray = false

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unexpected()), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
        assertFalse(fx.manager.resume())
    }

    @Test
    fun `the foreground never retries a host key approval made during a reconnect`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.knownHosts.delete(HostEndpoint(HOST, SSH_PORT))
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        val asking = assertIs<ConnectionState.HostApproval>(fx.manager.state.value)
        fx.knownHosts.unavailable = true
        assertFalse(fx.manager.approveHostKey(asking))
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.StorageUnavailable), fx.manager.state.value)
        fx.knownHosts.unavailable = false

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.StorageUnavailable), fx.manager.state.value)
        assertEquals(2, fx.connector.attempts.size)
        assertFalse(fx.manager.resume())
    }

    @Test
    fun `neither the foreground nor resume revives a run whose event stream never opened`() = runTest {
        val fx = Fixture(this)
        // The info call answers every time, so each attempt publishes Connected, but no stream opens.
        fx.clients.refuseEvents = ApiError.Network
        fx.seedSecrets()
        fx.trustServerKey()
        fx.manager.connect(profile())
        runCurrent()
        assertTrue(fx.states.any { it is ConnectionState.Connected }, "the info call answered")
        advanceTimeBy(1.minutes)
        runCurrent()
        val ended = ConnectionState.Error(ConnectionError.Api(ApiError.Network))
        assertEquals(ended, fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
        fx.clients.refuseEvents = null

        assertFalse(fx.manager.resume())
        fx.manager.appForegrounded()
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(ended, fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)
    }

    // resume()

    @Test
    fun `resume reconnects after the attempts ran out, and runs nothing before it returns`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        val sessionsClosed = fx.connector.sessions.count { !it.connected.value }

        assertTrue(fx.manager.resume())
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size, "no attempt on the caller's thread")
        assertEquals(sessionsClosed, fx.connector.sessions.count { !it.connected.value })

        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertFalse(fx.manager.resume(), "a standing connection is left alone")
        runCurrent()
        assertEquals(5, fx.connector.attempts.size)
    }

    @Test
    fun `resume reconnects after a failure the user cannot fix`() = runTest {
        val fx = Fixture(this)
        exhaustedUnfixable(fx)

        assertTrue(fx.manager.resume())
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
    }

    @Test
    fun `repeated resume calls start one reconnect`() = runTest {
        lateinit var gated: GatedConnector
        val fx = Fixture(this, options = options, wrapConnector = { GatedConnector(it).also { gated = it } })
        exhausted(fx)
        gated.hold()

        assertTrue(fx.manager.resume())
        runCurrent()
        assertFalse(fx.manager.resume())
        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Ssh(reconnectAttempt = 1), fx.manager.state.value)

        gated.release()
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(5, fx.connector.attempts.size)
        assertEquals(2, fx.connector.sessions.size)
    }

    @Test
    fun `resume without a network waits for it`() = runTest {
        val fx = Fixture(this)
        exhausted(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)

        assertTrue(fx.manager.resume())
        runCurrent()
        assertEquals(waitingForNetwork(1, ConnectionError.Unreachable), fx.manager.state.value)
        assertEquals(4, fx.connector.attempts.size)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `resume starts nothing while idle, connected, reconnecting or after a disconnect`() = runTest {
        val fx = Fixture(this)
        assertFalse(fx.manager.resume())
        assertEquals(ConnectionState.Idle, fx.manager.state.value)

        connected(fx)
        assertFalse(fx.manager.resume())

        fx.connector.failNext(SshException.ConnectionFailed())
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        val waiting = assertIs<ConnectionState.Reconnecting>(fx.manager.state.value)
        assertFalse(fx.manager.resume())
        assertEquals(waiting, fx.manager.state.value)

        fx.manager.disconnect()
        assertFalse(fx.manager.resume())
        runCurrent()
        advanceTimeBy(1.minutes)
        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `resume never retries a first connect, an error that needs the user, a host key decision or a close`() = runTest {
        val first = Fixture(this)
        first.seedSecrets()
        first.trustServerKey()
        first.tools.server = ServerLookup.Failed(DetectFailure.ToolsUnavailable)
        first.manager.connect(profile())
        runCurrent()
        assertEquals(ConnectionState.Error(UNFIXABLE), first.manager.state.value)
        first.tools.server = RUNNING
        assertFalse(first.manager.resume())
        runCurrent()
        assertEquals(1, first.connector.attempts.size)

        val user = Fixture(this)
        connected(user)
        user.clients.failures += ApiError.Unauthorized
        user.connector.sessions.single().loseConnection()
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Api(ApiError.Unauthorized)), user.manager.state.value)
        assertFalse(user.manager.resume())
        runCurrent()
        assertEquals(2, user.connector.attempts.size)

        val decided = Fixture(this)
        decided.seedSecrets()
        decided.manager.connect(profile())
        runCurrent()
        assertTrue(decided.manager.rejectHostKey(SERVER_KEY))
        runCurrent()
        assertFalse(decided.manager.resume())
        runCurrent()
        assertEquals(1, decided.connector.attempts.size)

        val closed = Fixture(this)
        exhausted(closed)
        closed.manager.close()
        assertFalse(closed.manager.resume())
        runCurrent()
        assertEquals(ConnectionState.Closed, closed.manager.state.value)
        assertEquals(4, closed.connector.attempts.size)
    }

    @Test
    fun `resume on the main thread connects nothing on it`() = runTest(timeout = 10.seconds) {
        val threads = ConcurrentLinkedQueue<String>()
        val managerScope = CoroutineScope(Dispatchers.Default + Job())
        val fx = Fixture(
            this,
            options = ConnectionOptions(reconnect = ReconnectPolicy(delays = listOf(1.milliseconds), maxAttempts = 1)),
            wrapConnector = { real -> ThreadRecordingConnector(real, threads) },
            managerScope = managerScope,
        )
        val mainThread = Executors.newSingleThreadExecutor { task -> Thread(task, MAIN_THREAD).apply { isDaemon = true } }
        val main = mainThread.asCoroutineDispatcher()
        val streamOpened = CompletableDeferred<Unit>()
        // The manager notes the stream open inside the emit, so once it returns the connection stood.
        fx.clients.events = flow {
            emit(ServerEvent.Connected())
            streamOpened.complete(Unit)
            awaitCancellation()
        }
        try {
            fx.seedSecrets()
            fx.trustServerKey()
            fx.manager.connect(profile())
            awaitState(fx) { it is ConnectionState.Connected }
            // The connection stands only once the manager has seen its event stream open.
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { streamOpened.await() } }
            fx.connector.failNext(SshException.ConnectionFailed())
            fx.connector.sessions.single().loseConnection()
            awaitState(fx) { it is ConnectionState.Error }

            assertTrue(withContext(main) { fx.manager.resume() })
            awaitState(fx) { it is ConnectionState.Connected }

            assertEquals(3, threads.size, "connects: $threads")
            assertTrue(MAIN_THREAD !in threads, "connected on the main thread: $threads")
        } finally {
            managerScope.cancel()
            main.close()
        }
    }

    private suspend fun awaitState(fx: Fixture, predicate: (ConnectionState) -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { fx.manager.state.first(predicate) }
        }
    }

    /** Records the thread of each connect. */
    private class ThreadRecordingConnector(
        private val real: SshConnector,
        private val threads: ConcurrentLinkedQueue<String>,
    ) : SshConnector {
        override suspend fun connect(
            target: SshTarget,
            credential: SshCredential,
            hostKeyVerifier: HostKeyVerifier,
            options: SshConnectOptions,
        ): SshSession {
            threads += Thread.currentThread().name
            return real.connect(target, credential, hostKeyVerifier, options)
        }
    }

    /** Throws a stray cancellation, one that no stop caused, from each connect while [stray] says so. */
    private class StrayConnector(private val real: SshConnector, private val stray: () -> Boolean) : SshConnector {
        override suspend fun connect(
            target: SshTarget,
            credential: SshCredential,
            hostKeyVerifier: HostKeyVerifier,
            options: SshConnectOptions,
        ): SshSession {
            if (stray()) throw CancellationException("stray")
            return real.connect(target, credential, hostKeyVerifier, options)
        }
    }

    @Test
    fun `the foreground leaves a standing connection alone`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(first, fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
        // P15.15: it was probed, and answered.
        assertEquals(listOf(FOREGROUND_PROBE_TIMEOUT), fx.connector.sessions.single().probes)
    }

    // P15.15: a connection that still shows as connected after a sleep is probed at once.

    @Test
    fun `the foreground probe waits 10 s, and runs nothing before the signal returns`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        val session = fx.connector.sessions.single()

        fx.manager.appForegrounded()
        assertEquals(emptyList(), session.probes, "probed on the signal's own call")
        runCurrent()
        assertEquals(listOf(10.seconds), session.probes)
        assertEquals(10.seconds, FOREGROUND_PROBE_TIMEOUT)
    }

    @Test
    fun `a failed foreground probe drops the connection as Disconnected and reconnects as reconnect does`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)
        val session = fx.connector.sessions.single()
        session.probeAnswer = { false }

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
        assertFalse(session.connected.value, "the dead session must be released")

        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        val second = assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(first.generation + 1, second.generation)
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `a probe that throws counts as failed`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.connector.sessions.single().probeAnswer = { throw java.io.IOException("probe failed") }

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
    }

    @Test
    fun `repeated foreground signals run one probe at a time`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)
        val session = fx.connector.sessions.single()
        val answer = CompletableDeferred<Boolean>()
        session.probeAnswer = { answer.await() }

        repeat(3) {
            fx.manager.appForegrounded()
            runCurrent()
        }
        assertEquals(1, session.probes.size, "a second probe started while one was under way")

        answer.complete(true)
        runCurrent()
        assertEquals(1, session.probes.size, "signals during a probe are answered by that probe")
        assertEquals(first, fx.manager.state.value)

        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(2, session.probes.size, "a signal after the probe probes again")
        assertEquals(first, fx.manager.state.value)
    }

    @Test
    fun `a probe never runs on the signal's thread`() = runTest(timeout = 10.seconds) {
        val threads = ConcurrentLinkedQueue<String>()
        val managerScope = CoroutineScope(Dispatchers.Default + Job())
        val fx = Fixture(this, managerScope = managerScope)
        val mainThread = Executors.newSingleThreadExecutor { task -> Thread(task, MAIN_THREAD).apply { isDaemon = true } }
        val main = mainThread.asCoroutineDispatcher()
        val probed = CompletableDeferred<Unit>()
        try {
            fx.seedSecrets()
            fx.trustServerKey()
            fx.manager.connect(profile())
            awaitState(fx) { it is ConnectionState.Connected }
            fx.connector.sessions.single().probeAnswer = {
                threads += Thread.currentThread().name
                probed.complete(Unit)
                true
            }

            withContext(main) { fx.manager.appForegrounded() }
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { probed.await() } }

            assertEquals(1, threads.size, "probes: $threads")
            assertTrue(MAIN_THREAD !in threads, "probed on the main thread: $threads")
        } finally {
            managerScope.cancel()
            main.close()
        }
    }

    @Test
    fun `a disconnect during the probe wins and no drop follows`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        val answer = CompletableDeferred<Boolean>()
        fx.connector.sessions.single().probeAnswer = { answer.await() }
        fx.manager.appForegrounded()
        runCurrent()

        fx.manager.disconnect()
        answer.complete(false)
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(0, fx.states.count { it is ConnectionState.Reconnecting })
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `a connect during the probe wins and no drop follows`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)
        val answer = CompletableDeferred<Boolean>()
        fx.connector.sessions.single().probeAnswer = { answer.await() }
        fx.manager.appForegrounded()
        runCurrent()

        fx.manager.connect(profile())
        runCurrent()
        val second = assertIs<ConnectionState.Connected>(fx.manager.state.value)
        answer.complete(false)
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(second, fx.manager.state.value)
        assertTrue(second.generation > first.generation)
        assertEquals(0, fx.states.count { it is ConnectionState.Reconnecting })
        assertEquals(2, fx.connector.attempts.size)
    }

    @Test
    fun `a close during the probe wins and no drop follows`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        val answer = CompletableDeferred<Boolean>()
        fx.connector.sessions.single().probeAnswer = { answer.await() }
        fx.manager.appForegrounded()
        runCurrent()

        fx.manager.close()
        answer.complete(false)
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(ConnectionState.Closed, fx.manager.state.value)
        assertEquals(0, fx.states.count { it is ConnectionState.Reconnecting })
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `the same network back after a loss while connected probes, and a failed probe reconnects`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        val session = fx.connector.sessions.single()
        fx.manager.networkAvailable(wifi)
        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertEquals(emptyList(), session.probes, "a network that never went away is no reason to probe")
        session.probeAnswer = { false }

        fx.manager.networkLost(wifi)
        runCurrent()
        assertEquals(emptyList(), session.probes, "the loss alone probes nothing")
        fx.manager.networkAvailable(wifi)
        runCurrent()

        assertEquals(listOf(FOREGROUND_PROBE_TIMEOUT), session.probes)
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
        assertFalse(session.connected.value)
    }

    @Test
    fun `the first network callback after registering never reconnects`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)

        fx.manager.networkAvailable(wifi)
        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertEquals(first, fx.manager.state.value)
        assertTrue(fx.connector.sessions.single().connected.value)
    }

    @Test
    fun `a change to another network while connected reconnects once`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)
        fx.manager.networkAvailable(wifi)

        fx.manager.networkAvailable(mobile)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
        assertFalse(fx.connector.sessions.single().connected.value)

        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        val second = assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(first.generation + 1, second.generation)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertEquals(second, fx.manager.state.value)
        assertEquals(1, fx.states.count { it is ConnectionState.Reconnecting })
    }

    @Test
    fun `losing the network while connected disconnects nothing, and its return on the same network neither`() = runTest {
        val fx = Fixture(this)
        val first = connected(fx)
        fx.manager.networkAvailable(wifi)

        fx.manager.networkLost(wifi)
        runCurrent()
        advanceTimeBy(1.minutes)
        assertEquals(first, fx.manager.state.value)
        assertTrue(fx.connector.sessions.single().connected.value)

        fx.manager.networkAvailable(wifi)
        runCurrent()
        assertEquals(first, fx.manager.state.value)
        // P15.15: the return was probed, and the probe answered.
        assertEquals(listOf(FOREGROUND_PROBE_TIMEOUT), fx.connector.sessions.single().probes)
    }

    @Test
    fun `a switch through a lost network to another one while connected reconnects`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)

        fx.manager.networkLost(wifi)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
    }

    @Test
    fun `the late loss of a network that is no longer the default is ignored`() = runTest {
        val fx = Fixture(this)
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)

        fx.manager.networkLost(wifi)
        fx.connector.sessions.last().loseConnection()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1.seconds, ConnectionError.Disconnected), fx.manager.state.value)
    }

    @Test
    fun `network signals while idle start nothing`() = runTest {
        val fx = Fixture(this)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        fx.manager.networkAvailable(mobile)
        fx.manager.appForegrounded()
        runCurrent()
        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(0, fx.connector.attempts.size)
    }

    @Test
    fun `a first connect while the network is known gone still tries once and fails as before`() = runTest {
        val fx = Fixture(this)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.manager.networkAvailable(wifi)
        fx.manager.networkLost(wifi)
        fx.connector.failNext(SshException.ConnectionFailed())

        fx.manager.connect(profile())
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Unreachable), fx.manager.state.value)
    }

    @Test
    fun `signal-driven ends record and log no address or user`() = runTest {
        val logged = mutableListOf<Throwable>()
        val fx = Fixture(this, diagnostics = Diagnostics(enabled = true), endLog = { logged += it })
        connected(fx)
        fx.manager.networkAvailable(wifi)
        fx.manager.networkAvailable(mobile)
        runCurrent()
        fx.manager.networkLost(mobile)
        runCurrent()
        fx.manager.networkAvailable(mobile)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)

        assertTrue(logged.isNotEmpty())
        val text = (logged.map { it.toString() } + fx.states.map { it.toString() }).joinToString("\n")
        listOf(HOST, USER, SSH_PASSWORD, OPENCODE_PASSWORD).forEach { assertFalse(it in text, it) }
    }

    private fun Fixture.assertNothingOpen() {
        assertTrue(connector.sessions.all { !it.connected.value }, "a session is still open")
        assertTrue(clients.made.all { it.client.control.isClosed }, "a client is still open")
    }
}
