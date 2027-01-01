package io.github.thewisekd.phopencode.lock

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.biometric.AuthenticationRequest.Biometric
import androidx.biometric.AuthenticationResult
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.registerForAuthenticationResult
import io.github.thewisekd.phopencode.R
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.feature.settings.logic.contract.AppLockAuthentication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun allowedAuthenticators(api: Int): Int = Authenticators.DEVICE_CREDENTIAL or
    if (api >= 30) Authenticators.BIOMETRIC_STRONG else Authenticators.BIOMETRIC_WEAK

private fun available(context: Context): Boolean = try {
    BiometricManager.from(context).canAuthenticate(allowedAuthenticators(Build.VERSION.SDK_INT)) ==
        BiometricManager.BIOMETRIC_SUCCESS
} catch (_: RuntimeException) {
    false
}

internal interface PromptFactory {
    fun canAuthenticate(context: Context): Boolean
    fun create(activity: ComponentActivity, complete: (Boolean) -> Unit): DevicePrompt
}

internal interface DevicePrompt {
    fun launch(title: String)
    fun cancel()
}

/** AndroidX's ComponentActivity BiometricPrompt API also owns the older keyguard activity result. */
internal class AndroidPrompt(private val activity: ComponentActivity, complete: (Boolean) -> Unit) : DevicePrompt {
    companion object : PromptFactory {
        override fun canAuthenticate(context: Context) = available(context)
        override fun create(activity: ComponentActivity, complete: (Boolean) -> Unit) = AndroidPrompt(activity, complete)
    }

    private val launcher = activity.registerForAuthenticationResult { result ->
        complete(result is AuthenticationResult.Success)
    }

    override fun launch(title: String) {
        check(available(activity))
        val strength = if (Build.VERSION.SDK_INT >= 30) Biometric.Strength.Class3() else Biometric.Strength.Class2
        launcher.launch(Biometric.Builder(title, Biometric.Fallback.DeviceCredential).setMinStrength(strength).build())
    }

    override fun cancel() = launcher.cancel()
}

/** One launcher per activity, registered unconditionally on creation, even across rotation. */
internal class PromptHost(
    val controller: AppLockController,
    private val prompt: DevicePrompt,
    private val settings: SettingsRepository,
    var context: Context,
) {
    fun unlock() {
        val callback = controller.unlockCallback(settings) ?: return
        launch(R.string.app_lock_prompt, callback)
    }

    fun launch(title: Int, callback: (Boolean) -> Unit) {
        controller.pending = callback
        try {
            prompt.launch(context.getString(title))
        } catch (_: RuntimeException) {
            controller.complete(false)
            Toast.makeText(context, R.string.app_lock_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    fun cancel() {
        runCatching { prompt.cancel() }
    }
}

/** Settings may only ask the resumed host. Never reuse an unlock success to disable protection. */
internal class BiometricAuthenticator(
    private val context: Context,
    private val factory: PromptFactory,
) : AppLockAuthentication {
    private var active: PromptHost? = null

    fun resume(host: PromptHost) { active = host }

    fun pause(host: PromptHost) {
        if (active === host) active = null
    }

    override fun canAuthenticate() = factory.canAuthenticate(context)

    override suspend fun authenticateToDisable(
        expected: AppSettings,
        write: suspend () -> Boolean,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val host = active ?: return@withContext false
        val lock = host.controller
        if (lock.disablePolicy()?.sameAppLockAs(expected) != true) return@withContext false
        val result = CompletableDeferred<Boolean>()
        host.launch(R.string.app_lock_disable) { result.complete(it) }
        try {
            result.await() && (active == null || active?.controller === lock) && lock.confirmDisable(expected, write)
        } finally {
            // Keep the slot reserved until the terminal result. A cancelled request on API <29
            // may still return from a credential Activity, and must not complete a new request.
            if (!result.isCompleted) {
                result.cancel()
                (active?.takeIf { it.controller === lock } ?: host).cancel()
            }
        }
    }
}
