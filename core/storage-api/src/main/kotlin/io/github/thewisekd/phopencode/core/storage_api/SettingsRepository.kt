package io.github.thewisekd.phopencode.core.storage_api

import kotlinx.coroutines.flow.Flow
import java.io.IOException

/** Ordinary preferences were reset. [appLockCleared] says whether the separate lock policy reset also committed. */
class SettingsClearedException(cause: IOException, val appLockCleared: Boolean = true) :
    IOException("Preferences cleared, data deletion incomplete", cause)

enum class AppLanguage { SYSTEM, TURKISH, ENGLISH }

enum class ThemePreference { SYSTEM, LIGHT, DARK }

/**
 * The user's preferences. Values are not validated here, because settings read back from storage
 * must not crash; the settings screen validates input.
 *
 * @property fileSizeLimitBytes Files above this size get a warning instead of opening directly.
 * @property guideSeen The user finished or skipped the first-run guide, so it no longer opens by
 *   itself. Set by [SettingsRepository.markGuideSeen].
 * @property previewNoticeAccepted The user confirmed the live preview notice, so it is not shown
 *   again. Set by [SettingsRepository.acceptPreviewNotice].
 * @property appLockGeneration Incremented atomically on every policy write, including a wipe.
 *   Even if observation skips intervening changes, old prompts cannot match the new policy.
 */
data class AppSettings(
    val language: AppLanguage = AppLanguage.SYSTEM,
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val fileSizeLimitBytes: Long = DEFAULT_FILE_SIZE_LIMIT_BYTES,
    val guideSeen: Boolean = false,
    val previewNoticeAccepted: Boolean = false,
    val appLockEnabled: Boolean = false,
    val appLockGraceSeconds: Int = DEFAULT_APP_LOCK_GRACE_SECONDS,
    val appLockGeneration: Long = 0,
) {
    fun sameAppLockAs(other: AppSettings): Boolean =
        appLockGeneration == other.appLockGeneration && appLockEnabled == other.appLockEnabled &&
            appLockGraceSeconds == other.appLockGraceSeconds

    fun withNewAppLock(enabled: Boolean, graceSeconds: Int): AppSettings {
        require(graceSeconds in APP_LOCK_GRACE_OPTIONS)
        return copy(appLockEnabled = enabled, appLockGraceSeconds = graceSeconds, appLockGeneration = appLockGeneration + 1)
    }

    fun cleared(): AppSettings = AppSettings(appLockGeneration = appLockGeneration + 1)

    companion object {
        const val DEFAULT_FILE_SIZE_LIMIT_BYTES: Long = 1024L * 1024L
        const val DEFAULT_APP_LOCK_GRACE_SECONDS: Int = 0
        val APP_LOCK_GRACE_OPTIONS = listOf(0, 60, 300)
    }
}

interface SettingsRepository {
    /** Emits the current settings on collection, then again after every change. */
    fun observe(): Flow<AppSettings>

    /** Like [observe], but never substitute unlocked defaults for an I/O failure. Wait for a real read. */
    fun observeForAppLock(): Flow<AppSettings> = observe()

    /** Stores both fields together. Unsupported stores must not silently accept a security change. */
    suspend fun setAppLock(enabled: Boolean, graceSeconds: Int) {
        throw IOException("App lock settings unavailable")
    }

    /**
     * Like [setAppLock], only if the policy and generation still match [expected] at write time. A delayed
     * authentication result or grace edit must not overwrite a concurrent change or a wipe.
     */
    suspend fun compareAndSetAppLock(expected: AppSettings, enabled: Boolean, graceSeconds: Int): Boolean {
        throw IOException("Conditional app lock settings unavailable")
    }

    suspend fun setLanguage(language: AppLanguage)

    suspend fun setTheme(theme: ThemePreference)

    suspend fun setFileSizeLimit(bytes: Long)

    /**
     * Records that the first-run guide was finished or skipped: [AppSettings.guideSeen] becomes
     * true and stays true, across restarts, until [deleteAllData]. Calling it again changes nothing.
     * Throws [java.io.IOException] if the value cannot be stored.
     */
    suspend fun markGuideSeen()

    /**
     * Records that the user confirmed the live preview notice: [AppSettings.previewNoticeAccepted]
     * becomes true and stays true, across restarts, until [deleteAllData]. Calling it again changes
     * nothing. Throws [java.io.IOException] if the value cannot be stored.
     */
    suspend fun acceptPreviewNotice()

    /**
     * Deletes everything the app stored: secrets ([SecretStore.deleteAll]), profiles, known hosts
     * and settings, which return to their defaults (so the first-run guide and the preview notice
     * show again). Throws [IOException] if any part fails ([SettingsClearedException] if the
     * preferences themselves were successfully cleared);
     * calling again finishes the job.
     */
    suspend fun deleteAllData()
}
