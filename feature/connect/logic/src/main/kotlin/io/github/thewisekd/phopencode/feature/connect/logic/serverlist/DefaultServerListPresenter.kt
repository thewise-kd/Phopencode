package io.github.thewisekd.phopencode.feature.connect.logic.serverlist

import io.github.thewisekd.phopencode.core.model.SecretRef
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.model.SshAuth
import io.github.thewisekd.phopencode.core.storage_api.ProfileRepository
import io.github.thewisekd.phopencode.core.storage_api.RecentFoldersStore
import io.github.thewisekd.phopencode.core.storage_api.SecretStore
import io.github.thewisekd.phopencode.core.storage_api.SshKeyIndex
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerListError
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerListEvent
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerListIntent
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerListPresenter
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerListState
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * The saved servers, most recently used first. It follows [ProfileRepository.observe] from the
 * moment its scope runs, so changes made on other screens show up here.
 *
 * Selecting a server saves it with [clock]'s time as its last use, which moves it on top, and only
 * then opens the connection flow. Deleting a server removes the profile, then forgets its recent
 * folders and deletes the secrets only it refers to. Storage failures become the state's
 * [ServerListError], never a crash. Select and delete run one at a time, so a selection cannot
 * save back a server that a delete has just removed.
 *
 * @param secrets Deleting a server deletes the secrets only it refers to.
 * @param keyIndex A key's secrets belong to the index, so deleting a server leaves them.
 * @param recentFolders Deleting a server forgets its recent folders.
 * @param clock Marks a selected server as used.
 */
class DefaultServerListPresenter(
    private val profiles: ProfileRepository,
    private val secrets: SecretStore,
    private val keyIndex: SshKeyIndex,
    private val recentFolders: RecentFoldersStore,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
) : ServerListPresenter {
    private val mutableState = MutableStateFlow(ServerListState())

    override val state: StateFlow<ServerListState> = mutableState.asStateFlow()

    // Unlimited, so that onIntent can send without suspending and no event is dropped.
    private val eventChannel = Channel<ServerListEvent>(Channel.UNLIMITED)

    override val events: Flow<ServerListEvent> = eventChannel.receiveAsFlow()

    /** Serializes the writes that select and delete make. */
    private val writes = Mutex()

    init {
        // The screen's scope may be Dispatchers.Main.immediate, which runs a launch at once; the
        // yield hands it back to the dispatcher, so nothing runs inside the constructor.
        scope.launch {
            yield()
            load()
        }
    }

    override fun onIntent(intent: ServerListIntent) {
        when (intent) {
            is ServerListIntent.Select -> scope.launch { select(intent.id) }
            ServerListIntent.Add -> send(ServerListEvent.OpenForm(null))
            is ServerListIntent.Edit -> send(ServerListEvent.OpenForm(intent.id))
            ServerListIntent.OpenKeys -> send(ServerListEvent.OpenKeys)
            ServerListIntent.OpenSettings -> send(ServerListEvent.OpenSettings)
            is ServerListIntent.RequestDelete -> mutableState.update { current ->
                current.copy(pendingDelete = current.servers.firstOrNull { it.id == intent.id })
            }
            ServerListIntent.ConfirmDelete -> confirmDelete()
            ServerListIntent.CancelDelete -> mutableState.update { it.copy(pendingDelete = null) }
            ServerListIntent.DismissError -> mutableState.update { it.copy(error = null) }
        }
    }

    private fun send(event: ServerListEvent) {
        eventChannel.trySend(event)
    }

    private suspend fun load() {
        // observe() itself may throw rather than return a failing flow.
        val updates = attempt(ServerListError.LoadFailed) { profiles.observe() }
        if (updates == null) {
            mutableState.update { it.copy(loading = false) }
            return
        }
        updates
            .catch { e ->
                if (e is CancellationException) throw e
                mutableState.update { it.copy(loading = false, error = ServerListError.LoadFailed) }
            }
            .collect { list ->
                val sorted = list.sortedWith(ProfileRepository.MOST_RECENTLY_USED_FIRST)
                mutableState.update { current ->
                    current.copy(
                        loading = false,
                        servers = sorted,
                        // A pending server deleted or changed elsewhere follows the repository.
                        pendingDelete = current.pendingDelete?.let { pending -> sorted.firstOrNull { it.id == pending.id } },
                    )
                }
            }
    }

    private suspend fun select(id: ServerProfileId) {
        val selected = writes.withLock {
            attempt(ServerListError.SaveFailed) {
                val usedAt = clock.now()
                profiles.update(id) { it.copy(lastUsedAt = usedAt) } != null
            } ?: false
        }
        if (selected) send(ServerListEvent.OpenProgress(id))
    }

    private fun confirmDelete() {
        var target: ServerProfile? = null
        mutableState.update { current ->
            target = current.pendingDelete
            current.copy(pendingDelete = null)
        }
        val profile = target ?: return
        scope.launch { writes.withLock { delete(profile.id) } }
    }

    private suspend fun delete(id: ServerProfileId) {
        // A concurrent edit can rotate secrets during the index read. On conflict, start over
        // so cleanup only considers references from the version we actually removed.
        do {
            currentCoroutineContext().ensureActive()
            val profile = attempt(ServerListError.DeleteFailed) {
                profiles.list().firstOrNull { it.id == id }
            } ?: return
            val indexed = attempt(ServerListError.DeleteFailed) {
                keyIndex.list().flatMap { listOfNotNull(it.privateKeyRef, it.passphraseRef) }
            } ?: return

            currentCoroutineContext().ensureActive()
            var committed: Boolean? = null
            try {
                committed = attempt(ServerListError.DeleteFailed) { profiles.deleteIfUnchanged(profile) }
            } finally {
                // Cancellation can win the race to return from a committed write. If uncertain,
                // confirm removal before touching folders or secrets, then finish despite teardown.
                withContext(NonCancellable) {
                    val removed = committed ?: attempt(ServerListError.DeleteFailed) {
                        profiles.list().none { it.id == id }
                    }
                    if (removed == true) cleanup(id, profile.secretRefs().toSet() - indexed)
                }
            }
        } while (committed == false)
    }

    private suspend fun cleanup(id: ServerProfileId, candidates: Set<SecretRef>) {
        attempt(ServerListError.DeleteFailed) { recentFolders.forget(id) }
        // Earlier cleanup steps may suspend. Recheck ownership for each secret and keep it
        // if either store cannot be read, without skipping the remaining candidates.
        for (ref in candidates) {
            attempt(ServerListError.DeleteFailed) {
                if (keyIndex.list().any { it.privateKeyRef == ref || it.passphraseRef == ref }) return@attempt
                if (profiles.list().none { ref in it.secretRefs() }) secrets.delete(ref)
            }
        }
    }

    /**
     * Runs [block]; a failure shows [error] and returns null. Cancellation passes through. Any
     * exception counts, not only the IOException the stores promise: a storage bug must not crash
     * the app's start screen.
     */
    private suspend fun <T> attempt(error: ServerListError, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        mutableState.update { it.copy(error = error) }
        null
    }

    private fun ServerProfile.secretRefs(): List<SecretRef> {
        val authRefs = when (val auth = auth) {
            is SshAuth.Password -> listOf(auth.secretRef)
            is SshAuth.PrivateKey -> listOfNotNull(auth.keyRef, auth.passphraseRef)
        }
        return authRefs + listOfNotNull(opencodeCredential, portKnock)
    }
}
