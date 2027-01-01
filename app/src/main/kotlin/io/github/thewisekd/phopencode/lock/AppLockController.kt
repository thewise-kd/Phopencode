package io.github.thewisekd.phopencode.lock

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Main thread, one per task. Neither an intent nor saved state can supply an unlocked session. */
internal class AppLockController(private val now: () -> Long = SystemClock::elapsedRealtime) : ViewModel() {
    private var policy: AppSettings? by mutableStateOf(null)
    private val enabled get() = policy?.appLockEnabled
    private var verification: Job? = null
    private var successBeforeResume = false
    private class Disable(val target: AppSettings) {
        var committed = false
    }

    private var disable by mutableStateOf<Disable?>(null)
    private var backgroundSince: Long? = null
    private var state by mutableStateOf(Lifecycle.State.CREATED)
    private var authorized by mutableStateOf(false)
    internal var pending: ((Boolean) -> Unit)? = null
    internal var skipNextPrompt = false

    val needsAuthentication get() = enabled == true && !authorized
    val awaitingDisable get() = disable != null && enabled == true
    val resumed get() = state == Lifecycle.State.RESUMED
    val covered get() = enabled == null || needsAuthentication || enabled == true && !resumed

    fun update(settings: AppSettings) {
        if (policy?.sameAppLockAs(settings) == true) return
        // An initially open session can enable the lock without covering the settings switch.
        // A transient disable or wipe must never grant authorization to an already locked task.
        if (policy == null) authorized = !settings.appLockEnabled
        // The observer can see the disabled policy before the save returns. A wipe can
        // emit that exact policy too, so require both observation and our own commit.
        val attempt = disable
        if (attempt != null && !attempt.target.sameAppLockAs(settings)) {
            val target = attempt.target
            if (attempt.committed && policy?.sameAppLockAs(target) == true &&
                target.withNewAppLock(true, target.appLockGraceSeconds).sameAppLockAs(settings)
            ) authorized = true
            disable = null
        }
        verification?.cancel()
        successBeforeResume = false
        policy = settings
    }

    fun start() {
        state = Lifecycle.State.STARTED
    }

    fun resume() {
        backgroundSince?.let { since ->
            val current = policy
            if (current?.appLockEnabled == true && now() - since >= current.appLockGraceSeconds * 1_000L) {
                authorized = false
            }
        }
        if (successBeforeResume) authorized = true
        successBeforeResume = false
        backgroundSince = null
        state = Lifecycle.State.RESUMED
    }

    fun pause() {
        state = Lifecycle.State.STARTED
    }

    fun stop(changingConfigurations: Boolean) {
        state = Lifecycle.State.CREATED
        if (changingConfigurations) return
        disable = null
        verification?.cancel()
        successBeforeResume = false
        if (backgroundSince == null) backgroundSince = now()
    }

    fun disablePolicy(): AppSettings? = policy?.takeIf { it.appLockEnabled && !covered && pending == null }

    /** A credential may return before resume. It does not itself unlock the current policy. */
    suspend fun confirmDisable(expected: AppSettings, write: suspend () -> Boolean): Boolean {
        if (!state.isAtLeast(Lifecycle.State.STARTED) || policy?.sameAppLockAs(expected) != true) return false
        val attempt = Disable(expected.withNewAppLock(false, expected.appLockGraceSeconds))
        disable = attempt
        try {
            attempt.committed = write()
            return true
        } finally {
            if (!attempt.committed && disable === attempt) disable = null
        }
    }

    /** Capture the issuing generation in the retained callback, never in the recreated host. */
    fun unlockCallback(settings: SettingsRepository): ((Boolean) -> Unit)? {
        val expected = policy ?: return null
        if (!needsAuthentication || pending != null || verification?.isActive == true) return null
        disable = null
        return { success ->
            if (success && canAccept(expected)) {
                // The activity's observer may still be catching up, especially after rotation.
                verification = viewModelScope.launch {
                    val current = try {
                        settings.observeForAppLock().first()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return@launch
                    }
                    result(expected, expected.sameAppLockAs(current))
                }
            }
        }
    }

    private fun canAccept(expected: AppSettings) = needsAuthentication &&
        state.isAtLeast(Lifecycle.State.STARTED) && policy?.sameAppLockAs(expected) == true

    fun result(expected: AppSettings, success: Boolean) {
        if (!success || !canAccept(expected)) return
        // A credential Activity can return at STARTED. Consume that success only on the
        // matching return, even with immediate expiry, and only if the policy still matches.
        if (resumed) authorized = true else successBeforeResume = true
    }

    fun complete(success: Boolean) {
        val callback = pending ?: return
        pending = null
        if (!resumed && !success) skipNextPrompt = true
        callback(success)
    }

    override fun onCleared() = complete(false)
}
