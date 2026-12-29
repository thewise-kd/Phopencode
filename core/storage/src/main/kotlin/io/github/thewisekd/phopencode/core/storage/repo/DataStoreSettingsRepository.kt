package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SecretStore
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SettingsClearedException
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

private val LANGUAGE = stringPreferencesKey("language")
private val THEME = stringPreferencesKey("theme")
private val FILE_SIZE_LIMIT = longPreferencesKey("file_size_limit_bytes")
private val GUIDE_SEEN = booleanPreferencesKey("guide_seen")
private val PREVIEW_NOTICE_ACCEPTED = booleanPreferencesKey("preview_notice_accepted")
private val APP_LOCK_ENABLED = booleanPreferencesKey("app_lock_enabled")
private val APP_LOCK_GRACE = intPreferencesKey("app_lock_grace_seconds")

/** How long an observer waits before reading a settings file again that failed to read. */
private val READ_RETRY_DELAY = 1.seconds

/**
 * Settings read back from storage never crash: a missing value, an unknown name or a value of
 * another type is the default. Lookups go through [Preferences.asMap], because a typed lookup of a
 * value stored with another type throws.
 */
private fun Preferences.toSettings(): AppSettings {
    val values = asMap()
    return AppSettings(
        language = enumOrNull<AppLanguage>(values[LANGUAGE]) ?: AppLanguage.SYSTEM,
        theme = enumOrNull<ThemePreference>(values[THEME]) ?: ThemePreference.SYSTEM,
        fileSizeLimitBytes = values[FILE_SIZE_LIMIT] as? Long ?: AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES,
        guideSeen = values[GUIDE_SEEN] as? Boolean ?: false,
        previewNoticeAccepted = values[PREVIEW_NOTICE_ACCEPTED] as? Boolean ?: false,
        appLockEnabled = values[APP_LOCK_ENABLED] as? Boolean ?: false,
        appLockGraceSeconds = (values[APP_LOCK_GRACE] as? Int)?.takeIf { it in AppSettings.APP_LOCK_GRACE_OPTIONS }
            ?: AppSettings.DEFAULT_APP_LOCK_GRACE_SECONDS,
    )
}

private inline fun <reified E : Enum<E>> enumOrNull(stored: Any?): E? = enumValues<E>().firstOrNull { it.name == stored }

/**
 * [SettingsRepository] over a Preferences DataStore. [deleteAllData] also clears the other stores,
 * so it is given them.
 */
internal class DataStoreSettingsRepository(
    private val store: DataStore<Preferences>,
    private val secrets: SecretStore,
    private val profiles: DataStoreProfileRepository,
    private val knownHosts: DataStoreKnownHostsStore,
    private val keyIndex: DataStoreSshKeyIndex,
    private val recentFolders: DataStoreRecentFoldersStore,
) : SettingsRepository {
    /**
     * A settings file that cannot be read gives the defaults, so the app still starts, and is read
     * again after [READ_RETRY_DELAY], so the observer still gets later changes. Other errors and
     * cancellation end the flow.
     */
    override fun observe(): Flow<AppSettings> = readSettings(allowFallback = true)

    override fun observeForAppLock(): Flow<AppSettings> = readSettings(allowFallback = false)

    private fun readSettings(allowFallback: Boolean): Flow<AppSettings> = flow {
        // Only a first read needs fallback defaults. A transient failure must not replace a
        // language (or other preference) already known to this collector.
        var loaded = false
        emitAll(store.data.map { it.toSettings().also { loaded = true } }.retryWhen { cause, _ ->
            if (cause !is IOException) return@retryWhen false
            if (allowFallback && !loaded) emit(AppSettings())
            delay(READ_RETRY_DELAY)
            true
        })
    }.distinctUntilChanged()

    override suspend fun setLanguage(language: AppLanguage) {
        store.edit { it[LANGUAGE] = language.name }
    }

    override suspend fun setTheme(theme: ThemePreference) {
        store.edit { it[THEME] = theme.name }
    }

    override suspend fun setAppLock(enabled: Boolean, graceSeconds: Int) {
        writeAppLock(null, enabled, graceSeconds)
    }

    override suspend fun compareAndSetAppLock(expected: AppSettings, enabled: Boolean, graceSeconds: Int): Boolean =
        writeAppLock(expected, enabled, graceSeconds)

    private suspend fun writeAppLock(expected: AppSettings?, enabled: Boolean, graceSeconds: Int): Boolean {
        require(graceSeconds in AppSettings.APP_LOCK_GRACE_OPTIONS)
        var changed = false
        store.edit {
            if (expected != null && !it.toSettings().sameAppLockAs(expected)) return@edit
            it[APP_LOCK_ENABLED] = enabled
            it[APP_LOCK_GRACE] = graceSeconds
            changed = true
        }
        return changed
    }

    override suspend fun setFileSizeLimit(bytes: Long) {
        store.edit { it[FILE_SIZE_LIMIT] = bytes }
    }

    override suspend fun markGuideSeen() {
        store.edit { it[GUIDE_SEEN] = true }
    }

    override suspend fun acceptPreviewNotice() {
        store.edit { it[PREVIEW_NOTICE_ACCEPTED] = true }
    }

    /**
     * Tries every part even when one fails, so a retry has less left to do, then throws the first
     * failure. A failure that is not an [IOException] is wrapped in one, as the contract promises.
     */
    override suspend fun deleteAllData() {
        var settingsCleared = false
        val parts: List<suspend () -> Unit> = listOf(
            { secrets.deleteAll() },
            { profiles.clear() },
            { knownHosts.clear() },
            { keyIndex.clear() },
            { recentFolders.clear() },
            {
                store.edit { it.clear() }
                settingsCleared = true
            },
        )
        var failure: Exception? = null
        for (part in parts) {
            try {
                part()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure?.addSuppressed(e) ?: run { failure = e }
            }
        }
        failure?.let {
            val error = it as? IOException ?: IOException("Could not delete all data", it)
            throw if (settingsCleared) SettingsClearedException(error) else error
        }
    }
}

/** Opens the settings file. A corrupt file is replaced by the defaults. */
internal fun settingsDataStore(scope: CoroutineScope, produceFile: () -> File): DataStore<Preferences> =
    PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        scope = scope,
        produceFile = produceFile,
    )
