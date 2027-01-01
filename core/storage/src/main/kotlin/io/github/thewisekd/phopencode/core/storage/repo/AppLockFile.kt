package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Only a missing file means never configured. Empty, truncated and malformed files require a prompt. */
private object AppLockSerializer : Serializer<AppSettings> {
    override val defaultValue = AppSettings()

    override suspend fun readFrom(input: InputStream): AppSettings {
        val root = input.readJsonObject() ?: throw CorruptionException("Invalid app lock file")
        fun field(name: String) = (root[name] as? JsonPrimitive)?.takeUnless { it.isString }
        if (field("version")?.intOrNull != FILE_VERSION) throw CorruptionException("Invalid app lock version")
        return AppSettings(
            appLockEnabled = field("enabled")?.booleanOrNull ?: throw CorruptionException("Invalid app lock state"),
            appLockGraceSeconds = field("graceSeconds")?.intOrNull?.takeIf { it in AppSettings.APP_LOCK_GRACE_OPTIONS }
                ?: throw CorruptionException("Invalid app lock grace period"),
            appLockGeneration = field("generation")?.longOrNull?.takeIf { it > 0 }
                ?: throw CorruptionException("Invalid app lock generation"),
        )
    }

    override suspend fun writeTo(t: AppSettings, output: OutputStream) {
        output.writeJson(buildJsonObject {
            put("version", FILE_VERSION)
            put("enabled", t.appLockEnabled)
            put("graceSeconds", t.appLockGraceSeconds)
            put("generation", t.appLockGeneration)
        })
    }
}

/** Import the earlier combined preferences once. A persisted generation always takes precedence. */
private class ImportAppLock(private val preferences: DataStore<Preferences>) : DataMigration<AppSettings> {
    override suspend fun shouldMigrate(currentData: AppSettings) = currentData.appLockGeneration == 0L

    override suspend fun migrate(currentData: AppSettings): AppSettings {
        val values = preferences.data.first().asMap()
        val enabled = values[booleanPreferencesKey("app_lock_enabled")]
        val grace = values[intPreferencesKey("app_lock_grace_seconds")]
        if (enabled == null && grace == null) return currentData
        return currentData.withNewAppLock(
            enabled = enabled as? Boolean ?: true,
            graceSeconds = (grace as? Int)?.takeIf { it in AppSettings.APP_LOCK_GRACE_OPTIONS }
                ?: AppSettings.DEFAULT_APP_LOCK_GRACE_SECONDS,
        )
    }

    override suspend fun cleanUp() = Unit
}

internal fun appLockDataStore(
    scope: CoroutineScope,
    preferences: DataStore<Preferences>,
    produceFile: () -> File,
): DataStore<AppSettings> = DataStoreFactory.create(
    serializer = AppLockSerializer,
    corruptionHandler = ReplaceFileCorruptionHandler {
        AppSettings().withNewAppLock(true, AppSettings.DEFAULT_APP_LOCK_GRACE_SECONDS)
    },
    migrations = listOf(ImportAppLock(preferences)),
    scope = scope,
    produceFile = produceFile,
)
