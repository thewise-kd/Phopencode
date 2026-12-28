package io.github.thewisekd.phopencode.connection

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.storage_api.ProfileRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Brings back the connection that stood when Android ended the process in the background (P15.16).
 * The NavHost then restores its back stack onto a chat or a session list, with a new manager that is
 * idle, and nothing else connects.
 *
 * `MainActivity` keeps the ID of the profile whose connection last stood (see [keep]) in its saved
 * instance state only, under [SAVED_PROFILE_KEY]: a `Bundle`, never on disk, and never an address, a
 * user or a secret. On each of its creations it calls [activityCreated] with that ID.
 *
 * Only the first activity of a process may restore: a later one, after a rotation, any other
 * configuration change, or a recreation while the process lived, connects nothing, and so does a
 * first one without a saved ID or while the manager is not [ConnectionState.Idle].
 *
 * Disconnected on purpose: the saved state is written when the activity stops, so it still holds the
 * ID after a later disconnect, such as the notification's. From its creation on, this follows
 * [state] on [scope] and keeps in [record] whether the last connection was ended by a disconnect,
 * that is a move to [ConnectionState.Idle] from any other state; a standing connection clears it.
 * The record outlives the process, and no restore starts while it holds: [phase] then turns
 * [Phase.Failed], so the user is taken to the server list. It is one flag: never a
 * profile ID, an address, a user or a secret. This is made with the first activity, and before that
 * no screen exists that could connect or disconnect.
 *
 * The restore reads the profile from [profiles] and calls [connect] once. Its last check that the
 * manager is idle and its connect run in one step on [main], where every connect from an idle manager
 * runs too (the connect screen's presenter, and the screens' Reconnect and Retry, run on the main
 * thread), so it never replaces a connect already started: it then ends as [Phase.None].
 *
 * When the profile no longer exists or cannot be read, or the connect stops on a host key approval,
 * an error or anything but a standing connection, [phase] turns [Phase.Failed]. A restore stopped on a
 * host key approval is ended first with [disconnect], so that no approval waits without its screen
 * and the keep-alive does not hold it; one that ended in an error, idle or closed leaves nothing
 * pending. [LeaveFailedRestore] then takes the user back to the server list with the back stack
 * cleared, never to a screen that waits.
 *
 * Only its own connect: every connect the user makes runs from the connect screen,
 * `ConnectRoute.Progress`, whose presenter connects once it is shown. [LeaveFailedRestore] tells
 * [connectScreenOpened] on the main thread as soon as that screen is the destination, before its
 * presenter exists. From then on the restore follows nothing more and ends as [Phase.None]: no
 * disconnect and no navigation. Its decision to act on an outcome (the disconnect's first,
 * synchronous step, which ends the connection that stands, and [Phase.Failed]), and the navigation
 * that follows, each run in one step on [main] that first checks the connect screen was not opened,
 * so they never fall on a connect the user started.
 *
 * One per process (a Koin single), so its decision and [phase] outlive the activity. Nothing here
 * logs.
 *
 * @param state The manager's state.
 * @param connect The manager's connect; it changes [state] before it returns.
 * @param disconnect The manager's disconnect; it runs on [scope], never on the main thread.
 * @param record Whether the last connection was ended on purpose; see above.
 * @param scope The app's scope, where the profile is read and the connect followed.
 * @param main Where the app's connects run: the main thread.
 */
class RestoreConnection(
    private val state: StateFlow<ConnectionState>,
    private val connect: (ServerProfile) -> Unit,
    private val disconnect: suspend () -> Unit,
    private val profiles: ProfileRepository,
    private val record: DisconnectRecord,
    private val scope: CoroutineScope,
    private val main: CoroutineContext = Dispatchers.Main.immediate,
) {
    /** Where a restore stands. */
    enum class Phase {
        /** No restore runs, or it brought the connection back. */
        None,

        /** The saved profile is being read or connected. */
        Restoring,

        /** It could not bring the connection back; the user is to be taken to the server list. */
        Failed,
    }

    private val mutablePhase = MutableStateFlow(Phase.None)

    val phase: StateFlow<Phase> = mutablePhase.asStateFlow()

    /** The manager's state, which decides the profile kept (see [keep]). */
    val connection: StateFlow<ConnectionState> get() = state

    /** True until the first activity of the process was created. */
    private val first = AtomicBoolean(true)

    /** Whether the connect screen was opened: from then on the connection is the user's. Main thread only writes. */
    private val takenOver = MutableStateFlow(false)

    private val recordLock = Any()
    private var wasActive = false

    init {
        scope.launch { followDisconnects() }
    }

    /** Records a move to idle from any other state, and clears the record once a connection stands. */
    private suspend fun followDisconnects() {
        state.collect { now ->
            synchronized(recordLock) {
                if (now != state.value) return@synchronized
                when {
                    now is ConnectionState.Connected -> record.record(disconnected = false)
                    now == ConnectionState.Idle && wasActive -> record.record(disconnected = true)
                }
                wasActive = now != ConnectionState.Idle
            }
        }
    }

    /** A queued idle emission from the wipe's disconnect must not write the marker back. */
    internal fun clearDisconnectRecord() = synchronized(recordLock) {
        wasActive = false
        record.clear()
    }

    /**
     * Called by each creation of the activity with the profile ID its saved state kept, if any.
     * Starts a restore only on the first creation of the process; see the class comment.
     */
    fun activityCreated(saved: ServerProfileId?) {
        if (!first.compareAndSet(true, false)) return
        if (saved == null || state.value != ConnectionState.Idle) return
        mutablePhase.value = Phase.Restoring
        scope.launch { restore(saved) }
    }

    /**
     * The connect screen is the destination now; called on the main thread before its presenter
     * connects. Any connection from now on is the user's; see the class comment.
     */
    fun connectScreenOpened() {
        takenOver.value = true
    }

    /**
     * Called on the main thread after [Phase.Failed], in the same step as the navigation it allows:
     * true when the user is to be taken to the server list, false when the connect screen was
     * opened meanwhile. Either way the phase is [Phase.None] afterwards.
     */
    fun leaveForServerList(): Boolean {
        val leave = !takenOver.value
        mutablePhase.compareAndSet(Phase.Failed, Phase.None)
        return leave
    }

    private suspend fun restore(id: ServerProfileId) {
        // The user ended that connection: nothing comes back by itself, and the restored screen
        // would wait on nothing, so the user goes to the server list.
        if (record.disconnected()) {
            mutablePhase.value = Phase.Failed
            return
        }
        val profile = find(id)
        if (profile == null) {
            mutablePhase.value = Phase.Failed
            return
        }
        // One step on the thread of every other connect: none can fall between the check and ours.
        val started = withContext(main) {
            val idle = !takenOver.value && state.value == ConnectionState.Idle
            if (idle) connect(profile)
            idle
        }
        if (!started) {
            // Something connected meanwhile: that connection decides, not the restore.
            mutablePhase.value = Phase.None
            return
        }
        // Stops following as soon as the connect screen opens: what comes after is the user's.
        val end = combine(state, takenOver) { now, mine -> now.takeUnless { mine } }
            .first { it == null || it.endsRestore() }
        withContext(main) { settle(end) }
    }

    /** On the main thread: acts on [end] only while it is the restore's own outcome. */
    private fun settle(end: ConnectionState?) {
        if (end == null || takenOver.value || end is ConnectionState.Connected) {
            mutablePhase.value = Phase.None
            return
        }
        mutablePhase.value = Phase.Failed
        // Nobody can answer the approval once the user is on the server list. Undispatched, the
        // disconnect ends this connection before the step returns; it closes nothing on this thread.
        if (end is ConnectionState.HostApproval) scope.launch(start = CoroutineStart.UNDISPATCHED) { disconnect() }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun find(id: ServerProfileId): ServerProfile? = try {
        profiles.list().firstOrNull { it.id == id }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Storage that cannot be read: the restore cannot know the profile.
        null
    }

    /** Whether the connect of a restore has come to rest: it stands, or it needs the user. */
    private fun ConnectionState.endsRestore(): Boolean = when (this) {
        is ConnectionState.Connected, is ConnectionState.HostApproval, is ConnectionState.Error,
        ConnectionState.Idle, ConnectionState.Closed,
        -> true
        is ConnectionState.Ssh, is ConnectionState.Server, is ConnectionState.Api, is ConnectionState.Reconnecting,
        -> false
    }

    companion object {
        /** The key of the profile ID in the activity's saved instance state. */
        const val SAVED_PROFILE_KEY: String = "phopencode.restore.profile"

        /**
         * The profile ID to keep, given the one [kept] so far: the profile of a standing connection;
         * none after a disconnect or a close, or once a restore failed; otherwise the one kept, also
         * while a connection is made again or ended in an error, and while a restore runs.
         */
        fun keep(state: ConnectionState, phase: Phase, kept: ServerProfileId?): ServerProfileId? = when {
            phase == Phase.Failed -> null
            state is ConnectionState.Connected -> state.server.profileId
            phase == Phase.Restoring -> kept
            state == ConnectionState.Idle || state == ConnectionState.Closed -> null
            else -> kept
        }
    }
}

/**
 * Takes the user to the server list, with the back stack cleared, once a restore of [restore] failed,
 * unless the connect screen was opened meanwhile; and tells [restore] when the connect screen opens.
 * Compose it beside the NavHost, with the same [navController].
 */
@Composable
fun LeaveFailedRestore(restore: RestoreConnection, navController: NavHostController) {
    DisposableEffect(restore, navController) {
        // Called at once with the current destination, then on every change, on the main thread.
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            if (destination.hasRoute<ConnectRoute.Progress>()) restore.connectScreenOpened()
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }
    val phase by restore.phase.collectAsState()
    LaunchedEffect(phase) {
        if (phase != RestoreConnection.Phase.Failed) return@LaunchedEffect
        if (!restore.leaveForServerList()) return@LaunchedEffect
        navController.navigate(ConnectRoute.ServerList) {
            popUpTo(navController.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }
}

/**
 * Whether the last connection was ended on purpose (see [RestoreConnection]): one flag that outlives
 * the process, and nothing else.
 */
interface DisconnectRecord {
    fun disconnected(): Boolean

    fun record(disconnected: Boolean)

    fun clear() = record(false)
}

/**
 * The real [DisconnectRecord]: an empty file in the app's private no-backup directory while the flag
 * holds, so a backup never brings it to another install. It holds nothing at all, so nothing about a
 * server and nothing secret. A file that cannot be checked counts as set, so that a doubt never
 * reconnects; a failed write is dropped, remembered in memory for this run.
 */
class FileDisconnectRecord(directory: File) : DisconnectRecord {
    private val file = File(directory, FILE_NAME)

    /** Guards [known] and every check or change of [file], so the two always agree. */
    private val lock = Any()

    /** Guarded by [lock]: the flag as last read or recorded; null until either happened. */
    private var known: Boolean? = null

    /** Test seam: runs under the lock right after the first read checked the file. */
    internal var afterFirstCheck: (() -> Unit)? = null

    override fun disconnected(): Boolean = synchronized(lock) {
        known ?: run {
            val onDisk = try {
                file.exists()
            } catch (_: SecurityException) {
                true
            }
            afterFirstCheck?.invoke()
            // A value recorded meanwhile is newer than what the file said.
            known ?: onDisk.also { known = it }
        }
    }

    override fun record(disconnected: Boolean): Unit = synchronized(lock) {
        // Compared with the value in force: never read nor recorded, the file is written anyway.
        if (known == disconnected) return
        known = disconnected
        try {
            if (disconnected) file.createNewFile() else file.delete()
        } catch (_: IOException) {
            // Remembered in memory for this run; see the class.
        } catch (_: SecurityException) {
            // The same.
        }
    }

    /** Unlike a routine connection update, a wipe always retries the unlink and reports failure. */
    override fun clear() = synchronized(lock) {
        known = null
        Files.deleteIfExists(file.toPath())
        known = false
    }

    internal companion object {
        const val FILE_NAME = "restore_disconnected"
    }
}
