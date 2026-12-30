package io.github.thewisekd.phopencode.core.storage.repo

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.core.model.SecretRef
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.model.SshAuth
import io.github.thewisekd.phopencode.core.storage_api.HostEndpoint
import io.github.thewisekd.phopencode.core.storage_api.HostKeyFingerprint
import io.github.thewisekd.phopencode.core.storage_api.SecretReadResult
import io.github.thewisekd.phopencode.core.storage_api.SecretValue
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SshKeyEntry
import io.github.thewisekd.phopencode.core.storage_api.SshKeyId
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.core.testing.storage.FakeSecretStore
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app's entry point: one set of repositories over the app's private files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class StorageRepositoriesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private suspend fun withSettings(block: suspend SettingsRepository.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            StorageRepositories(context, FakeSecretStore(), scope).settings.block()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `existing lock preferences survive migration and do not undo a later disable`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            settingsDataStore(scope) { File(context.filesDir, "datastore/settings.preferences_pb") }.edit {
                it[booleanPreferencesKey("app_lock_enabled")] = true
                it[intPreferencesKey("app_lock_grace_seconds")] = 60
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        withSettings {
            val policy = observeForAppLock().first()
            assertTrue(policy.appLockEnabled)
            assertEquals(60, policy.appLockGraceSeconds)
            assertTrue(compareAndSetAppLock(policy, false, 60))
        }
        withSettings { assertFalse(observeForAppLock().first().appLockEnabled) }
    }

    @Test
    fun `a corrupt preferences file cannot switch off a lock on cold start`() = runTest {
        withSettings {
            setTheme(ThemePreference.DARK)
            setAppLock(true, 60)
        }
        File(context.filesDir, "datastore/settings.preferences_pb").writeText("not a preferences file")
        withSettings {
            val policy = observeForAppLock().first()
            assertTrue(policy.appLockEnabled)
            assertEquals(60, policy.appLockGraceSeconds)
            assertEquals(ThemePreference.SYSTEM, policy.theme)
        }
    }

    @Test
    fun `corrupt ordinary preferences do not lock out a user who never enabled authentication`() = runTest {
        withSettings { setTheme(ThemePreference.DARK) }
        File(context.filesDir, "datastore/settings.preferences_pb").writeText("not a preferences file")
        withSettings { assertFalse(observeForAppLock().first().appLockEnabled) }
    }

    @Test
    fun `a truncated policy fails closed even after recovery and another restart`() = runTest {
        withSettings { setAppLock(true, 300) }
        File(context.filesDir, "datastore/app_lock.json").writeText("")
        repeat(2) {
            withSettings {
                val policy = observeForAppLock().first()
                assertTrue(policy.appLockEnabled)
                assertEquals(0, policy.appLockGraceSeconds)
            }
        }
    }

    @Test
    fun `the repositories keep their files in the app's private DataStore folder and share deleteAllData`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secrets = FakeSecretStore()
        val repositories = StorageRepositories(context, secrets, scope)
        try {
            SecretValue.ofText("value").use { secrets.put(SecretRef("ref"), it) }
            repositories.profiles.save(
                ServerProfile(ServerProfileId("a"), "Home", "server.invalid", username = "user", auth = SshAuth.Password(SecretRef("ref"))),
            )
            repositories.knownHosts.approve(HostEndpoint("server.invalid", 22), HostKeyFingerprint("SHA256:abc"))
            repositories.keyIndex.save(
                SshKeyEntry(SshKeyId("k"), "Laptop", "ssh-ed25519", "SHA256:abc", "ssh-ed25519 AAAA", SecretRef("ref-key")),
            )
            repositories.recentFolders.add(ServerProfileId("a"), "/srv/project")
            repositories.settings.setTheme(ThemePreference.DARK)

            val folder = File(context.filesDir, "datastore")
            assertEquals(
                setOf("profiles.json", "known_hosts.json", "ssh_keys.json", "recent_folders.json", "settings.preferences_pb"),
                folder.list().orEmpty().toSet(),
            )
            assertTrue("ref" in File(folder, "profiles.json").readText())

            repositories.settings.deleteAllData()

            assertEquals(SecretReadResult.NotFound, secrets.read(SecretRef("ref")))
            assertEquals(emptyList(), repositories.profiles.list())
            assertEquals(null, repositories.knownHosts.approved(HostEndpoint("server.invalid", 22)))
            assertEquals(emptyList(), repositories.keyIndex.list())
            assertEquals(emptyList(), repositories.recentFolders.list(ServerProfileId("a")))
            assertEquals(ThemePreference.SYSTEM, repositories.settings.observe().first().theme)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
