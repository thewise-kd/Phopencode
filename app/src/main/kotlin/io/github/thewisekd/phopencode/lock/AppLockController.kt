package io.github.thewisekd.phopencode.lock

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import io.github.thewisekd.phopencode.core.storage_api.AppSettings

/** Main thread, one per task. Neither an intent nor saved state can supply an unlocked session. */
internal class AppLockController(private val now: () -> Long = SystemClock::elapsedRealtime) : ViewModel() {
    private var enabled: Boolean? by mutableStateOf(null)
    private var graceMillis = 0L
    private var backgroundSince: Long? = null
    private var foreground by mutableStateOf(false)
    private var authorized by mutableStateOf(false)
    internal var pending: ((Boolean) -> Unit)? = null
    internal var skipNextPrompt = false

    val needsAuthentication get() = enabled == true && !authorized
    val resumed get() = foreground
    val covered get() = enabled == null || needsAuthentication || enabled == true && !foreground

    fun update(settings: AppSettings) {
        // Enabling from an open session applies on the next return, not over the settings switch.
        if (!settings.appLockEnabled) authorized = true
        enabled = settings.appLockEnabled
        graceMillis = settings.appLockGraceSeconds * 1_000L
    }

    fun resume() {
        backgroundSince?.let { since ->
            if (enabled == true && now() - since >= graceMillis) authorized = false
        }
        backgroundSince = null
        foreground = true
    }

    fun pause() {
        foreground = false
    }

    fun stop(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        foreground = false
        if (backgroundSince == null) backgroundSince = now()
    }

    fun result(success: Boolean) {
        if (needsAuthentication && success) {
            // A system credential Activity returns its result *before* our onResume. Don't
            // immediately invalidate that fresh success, or uncover a stopped activity.
            backgroundSince = null
            authorized = true
        }
    }

    fun complete(success: Boolean) {
        val callback = pending ?: return
        pending = null
        if (!foreground && !success) skipNextPrompt = true
        callback(success)
    }

    override fun onCleared() = complete(false)
}
