package io.github.thewisekd.phopencode.connection

import io.github.thewisekd.phopencode.connection.RestoreConnection.Phase
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionError
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.ssh.api.HostKey
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** When a recreated activity brings back the connection that stood before Android ended the process. */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoreConnectionTest {
    private class Env(
        test: TestScope,
        initial: ConnectionState = ConnectionState.Idle,
        val record: FakeDisconnectRecord = FakeDisconnectRecord(),
    ) {
        val manager = FakeRestoreManager(initial)
        val profiles = FakeProfiles(RESTORE_PROFILE, OTHER_RESTORE_PROFILE)

        /** The main thread, where the app's connects run. */
        val main = StandardTestDispatcher(test.testScheduler)
        val restore = RestoreConnection(
            manager.state,
            manager::connect,
            manager::disconnect,
            profiles,
            record,
            test.backgroundScope,
            main,
        )
    }

    @Test
    fun `a delayed idle emission cannot restore the disconnect marker after a wipe`() = runTest {
        val env = Env(this, connectedTo(RESTORE_PROFILE))
        runCurrent()
        env.manager.disconnect()
        env.restore.clearDisconnectRecord()
        runCurrent()
        assertEquals(false, env.record.disconnected())

        env.manager.state.value = connectedTo(OTHER_RESTORE_PROFILE)
        runCurrent()
        env.manager.disconnect()
        runCurrent()
        assertTrue(env.record.disconnected())
    }

    @Test
    fun `the first activity of a process with a saved profile connects it once`() = runTest {
        val env = Env(this)

        env.restore.activityCreated(RESTORE_PROFILE.id)
        assertEquals(Phase.Restoring, env.restore.phase.value)
        runCurrent()

        assertEquals(listOf(RESTORE_PROFILE), env.manager.connects)
        env.manager.state.value = connectedTo(RESTORE_PROFILE)
        runCurrent()
        assertEquals(Phase.None, env.restore.phase.value)
        assertEquals(1, env.manager.connects.size)
    }

    @Test
    fun `a later activity of the same process connects nothing, saved profile or not`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(null)
        runCurrent()

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertTrue(env.manager.connects.isEmpty())
        assertEquals(Phase.None, env.restore.phase.value)
    }

    @Test
    fun `a rotation during or after a restore connects nothing more`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.restore.activityCreated(RESTORE_PROFILE.id)
        env.manager.state.value = connectedTo(RESTORE_PROFILE)
        runCurrent()
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertEquals(1, env.manager.connects.size)
    }

    @Test
    fun `nothing connects while the manager is not idle`() = runTest {
        listOf(
            connectedTo(OTHER_RESTORE_PROFILE),
            ConnectionState.Ssh(),
            ConnectionState.Reconnecting(attempt = 1, retryIn = 1.seconds, cause = ConnectionError.Disconnected),
            ConnectionState.Error(ConnectionError.Unreachable),
            ConnectionState.Closed,
        ).forEach { state ->
            val env = Env(this, state)

            env.restore.activityCreated(RESTORE_PROFILE.id)
            runCurrent()

            assertTrue(env.manager.connects.isEmpty(), "while $state")
            assertEquals(Phase.None, env.restore.phase.value, "while $state")
        }
    }

    @Test
    fun `a profile that no longer exists leaves for the server list without connecting`() = runTest {
        val env = Env(this)
        env.profiles.delete(RESTORE_PROFILE.id)

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertTrue(env.manager.connects.isEmpty())
        assertEquals(Phase.Failed, env.restore.phase.value)
    }

    @Test
    fun `profiles that cannot be read leave for the server list without connecting`() = runTest {
        val env = Env(this)
        env.profiles.failing = true

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertTrue(env.manager.connects.isEmpty())
        assertEquals(Phase.Failed, env.restore.phase.value)
    }

    @Test
    fun `a restore that ends in an error leaves for the server list`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.manager.state.value = ConnectionState.Error(ConnectionError.AuthenticationFailed)
        runCurrent()

        assertEquals(Phase.Failed, env.restore.phase.value)
        assertTrue(env.restore.leaveForServerList())
        assertEquals(Phase.None, env.restore.phase.value)
        assertEquals(1, env.manager.connects.size)
        assertEquals(0, env.manager.disconnects, "an error leaves nothing pending")
    }

    @Test
    fun `a restore that stops on a host key approval leaves for the server list`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.manager.state.value = ConnectionState.HostApproval(
            HostKey("ssh-ed25519", ByteArray(32) { it.toByte() }),
            server = connectedTo(RESTORE_PROFILE).server,
        )
        runCurrent()

        assertEquals(Phase.Failed, env.restore.phase.value)
        assertEquals(1, env.manager.disconnects, "no approval waits without a screen")
        assertEquals(ConnectionState.Idle, env.manager.state.value)
    }

    @Test
    fun `a restore whose connect is replaced by a disconnect leaves for the server list`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.manager.state.value = ConnectionState.Idle
        runCurrent()

        assertEquals(Phase.Failed, env.restore.phase.value)
        assertEquals(0, env.manager.disconnects)
    }

    @Test
    fun `a connect started just before the restore's own wins, and the restore connects nothing`() = runTest {
        val env = Env(this)
        // The user's connect is queued on the main thread while the restore reads the profile, so it
        // runs before the restore's last check and connect, which run there too.
        env.profiles.onList = { CoroutineScope(env.main).launch { env.manager.connect(OTHER_RESTORE_PROFILE) } }

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertEquals(listOf(OTHER_RESTORE_PROFILE), env.manager.connects)
        assertEquals(Phase.None, env.restore.phase.value)
    }

    /** The user opens the connect screen during the restore, whose presenter then connects. */
    private fun Env.userConnects(state: ConnectionState) {
        restore.connectScreenOpened()
        manager.connect(OTHER_RESTORE_PROFILE)
        manager.state.value = state
    }

    @Test
    fun `during a restore, a user connect that reaches a host key approval is left alone`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.userConnects(
            ConnectionState.HostApproval(
                HostKey("ssh-ed25519", ByteArray(32) { it.toByte() }),
                server = connectedTo(OTHER_RESTORE_PROFILE).server,
            ),
        )
        runCurrent()

        assertEquals(0, env.manager.disconnects, "the user's approval is not ended")
        assertEquals(Phase.None, env.restore.phase.value, "the user is not sent anywhere")
        assertEquals(listOf(RESTORE_PROFILE, OTHER_RESTORE_PROFILE), env.manager.connects)
    }

    @Test
    fun `during a restore, a user connect that ends in an error is left alone`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.userConnects(ConnectionState.Error(ConnectionError.AuthenticationFailed))
        runCurrent()

        assertEquals(0, env.manager.disconnects)
        assertEquals(Phase.None, env.restore.phase.value)
    }

    @Test
    fun `the restore stops following as soon as the connect screen opens`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        env.restore.connectScreenOpened()
        runCurrent()

        assertEquals(Phase.None, env.restore.phase.value)
        env.manager.state.value = ConnectionState.Error(ConnectionError.Unreachable)
        runCurrent()
        assertEquals(Phase.None, env.restore.phase.value)
        assertEquals(0, env.manager.disconnects)
    }

    @Test
    fun `a connect screen open before the restore connects keeps it from connecting`() = runTest {
        val env = Env(this)
        env.profiles.onList = { env.restore.connectScreenOpened() }

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertTrue(env.manager.connects.isEmpty())
        assertEquals(Phase.None, env.restore.phase.value)
    }

    @Test
    fun `a failed restore whose leave comes after the connect screen opened navigates nowhere`() = runTest {
        val env = Env(this)
        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()
        env.manager.state.value = ConnectionState.Error(ConnectionError.Unreachable)
        runCurrent()
        assertEquals(Phase.Failed, env.restore.phase.value)

        env.restore.connectScreenOpened()

        assertEquals(false, env.restore.leaveForServerList())
        assertEquals(Phase.None, env.restore.phase.value)
    }

    @Test
    fun `a disconnect recorded before the process ended stops the restore and leaves for the server list`() = runTest {
        val env = Env(this, record = FakeDisconnectRecord(initial = true))
        runCurrent()

        env.restore.activityCreated(RESTORE_PROFILE.id)
        runCurrent()

        assertTrue(env.manager.connects.isEmpty())
        assertEquals(Phase.Failed, env.restore.phase.value)
        assertTrue(env.record.value, "kept until a connection stands")
    }

    @Test
    fun `a move to idle from any other state records a disconnect, and a standing connection clears it`() = runTest {
        val env = Env(this)
        runCurrent()
        assertEquals(false, env.record.value, "a new process starts idle: nothing was disconnected")

        env.manager.state.value = connectedTo(RESTORE_PROFILE)
        runCurrent()
        env.manager.state.value = ConnectionState.Idle
        runCurrent()
        assertTrue(env.record.value)

        env.manager.state.value = ConnectionState.Error(ConnectionError.Unreachable)
        runCurrent()
        assertTrue(env.record.value, "an error clears nothing")
        env.manager.state.value = connectedTo(OTHER_RESTORE_PROFILE)
        runCurrent()
        assertEquals(false, env.record.value)

        env.manager.state.value = ConnectionState.Error(ConnectionError.Unreachable)
        runCurrent()
        env.manager.state.value = ConnectionState.Idle
        runCurrent()
        assertTrue(env.record.value, "a disconnect after an error counts too")
    }

    @Test
    fun `an old disconnect record is cleared by the next standing connection`() = runTest {
        val env = Env(this, record = FakeDisconnectRecord(initial = true))
        runCurrent()

        env.manager.state.value = ConnectionState.Ssh()
        runCurrent()
        assertTrue(env.record.value)
        env.manager.state.value = connectedTo(RESTORE_PROFILE)
        runCurrent()

        assertEquals(false, env.record.value)
    }

    @Test
    fun `the profile kept follows the last connection that stood`() {
        val kept = RESTORE_PROFILE.id
        val reconnecting = ConnectionState.Reconnecting(attempt = 1, retryIn = 1.seconds, cause = ConnectionError.Disconnected)

        assertEquals(OTHER_RESTORE_PROFILE.id, RestoreConnection.keep(connectedTo(OTHER_RESTORE_PROFILE), Phase.None, kept))
        assertEquals(kept, RestoreConnection.keep(reconnecting, Phase.None, kept))
        assertEquals(kept, RestoreConnection.keep(ConnectionState.Ssh(), Phase.None, kept))
        assertEquals(kept, RestoreConnection.keep(ConnectionState.Error(ConnectionError.Unreachable), Phase.None, kept))
        assertNull(RestoreConnection.keep(ConnectionState.Idle, Phase.None, kept), "a disconnect forgets it")
        assertNull(RestoreConnection.keep(ConnectionState.Closed, Phase.None, kept))
        assertEquals(kept, RestoreConnection.keep(ConnectionState.Idle, Phase.Restoring, kept), "kept while it is restored")
        assertNull(RestoreConnection.keep(ConnectionState.Error(ConnectionError.Unreachable), Phase.Failed, kept))
        assertNull(RestoreConnection.keep(reconnecting, Phase.None, null))
    }
}
