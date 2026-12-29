package io.github.thewisekd.phopencode.core.remote.connection

import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol
import io.github.thewisekd.phopencode.core.model.PortKnockStep
import io.github.thewisekd.phopencode.core.model.SecretRef
import io.github.thewisekd.phopencode.core.model.SshAuth
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshConnectOptions
import io.github.thewisekd.phopencode.core.ssh.api.SshConnector
import io.github.thewisekd.phopencode.core.ssh.api.SshCredential
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import io.github.thewisekd.phopencode.core.storage_api.PortKnockCodec
import io.github.thewisekd.phopencode.core.storage_api.SecretReadResult
import io.github.thewisekd.phopencode.core.storage_api.SecretStore
import io.github.thewisekd.phopencode.core.storage_api.SecretValue
import io.github.thewisekd.phopencode.core.testing.storage.FakeProfileRepository
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class ConnectionPortKnockTest {
    private val profiles = FakeProfileRepository()
    private val knockRef = SecretRef("knock")
    private val enabled = profile().copy(portKnock = knockRef)
    private val openOnly = PortKnockConfig(listOf(PortKnockStep(1234, PortKnockProtocol.UDP)))
    private val both = PortKnockConfig(
        listOf(PortKnockStep(4321, PortKnockProtocol.TCP)),
        listOf(PortKnockStep(2345, PortKnockProtocol.UDP)),
        stepDelayMillis = 77,
        postKnockDelayMillis = 88,
    )

    private suspend fun Fixture.save(config: PortKnockConfig) {
        PortKnockCodec.encode(config).use { secrets.put(knockRef, it) }
    }

    /** Like the form: write a fresh secret, save its reference, then remove the superseded one. */
    private suspend fun Fixture.editKnock(config: PortKnockConfig?) {
        val old = profiles.list().single()
        val next = config?.let {
            val ref = SecretRef("knock-${connector.attempts.size}")
            PortKnockCodec.encode(it).use { value -> secrets.put(ref, value) }
            ref
        }
        profiles.save(old.copy(portKnock = next))
        old.portKnock?.let { secrets.delete(it) }
    }

    private suspend fun TestScope.editDuringReconnect(edit: suspend Fixture.() -> Unit): Fixture {
        val resume = CompletableDeferred<Unit>()
        var reads = 0
        val fx = Fixture(this, profiles = profiles, wrapSecrets = { store ->
            object : SecretStore by store {
                override suspend fun read(ref: SecretRef): SecretReadResult {
                    if (ref == knockRef && ++reads == 2) resume.await()
                    return store.read(ref)
                }
            }
        })
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(openOnly)
        profiles.save(enabled)
        fx.manager.connect(enabled)
        runCurrent()
        fx.connector.sessions.single().loseConnection()
        advanceTimeBy(2.seconds)
        assertEquals(2, reads)
        fx.edit()
        resume.complete(Unit)
        runCurrent()
        assertEquals(2, reads, "Never retry the missing reference itself")
        return fx
    }

    /** Record even calls a real session would silently ignore when there are no close steps. */
    private val closed = mutableListOf<SshSession>()
    private var onClose: suspend () -> Unit = {}

    private fun recording(real: SshConnector) = object : SshConnector {
        override suspend fun connect(
            target: SshTarget,
            credential: SshCredential,
            hostKeyVerifier: HostKeyVerifier,
            options: SshConnectOptions,
        ): SshSession {
            val session = real.connect(target, credential, hostKeyVerifier, options)
            return object : SshSession by session {
                override suspend fun knockClose() {
                    closed += session
                    onClose()
                }
            }
        }
    }

    @Test
    fun `the profile alone enables knocks and open-only needs no close`() = runTest {
        val ssh = SshConnectOptions(connectTimeout = 27.seconds, keepAliveInterval = null, portKnock = both)
        val fx = Fixture(this, options = ConnectionOptions(ssh), wrapConnector = ::recording)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.manager.connect(profile())
        runCurrent()
        assertNull(fx.connector.attempts.single().options.portKnock)
        fx.manager.disconnect()

        fx.save(openOnly)
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ssh.copy(portKnock = openOnly), fx.connector.attempts.last().options)
        fx.manager.disconnect()
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `missing unreadable and malformed secrets stop before SSH and every returned value is wiped`() = runTest {
        val read = mutableListOf<SecretValue>()
        val fx = Fixture(this, wrapSecrets = { store ->
            object : SecretStore by store {
                override suspend fun read(ref: SecretRef): SecretReadResult {
                    val result = store.read(ref)
                    if (ref == knockRef && result is SecretReadResult.Found) read += result.value
                    return result
                }
            }
        })
        fx.seedSecrets()
        fx.trustServerKey()
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.SecretMissing), fx.manager.state.value)
        fx.secrets.seedUnreadable(knockRef)
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.SecretUnreadable), fx.manager.state.value)
        SecretValue.ofText("bad").use { fx.secrets.put(knockRef, it) }
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.SecretUnreadable), fx.manager.state.value)
        assertTrue(fx.connector.attempts.isEmpty())
        assertFailsWith<IllegalStateException> { read.single().revealBytes() }

        fx.save(both)
        fx.manager.connect(enabled)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertFailsWith<IllegalStateException> { read.last().revealBytes() }
        fx.secrets.delete(knockRef)
        fx.connector.sessions.single().loseConnection()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.SecretMissing), fx.manager.state.value)
        assertEquals(1, fx.connector.attempts.size)
    }

    @Test
    fun `reconnect picks up rotation or disabling while the old knock read is in flight`() = runTest {
        for (next in listOf(both, null)) {
            val fx = editDuringReconnect { editKnock(next) }
            assertIs<ConnectionState.Connected>(fx.manager.state.value)
            assertEquals(listOf(openOnly, next), fx.connector.attempts.map { it.options.portKnock })
            fx.manager.disconnect()
        }
    }

    @Test
    fun `refresh after a missing knock rejects an unchanged ref a deleted profile or a different target`() = runTest {
        for (saved in listOf(enabled, null, profile().copy(host = OTHER_HOST))) {
            val fx = editDuringReconnect {
                if (saved == null) profiles.delete(enabled.id) else profiles.save(saved)
                secrets.delete(knockRef)
            }
            val error = if (saved == enabled) ConnectionError.SecretMissing else ConnectionError.InvalidProfile
            assertEquals(ConnectionState.Error(error), fx.manager.state.value)
            assertEquals(1, fx.connector.attempts.size)
        }
    }

    @Test
    fun `a second missing knock in one attempt stops instead of chasing further edits`() = runTest {
        val replacement = SecretRef("replacement")
        val reads = mutableListOf<SecretRef>()
        val fx = Fixture(this, profiles = profiles, wrapSecrets = { store ->
            object : SecretStore by store {
                override suspend fun read(ref: SecretRef): SecretReadResult {
                    reads += ref
                    profiles.save(enabled.copy(portKnock = if (ref == knockRef) replacement else null))
                    return store.read(ref)
                }
            }
        })
        profiles.save(enabled)
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(listOf(knockRef, replacement), reads)
        assertEquals(ConnectionState.Error(ConnectionError.SecretMissing), fx.manager.state.value)
        assertTrue(fx.connector.attempts.isEmpty())
    }

    @Test
    fun `the immediate retry after approving a dropped handshake uses the rotated reference`() = runTest {
        val fx = Fixture(this, profiles = profiles, wrapConnector = { real ->
            object : SshConnector {
                var first = true
                override suspend fun connect(
                    target: SshTarget,
                    credential: SshCredential,
                    hostKeyVerifier: HostKeyVerifier,
                    options: SshConnectOptions,
                ): SshSession {
                    val session = real.connect(target, credential, hostKeyVerifier, options)
                    if (!first) return session
                    first = false
                    session.close()
                    throw SshException.Disconnected()
                }
            }
        })
        fx.seedSecrets()
        fx.save(openOnly)
        profiles.save(enabled)
        fx.manager.connect(enabled)
        runCurrent()
        fx.editKnock(both)
        assertTrue(fx.manager.approveHostKey(SERVER_KEY))
        runCurrent()
        assertEquals(listOf(openOnly, both), fx.connector.attempts.map { it.options.portKnock })
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
    }

    @Test
    fun `drops automatic retries network return and foreground resume read fresh options without closing`() = runTest {
        val options = ConnectionOptions(reconnect = ReconnectPolicy(maxAttempts = 1))
        val fx = Fixture(this, options = options, wrapConnector = ::recording, profiles = profiles)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(both)
        profiles.save(enabled)
        fx.manager.connect(enabled)
        runCurrent()
        fx.connector.failNext(SshException.Timeout())
        fx.editKnock(openOnly)
        fx.connector.sessions.single().loseConnection()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.Timeout), fx.manager.state.value)
        fx.editKnock(both)
        fx.manager.appForegrounded()
        runCurrent()
        val network = Any()
        fx.manager.networkLost(network)
        fx.manager.reconnect()
        runCurrent()
        fx.editKnock(null)
        fx.manager.networkAvailable(network)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(listOf(both, openOnly, both, null), fx.connector.attempts.map { it.options.portKnock })
        fx.manager.disconnect()
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `a run started without knocks picks up enabling without switching credentials`() = runTest {
        val fx = Fixture(this, profiles = profiles)
        fx.seedSecrets()
        fx.trustServerKey()
        profiles.save(profile())
        fx.manager.connect(profile())
        runCurrent()
        profiles.save(profile(auth = SshAuth.Password(SecretRef("other-login")), opencodeCredential = SecretRef("other-api")))
        fx.editKnock(both)
        fx.connector.sessions.single().loseConnection()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        assertEquals(listOf(null, both), fx.connector.attempts.map { it.options.portKnock })
    }

    @Test
    fun `reconnect stops if the saved SSH target changed or the profile was deleted even with the old secret intact`() = runTest {
        val fx = Fixture(this, profiles = profiles)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(openOnly)
        val otherRef = SecretRef("other-knock")
        val edited = enabled.copy(portKnock = otherRef)
        PortKnockCodec.encode(both).use { fx.secrets.put(otherRef, it) }
        val edits = listOf(
            edited.copy(host = OTHER_HOST),
            edited.copy(port = OTHER_PORT),
            edited.copy(username = "another"),
            edited.copy(id = otherProfile().id),
        )
        for (changed in edits) {
            profiles.save(enabled)
            fx.manager.connect(enabled)
            runCurrent()
            val attempts = fx.connector.attempts.size
            profiles.delete(enabled.id)
            profiles.save(changed)
            fx.connector.sessions.last().loseConnection()
            advanceTimeBy(2.seconds)
            runCurrent()
            assertEquals(ConnectionState.Error(ConnectionError.InvalidProfile), fx.manager.state.value)
            assertEquals(attempts, fx.connector.attempts.size)
        }
    }

    @Test
    fun `the initial attempt cannot fall back to a stale secret when the profile or new secret cannot be read`() = runTest {
        val fx = Fixture(this, profiles = profiles)
        fx.seedSecrets()
        fx.save(both)
        profiles.save(enabled.copy(portKnock = SecretRef("missing")))
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.SecretMissing), fx.manager.state.value)
        profiles.unavailable = true
        fx.manager.connect(enabled)
        runCurrent()
        assertEquals(ConnectionState.Error(ConnectionError.StorageUnavailable), fx.manager.state.value)
        assertTrue(fx.connector.attempts.isEmpty())
    }

    @Test
    fun `an old retry waking after replacement but before cancellation cannot send an open knock`() = runTest {
        val fx = Fixture(this, wrapConnector = ::recording)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(both)
        fx.manager.connect(enabled)
        runCurrent()
        fx.connector.sessions.single().loseConnection()
        runCurrent()
        assertIs<ConnectionState.Reconnecting>(fx.manager.state.value)
        fx.manager.afterConnectSwitched = {
            advanceTimeBy(2.seconds)
            runCurrent()
        }
        fx.manager.connect(profile())
        runCurrent()
        fx.manager.disconnect()
        assertEquals(listOf(both, null), fx.connector.attempts.map { it.options.portKnock })
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `disconnect only knocks the current session once even during discovery and ignores close failure`() = runTest {
        val fx = Fixture(this, wrapConnector = ::recording)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(both)
        fx.manager.connect(enabled)
        runCurrent()
        fx.tools.gate = CompletableDeferred()
        fx.manager.connect(enabled)
        runCurrent()
        assertIs<ConnectionState.Server>(fx.manager.state.value)
        fx.secrets.delete(knockRef)
        onClose = { throw IOException() }
        launch { fx.manager.disconnect() }
        fx.manager.disconnect()
        runCurrent()
        assertEquals(ConnectionState.Idle, fx.manager.state.value)
        assertEquals(listOf<SshSession>(fx.connector.sessions.last()), closed)
        assertTrue(fx.connector.sessions.none { it.connected.value })
    }

    @Test
    fun `a lost session before the drop watcher runs and a manager close never knock`() = runTest {
        val fx = Fixture(this, wrapConnector = ::recording)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(both)
        fx.manager.connect(enabled)
        runCurrent()
        fx.connector.sessions.single().loseConnection()
        fx.manager.disconnect()
        fx.manager.connect(enabled)
        runCurrent()
        fx.manager.close()
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `a connect answering Idle cannot overtake a close knock or be cancelled by that disconnect`() = runTest {
        val fx = Fixture(this, wrapConnector = ::recording)
        fx.seedSecrets()
        fx.trustServerKey()
        fx.save(both)
        fx.manager.connect(enabled)
        runCurrent()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        onClose = {
            entered.complete(Unit)
            finish.await()
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fx.manager.state.first { it is ConnectionState.Idle }
            fx.manager.connect(enabled)
        }
        val disconnect = launch { fx.manager.disconnect() }
        entered.await()
        runCurrent()
        try {
            assertFalse(disconnect.isCompleted)
            assertEquals(1, fx.connector.attempts.size)
        } finally {
            finish.complete(Unit)
        }
        disconnect.join()
        runCurrent()
        assertEquals(2, fx.connector.attempts.size)
        assertIs<ConnectionState.Connected>(fx.manager.state.value)
        fx.manager.close()
        assertEquals(listOf<SshSession>(fx.connector.sessions.first()), closed)
    }
}
