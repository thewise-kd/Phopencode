package io.github.thewisekd.phopencode.connection

import io.github.thewisekd.phopencode.core.api.OpencodeClient
import io.github.thewisekd.phopencode.core.api.ServerInfo
import io.github.thewisekd.phopencode.core.model.SecretRef
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.model.SshAuth
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionServer
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.storage_api.HostEndpoint
import io.github.thewisekd.phopencode.core.storage_api.ProfileRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** Made up; `.invalid` never resolves. The tests check that none of it reaches the saved state. */
internal const val RESTORE_HOST = "restore-host.invalid"
internal const val RESTORE_USER = "restore-user"

internal val RESTORE_PROFILE = ServerProfile(
    id = ServerProfileId("restore-profile"),
    name = "Restore server",
    host = RESTORE_HOST,
    username = RESTORE_USER,
    auth = SshAuth.Password(SecretRef("restore-ssh-login")),
)

internal val OTHER_RESTORE_PROFILE = RESTORE_PROFILE.copy(id = ServerProfileId("restore-other"), name = "Other")

/** A client the tests never call. */
private object UnusedClient : OpencodeClient {
    override val sessions get() = error("not used")
    override val messages get() = error("not used")
    override val interactions get() = error("not used")
    override val catalog get() = error("not used")
    override val vcs get() = error("not used")
    override val fs get() = error("not used")
    override val events get() = error("not used")

    override suspend fun serverInfo(): ServerInfo = error("not used")

    override fun close() = Unit
}

internal fun connectedTo(profile: ServerProfile, generation: Long = 1): ConnectionState.Connected =
    ConnectionState.Connected(
        UnusedClient,
        ServerInfo(version = "2.3.0"),
        generation = generation,
        server = ConnectionServer(profile.id, HostEndpoint(profile.host, profile.port)),
    )

/** The manager as the restore sees it: a state the test sets, and the connects and disconnects asked for. */
internal class FakeRestoreManager(initial: ConnectionState = ConnectionState.Idle) {
    val state = MutableStateFlow(initial)
    val connects = mutableListOf<ServerProfile>()

    /** What [connect] turns the state into, as the manager does at once. */
    var onConnect: (ServerProfile) -> ConnectionState = { ConnectionState.Ssh() }

    @Volatile
    var disconnects = 0
        private set

    fun connect(profile: ServerProfile) {
        synchronized(connects) { connects += profile }
        state.value = onConnect(profile)
    }

    suspend fun disconnect() {
        disconnects++
        state.value = ConnectionState.Idle
    }
}

/** Saved profiles in memory; [failing] makes every read throw. */
internal class FakeProfiles(vararg profiles: ServerProfile) : ProfileRepository {
    private val saved = MutableStateFlow(profiles.toList())

    @Volatile
    var failing = false

    /** Runs on each [list], before it answers. */
    @Volatile
    var onList: () -> Unit = {}

    override fun observe(): Flow<List<ServerProfile>> = saved

    override suspend fun list(): List<ServerProfile> {
        onList()
        check(!failing) { "storage unavailable" }
        return saved.value
    }

    override suspend fun save(profile: ServerProfile) {
        saved.value = saved.value.filterNot { it.id == profile.id } + profile
    }

    override suspend fun update(id: ServerProfileId, transform: (ServerProfile) -> ServerProfile?): ServerProfile? =
        error("Restore does not edit profiles")

    override suspend fun delete(id: ServerProfileId) {
        saved.value = saved.value.filterNot { it.id == id }
    }

    override suspend fun deleteIfUnchanged(expected: ServerProfile): Boolean =
        error("Restore does not delete profiles")
}

/** The record of a disconnect in memory; hand the same one to a later "process" to keep it. */
internal class FakeDisconnectRecord(initial: Boolean = false) : DisconnectRecord {
    @Volatile
    var value = initial

    override fun disconnected(): Boolean = value

    override fun record(disconnected: Boolean) {
        value = disconnected
    }
}
