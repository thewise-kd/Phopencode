package io.github.thewisekd.phopencode.lock

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import io.github.thewisekd.phopencode.core.storage_api.AppSettings

/** Main thread, one per task. Neither an intent nor saved state can supply an unlocked session. */
internal class AppLockController(private val now: () -> Long = SystemClock::elapsedRealtime) : ViewModel() {
    private var enabled: Boolean? by mutableStateOf(null)
    private var graceMillis = 0L
    private var backgroundSince: Long? = null
    private var state by mutableStateOf(Lifecycle.State.CREATED)
    private var authorized by mutableStateOf(false)
    internal var pending: ((Boolean) -> Unit)? = null
    internal var skipNextPrompt = false

    val needsAuthentication get() = enabled == true && !authorized
    val resumed get() = state == Lifecycle.State.RESUMED
    val covered get() = enabled == null || needsAuthentication || enabled == true && !resumed

    fun update(settings: AppSettings) {
        // Enabling from an open session applies on the next return, not over the settings switch.
        if (!settings.appLockEnabled) authorized = true
        enabled = settings.appLockEnabled
        graceMillis = settings.appLockGraceSeconds * 1_000L
    }

    fun start() {
        state = Lifecycle.State.STARTED
    }

    fun resume() {
        backgroundSince?.let { since ->
            if (enabled == true && now() - since >= graceMillis) authorized = false
        }
        backgroundSince = null
        state = Lifecycle.State.RESUMED
    }

    fun pause() {
        state = Lifecycle.State.STARTED
    }

    fun stop(changingConfigurations: Boolean) {
        state = Lifecycle.State.CREATED
        if (!changingConfigurations && backgroundSince == null) backgroundSince = now()
    }

    fun result(success: Boolean) {
        // Ignore late callbacks while stopped. A credential Activity can return its result
        // at start, before resume: that fresh success supersedes even immediate expiry.
        if (needsAuthentication && success && state.isAtLeast(Lifecycle.State.STARTED)) {
            backgroundSince = null
            authorized = true
        }
    }

    fun complete(success: Boolean) {
        val callback = pending ?: return
        pending = null
        if (!resumed && !success) skipNextPrompt = true
        callback(success)
    }

    override fun onCleared() = complete(false)
}
