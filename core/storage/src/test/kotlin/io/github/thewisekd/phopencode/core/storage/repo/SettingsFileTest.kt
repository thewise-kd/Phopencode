package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.cash.turbine.test
import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SettingsClearedException
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.core.testing.storage.FakeSecretStore
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How the settings file reads back. Settings read from storage never crash: odd values are defaults. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class SettingsFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val stores by lazy { TestStores(folder.root) }

    @After
    fun close() {
        stores.close()
    }

    private fun repository(
        opened: TestStores.Opened<Preferences>,
        policy: DataStore<AppSettings> = stores.policy(opened),
    ): SettingsRepository =
        DataStoreSettingsRepository(
            opened.store,
            policy,
            FakeSecretStore(),
            DataStoreProfileRepository(stores.profiles().store),
            DataStoreKnownHostsStore(stores.knownHosts().store),
            DataStoreSshKeyIndex(stores.keyIndex().store),
            DataStoreRecentFoldersStore(stores.recentFolders().store),
        )

    @Test
    fun `settings survive reopening the file`() = runTest {
        val first = stores.settings()
        repository(first).apply {
            setLanguage(AppLanguage.TURKISH)
            setTheme(ThemePreference.DARK)
            setFileSizeLimit(42)
        }

        val reopened = repository(stores.reopen(first) { stores.settings(it) })

        assertEquals(AppSettings(AppLanguage.TURKISH, ThemePreference.DARK, 42), reopened.observe().first())
    }

    @Test
    fun `the first-run flags survive reopening the file`() = runTest {
        val first = stores.settings()
        repository(first).apply {
            setTheme(ThemePreference.DARK)
            markGuideSeen()
            acceptPreviewNotice()
        }

        val reopened = repository(stores.reopen(first) { stores.settings(it) })

        assertEquals(
            AppSettings(theme = ThemePreference.DARK, guideSeen = true, previewNoticeAccepted = true),
            reopened.observe().first(),
        )
    }

    @Test
    fun `each first-run flag survives reopening the file on its own`() = runTest {
        val first = stores.settings()
        repository(first).markGuideSeen()
        val second = stores.reopen(first) { stores.settings(it) }
        val reopened = repository(second)
        assertEquals(AppSettings(guideSeen = true), reopened.observe().first())

        reopened.apply {
            deleteAllData()
            acceptPreviewNotice()
        }
        val third = stores.reopen(second) { stores.settings(it) }
        assertEquals(AppSettings(previewNoticeAccepted = true, appLockGeneration = 1), repository(third).observe().first())
    }

    @Test
    fun `a settings file written before the first-run flags reads them as false`() = runTest {
        val opened = stores.settings()
        opened.store.edit {
            it[stringPreferencesKey("language")] = AppLanguage.TURKISH.name
            it[stringPreferencesKey("theme")] = ThemePreference.DARK.name
            it[longPreferencesKey("file_size_limit_bytes")] = 42
        }

        val reopened = repository(stores.reopen(opened) { stores.settings(it) })

        assertEquals(
            AppSettings(AppLanguage.TURKISH, ThemePreference.DARK, 42, guideSeen = false, previewNoticeAccepted = false),
            reopened.observe().first(),
        )
    }

    @Test
    fun `first-run flags of the wrong type read as false`() = runTest {
        val opened = stores.settings()
        opened.store.edit {
            it[stringPreferencesKey("guide_seen")] = "true"
            it[longPreferencesKey("preview_notice_accepted")] = 1
        }

        assertEquals(AppSettings(), repository(opened).observe().first())
    }

    @Test
    fun `deleteAllData resets the stored first-run flags, also after reopening`() = runTest {
        val first = stores.settings()
        repository(first).apply {
            markGuideSeen()
            acceptPreviewNotice()
            deleteAllData()
        }

        val reopened = repository(stores.reopen(first) { stores.settings(it) })

        assertEquals(AppSettings(appLockGeneration = 1), reopened.observe().first())
    }

    @Test
    fun `unknown names and values of the wrong type read as defaults`() = runTest {
        val opened = stores.settings()
        opened.store.edit {
            it[stringPreferencesKey("language")] = "KLINGON"
            it[stringPreferencesKey("theme")] = "sepia"
            it[stringPreferencesKey("file_size_limit_bytes")] = "huge"
        }

        assertEquals(AppSettings(), repository(opened).observe().first())
    }

    @Test
    fun `a file that is not a settings file reads as defaults and can be written again`() = runTest {
        val file = stores.newFile(TestStores.SETTINGS)
        file.writeText("not a preferences file")
        val repository = repository(stores.settings(file))

        assertEquals(AppSettings(), repository.observe().first())
        repository.setTheme(ThemePreference.LIGHT)
        assertEquals(ThemePreference.LIGHT, repository.observe().first().theme)
    }

    @Test
    fun `a malformed lock toggle is not imported as unlocked`() = runTest {
        val opened = stores.settings()
        opened.store.edit { it[stringPreferencesKey("app_lock_enabled")] = "wrong type" }
        val policy = repository(opened).observeForAppLock().first()
        assertTrue(policy.appLockEnabled)
        assertEquals(0, policy.appLockGraceSeconds)
    }

    @Test
    fun `a policy read failure never emits unlocked defaults to the lock observer`() = runTest {
        val opened = stores.settings()
        val policy = SwitchableDataStore(stores.policy(opened))
        val repository = DataStoreSettingsRepository(
            opened.store, policy, FakeSecretStore(),
            DataStoreProfileRepository(stores.profiles().store),
            DataStoreKnownHostsStore(stores.knownHosts().store),
            DataStoreSshKeyIndex(stores.keyIndex().store),
            DataStoreRecentFoldersStore(stores.recentFolders().store),
        )
        repository.setAppLock(true, 60)
        policy.readFailures.set(1)
        assertTrue(repository.observeForAppLock().first().appLockEnabled)
        assertEquals(2, policy.reads.get())
    }

    @Test
    fun `after a failed read an observer gets defaults, then later changes`() = runTest {
        val opened = stores.settings()
        val repository = repository(opened)
        opened.store.readFailures.set(1)

        repository.observe().test {
            assertEquals(AppSettings(), awaitItem())
            repository.setTheme(ThemePreference.DARK)
            assertEquals(ThemePreference.DARK, awaitItem().theme)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a file that never reads is retried slowly, not in a busy loop`() = runTest {
        val opened = stores.settings()
        opened.store.readFailures.set(Int.MAX_VALUE)
        val seen = mutableListOf<AppSettings>()
        backgroundScope.launch { repository(opened).observe().toList(seen) }

        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(listOf(AppSettings()), seen)
        assertTrue(opened.store.reads.get() in 2..12, "reads in 10 seconds: ${opened.store.reads.get()}")
    }

    @Test
    fun `an error that is not IOException reaches the observer`() = runTest {
        val opened = stores.settings()
        val failing = object : DataStore<Preferences> by opened.store {
            override val data: Flow<Preferences> = flow { throw IllegalStateException("bug") }
        }
        val repository = DataStoreSettingsRepository(
            failing,
            stores.policy(opened),
            FakeSecretStore(),
            DataStoreProfileRepository(stores.profiles().store),
            DataStoreKnownHostsStore(stores.knownHosts().store),
            DataStoreSshKeyIndex(stores.keyIndex().store),
            DataStoreRecentFoldersStore(stores.recentFolders().store),
        )

        assertFailsWith<IllegalStateException> { repository.observe().first() }
    }

    @Test
    fun `existing and new observers wait for the policy reset before publishing a wipe`() = runTest {
        val opened = stores.settings()
        val policy = stores.policy(opened)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gated = object : DataStore<AppSettings> by policy {
            override suspend fun updateData(transform: suspend (t: AppSettings) -> AppSettings): AppSettings {
                entered.complete(Unit)
                release.await()
                return policy.updateData(transform)
            }
        }
        val locked = policy.updateData { it.withNewAppLock(true, 60) }
        val repository = repository(opened, gated)
        repository.setTheme(ThemePreference.DARK)
        repository.observe().test {
            assertEquals(locked.copy(theme = ThemePreference.DARK), awaitItem())
            val wipe = async { repository.deleteAllData() }
            entered.await()
            val newObserver = async { repository.observeForAppLock().first() }
            runCurrent()
            try {
                expectNoEvents()
                assertFalse(newObserver.isCompleted)
            } finally {
                release.complete(Unit)
            }
            wipe.await()
            assertEquals(locked.cleared(), awaitItem())
            assertEquals(locked.cleared(), newObserver.await())
        }
    }

    @Test
    fun `a failed policy reset reports only preferences cleared and resumes observation`() = runTest {
        val opened = stores.settings()
        val policy = SwitchableDataStore(stores.policy(opened))
        val repository = repository(opened, policy)
        repository.setAppLock(true, 60)
        repository.setTheme(ThemePreference.DARK)
        repository.observeForAppLock().test {
            val locked = awaitItem()
            policy.failing = true
            val partial = assertFailsWith<SettingsClearedException> { repository.deleteAllData() }
            assertFalse(partial.appLockCleared)
            assertEquals(locked.copy(theme = ThemePreference.SYSTEM), awaitItem())
            policy.failing = false
            assertTrue(repository.compareAndSetAppLock(locked, true, 300))
            assertEquals(300, awaitItem().appLockGraceSeconds)
        }
    }

    @Test
    fun `only a confirmed settings clear reports partial wipe with preferences erased`() = runTest {
        val opened = stores.settings()
        val secrets = FakeSecretStore().apply { unavailable = true }
        val repository = DataStoreSettingsRepository(
            opened.store, stores.policy(opened), secrets,
            DataStoreProfileRepository(stores.profiles().store),
            DataStoreKnownHostsStore(stores.knownHosts().store),
            DataStoreSshKeyIndex(stores.keyIndex().store),
            DataStoreRecentFoldersStore(stores.recentFolders().store),
        )
        repository.setLanguage(AppLanguage.TURKISH)
        opened.store.failing = true
        assertTrue(assertFailsWith<IOException> { repository.deleteAllData() } !is SettingsClearedException)
        assertEquals(AppLanguage.TURKISH, repository.observe().first().language)
        opened.store.failing = false
        assertTrue(assertFailsWith<SettingsClearedException> { repository.deleteAllData() }.appLockCleared)
        assertEquals(AppSettings(appLockGeneration = 1), repository.observe().first())
    }

    @Test
    fun `a failing write throws IOException`() = runTest {
        val opened = stores.settings()
        opened.store.failing = true

        assertFailsWith<IOException> { repository(opened).setTheme(ThemePreference.DARK) }
    }
}
