package io.github.thewisekd.phopencode.feature.connect.logic.contract

import io.github.thewisekd.phopencode.core.model.ServerProfileId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The saved server the connection was last started for. The connection flow sets it before it
 * connects. Process restore bypasses that flow, so the folder picker can initialize it once from
 * the profile of a standing connection. The ID alone says nothing about whether the
 * connection stands, so a reader checks `ConnectionManager.state` too. One instance per app.
 */
class ActiveServer {
    private val current = MutableStateFlow<ServerProfileId?>(null)
    private var initialized = false

    /** Null until the first connect, and after [set] with null. */
    val id: StateFlow<ServerProfileId?> = current.asStateFlow()

    @Synchronized
    fun set(id: ServerProfileId?) {
        initialized = true
        current.value = id
    }

    /** Never overwrite a user choice, including an explicit clear, even across picker instances. */
    @Synchronized
    internal fun restoreIfUnset(profile: ServerProfileId) {
        if (!initialized) set(profile)
    }
}
