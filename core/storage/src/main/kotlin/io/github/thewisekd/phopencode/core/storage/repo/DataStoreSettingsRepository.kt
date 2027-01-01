package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val LANGUAGE = stringPreferencesKey("language")
private val THEME = stringPreferencesKey("theme")
private val FILE_SIZE_LIMIT = longPreferencesKey("file_size_limit_bytes")
private val GUIDE_SEEN = booleanPreferencesKey("guide_seen")
private val PREVIEW_NOTICE_ACCEPTED = booleanPreferencesKey("preview_notice_accepted")

/** How long an observer waits before reading a settings file again that failed to read. */
private val READ_RETRY_DELAY = 1.seconds

/**
 * Settings read back from storage never crash: a missing value, an unknown name or a value of
 * another type is the default. Lookups go through [Preferences.asMap], because a typed lookup of a
 * value stored with another type throws.
 */
private fun Preferences.toSettings(policy: AppSettings): AppSettings {
    val values = asMap()
    return policy.copy(
        language = enumOrNull<AppLanguage>(values[LANGUAGE]) ?: AppLanguage.SYSTEM,
        theme = enumOrNull<ThemePreference>(values[THEME]) ?: ThemePreference.SYSTEM,
        fileSizeLimitBytes = values[FILE_SIZE_LIMIT] as? Long ?: AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES,
        guideSeen = values[GUIDE_SEEN] as? Boolean ?: false,
        previewNoticeAccepted = values[PREVIEW_NOTICE_ACCEPTED] as? Boolean ?: false,
    )
}

private inline fun <reified E : Enum<E>> enumOrNull(stored: Any?): E? = enumValues<E>().firstOrNull { it.name == stored }

/**
 * [SettingsRepository] over a Preferences DataStore. [deleteAllData] also clears the other stores,
 * so it is given them.
 */
internal class DataStoreSettingsRepository(
    private val store: DataStore<Preferences>,
    private val policy: DataStore<AppSettings>,
    private val secrets: SecretStore,
    private val profiles: DataStoreProfileRepository,
    private val knownHosts: DataStoreKnownHostsStore,
    private val keyIndex: DataStoreSshKeyIndex,
    private val recentFolders: DataStoreRecentFoldersStore,
) : SettingsRepository {
    private val resetMutex = Mutex()

    // Null pauses publication across the two writes. Always restart both subscriptions with a
    // fresh token, even when a slow collector misses the pause or the second write failed.
    private val readEpoch = MutableStateFlow<Any?>(Any())

    /**
     * A settings file that cannot be read gives the defaults, so the app still starts, and is read
     * again after [READ_RETRY_DELAY], so the observer still gets later changes. Other errors and
     * cancellation end the flow.
     */
    override fun observe(): Flow<AppSettings> = readSettings(allowFallback = true)

    override fun observeForAppLock(): Flow<AppSettings> = readSettings(allowFallback = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun readSettings(allowFallback: Boolean): Flow<AppSettings> = flow {
        // Only a first read needs fallback defaults. A transient failure must not replace a
        // language (or other preference) already known to this collector.
        var loaded = false
        emitAll(readEpoch.flatMapLatest { epoch ->
            if (epoch == null) return@flatMapLatest emptyFlow()
            store.data.combine(policy.data) { preferences, lock -> preferences.toSettings(lock) }
                // The old subscriptions may still be running until flatMapLatest gets scheduled.
                .filter { readEpoch.value === epoch }
        }.onEach { loaded = true }.retryWhen { cause, _ ->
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
        policy.updateData {
            if (expected != null && !it.sameAppLockAs(expected)) return@updateData it
            changed = true
            it.withNewAppLock(enabled, graceSeconds)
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
        var appLockCleared = false
        val parts: List<suspend () -> Unit> = listOf(
            { secrets.deleteAll() },
            { profiles.clear() },
            { knownHosts.clear() },
            { keyIndex.clear() },
            { recentFolders.clear() },
            {
                resetMutex.withLock {
                    readEpoch.value = null
                    try {
                        store.edit { it.clear() }
                        settingsCleared = true
                        policy.updateData { it.cleared() }
                        appLockCleared = true
                    } finally {
                        readEpoch.value = Any()
                    }
                }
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
            throw if (settingsCleared) SettingsClearedException(error, appLockCleared) else error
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
