package io.github.thewisekd.phopencode.feature.connect.logic.contract

import io.github.thewisekd.phopencode.core.model.FileEntry
import io.github.thewisekd.phopencode.core.model.ServerProfileId

enum class FolderError {
    /** No connection stands, so the server cannot be browsed. */
    NotConnected,

    /** The folder cannot be read with the logged-in user's permissions. */
    PermissionDenied,

    NotFound,

    /** Any other SFTP failure. */
    Failed,

    /** The recent folders could not be read or written. */
    StorageFailed,
}

/**
 * Picking the project folder on the server of the active connection, over SFTP (P4.12, P4.13).
 * Paths are absolute paths on the server.
 *
 * @property path The folder shown, or null before the first listing.
 * @property entries The children of [path] that can be opened as folders, without the hidden ones
 *   (a name that starts with `.`) unless [showHidden] (P9.31).
 * @property recent The active server's recent folders, newest first.
 * @property recentProfile The profile that supplied [recent], so an old row cannot edit a different server.
 * @property errorDetail With [FolderError.Failed] from a failed listing, the failure's class chain,
 *   for example `SshException.Sftp(Failed) <- java.io.EOFException`: class names only, never a
 *   message, path or host. With [FolderError.NotConnected] while the connection state is an
 *   error, that error's type and its cause's class chain, for example `Api(Unauthorized)` or
 *   `Unexpected <- java.lang.IllegalStateException`; while the connection state is idle or
 *   closed, exactly `Idle` or `Closed` (P9.24); it follows the state (P9.22). Null otherwise,
 *   for example while a connect or reconnect is under way, and cleared with the error.
 * @property debugDetail Only while diagnostics are on, that is in a debuggable build (P9.25); null
 *   otherwise, always. With [FolderError.Failed] or [FolderError.NotConnected], the full failure
 *   chain with messages and stack frames, and for [FolderError.NotConnected] also why the
 *   connection last ended; it follows the connection like [errorDetail], and is cleared with the
 *   error. It may quote server addresses and paths, which stay on the device, but never a password
 *   or a key. [errorDetail] is the same whether diagnostics are on or off.
 * @property debugFailure The failure [debugDetail] is built from, kept so that the detail can be
 *   built again as the connection changes; set only while diagnostics are on.
 * @property showHidden The user asked to see hidden folders, those whose name starts with `.`. Off
 *   when the picker opens; it holds while the picker is open, across folders and refreshes. It only
 *   filters [entries]: [recent] and the paths the user opens or selects are never filtered.
 * @property hiddenCount How many folders of [path] [entries] leaves out because they are hidden;
 *   0 while [showHidden].
 * @property listing Every child of [path] that can be opened as a folder, hidden or not: what
 *   [entries] is filtered from, so that a change of [showHidden] needs no new listing.
 *
 * Prints counts and presence only: whether [path] is set, how many [entries], [recent] and
 * [listing] there are, the [error], [errorDetail] (class names only), and whether [debugDetail] and
 * [debugFailure] are set; never a path, an entry, the debug detail or the failure's message.
 */
data class FolderState(
    val loading: Boolean = true,
    val path: String? = null,
    val entries: List<FileEntry> = emptyList(),
    val recent: List<String> = emptyList(),
    val error: FolderError? = null,
    val errorDetail: String? = null,
    val debugDetail: String? = null,
    internal val debugFailure: Throwable? = null,
    val showHidden: Boolean = false,
    val hiddenCount: Int = 0,
    internal val listing: List<FileEntry> = emptyList(),
    val recentProfile: ServerProfileId? = null,
) {
    /** [path] has a parent folder. */
    val canGoUp: Boolean get() = path != null && path.trimEnd('/').isNotEmpty()

    override fun toString(): String =
        "FolderState(loading=$loading, path=${path.presence()}, entries=${entries.size}, recent=${recent.size}, " +
            "error=$error, errorDetail=$errorDetail, debugDetail=${debugDetail.presence()}, " +
            "debugFailure=${debugFailure.presence()}, showHidden=$showHidden, hiddenCount=$hiddenCount, " +
            "listing=${listing.size})"
}

private fun Any?.presence(): String = if (this == null) "null" else "***"

sealed interface FolderIntent {
    /** Shows [path], a child of the current folder or a recent folder. */
    data class Open(val path: String) : FolderIntent

    /** Shows the parent of the current folder. */
    data object Up : FolderIntent

    /** Picks [path] as the project folder and puts it first among the recent folders. */
    data class Select(val path: String) : FolderIntent

    data class RemoveRecent(val path: String, val profile: ServerProfileId?) : FolderIntent

    /** Lists the current folder again, for example after an error. */
    data object Retry : FolderIntent

    data object DismissError : FolderIntent

    /** Shows or hides the folders whose name starts with `.`; the folder is not listed again. */
    data class SetShowHidden(val show: Boolean) : FolderIntent

    data object Close : FolderIntent
}

sealed interface FolderEvent {
    /** @property directory The picked folder, absolute. */
    data class Selected(val directory: String) : FolderEvent

    data object Close : FolderEvent
}

interface FolderPresenter : Presenter<FolderState, FolderIntent, FolderEvent>
