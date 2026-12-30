package io.github.thewisekd.phopencode.feature.settings.ui

import io.github.thewisekd.phopencode.core.navigation.SettingsRoute
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionManager
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.remote.connection.OpencodeClientFactory
import io.github.thewisekd.phopencode.core.remote.connection.ServerResolver
import io.github.thewisekd.phopencode.core.remote.connection.ServerTools
import io.github.thewisekd.phopencode.core.ssh.api.SshConnector
import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.KnownHostsStore
import io.github.thewisekd.phopencode.core.storage_api.SecretStore
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.feature.settings.logic.contract.AppLockAuthentication
import io.github.thewisekd.phopencode.feature.settings.logic.contract.Disconnector
import io.github.thewisekd.phopencode.feature.settings.logic.contract.GuidePresenter
import io.github.thewisekd.phopencode.feature.settings.logic.contract.GuideState
import io.github.thewisekd.phopencode.feature.settings.logic.contract.LocaleApplier
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesError
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesIntent
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesPresenter
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesState
import io.github.thewisekd.phopencode.feature.settings.ui.prefs.AppCompatLocaleApplier
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** An implementation that fails every call; the idle manager below never makes one. */
private inline fun <reified T : Any> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("Not used: ${method.name}")
    } as T

/** A manager that is never told to connect, as the app's is before the user picks a server. */
private fun idleConnection(scope: CoroutineScope) = ConnectionManager(
    connector = unused<SshConnector>(),
    secrets = unused<SecretStore>(),
    knownHosts = unused<KnownHostsStore>(),
    servers = ServerResolver(unused<SecretStore>(), unused<ServerTools>()),
    clients = OpencodeClientFactory { _, _, _ -> error("Not used") },
    scope = scope,
)

/** Stored in memory; the module only passes it on. */
private class MemorySettings : SettingsRepository {
    private val settings = MutableStateFlow(AppSettings())

    override fun observe(): Flow<AppSettings> = settings

    override suspend fun setLanguage(language: AppLanguage) {
        settings.update { it.copy(language = language) }
    }

    override suspend fun setTheme(theme: ThemePreference) {
        settings.update { it.copy(theme = theme) }
    }

    override suspend fun compareAndSetAppLock(expected: AppSettings, enabled: Boolean, graceSeconds: Int): Boolean {
        settings.update {
            if (!it.sameAppLockAs(expected)) return false
            it.withNewAppLock(enabled, graceSeconds)
        }
        return true
    }

    override suspend fun setFileSizeLimit(bytes: Long) {
        settings.update { it.copy(fileSizeLimitBytes = bytes) }
    }

    override suspend fun markGuideSeen() {
        settings.update { it.copy(guideSeen = true) }
    }

    override suspend fun acceptPreviewNotice() {
        settings.update { it.copy(previewNoticeAccepted = true) }
    }

    override suspend fun deleteAllData() {
        settings.update { it.cleared() }
    }
}

/**
 * `settingsModule` builds the presenter from the parameters the graph passes, the destination's
 * route and scope, and binds the locale and the disconnect ports. The settings store and the
 * connection manager come from the app's core modules; here they are in memory and idle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class SettingsModuleTest {
    private val appScope = CoroutineScope(Job())
    private val screenScope = CoroutineScope(Job())
    private val connection = idleConnection(appScope)

    private fun koin(authentication: AppLockAuthentication? = null): Koin = startKoin {
        modules(
            settingsModule,
            module {
                single<SettingsRepository> { MemorySettings() }
                if (authentication != null) single<AppLockAuthentication> { authentication }
                single { connection }
            },
        )
    }.koin

    @After
    fun stop() {
        stopKoin()
        appScope.cancel()
        screenScope.cancel()
    }

    @Test
    fun `the preferences start loading, one presenter per destination`() = runTest {
        val koin = koin()
        // Keep the first read queued until the initial state has been checked.
        val first = koin.get<PreferencesPresenter> { parametersOf(SettingsRoute.Preferences, backgroundScope) }

        assertEquals(PreferencesState(), first.state.value)
        assertNotSame(first, koin.get<PreferencesPresenter> { parametersOf(SettingsRoute.Preferences, backgroundScope) })
    }

    @Test
    fun `the app supplies device authentication and a cancelled prompt leaves the lock on`() = runBlocking {
        val koin = koin(object : AppLockAuthentication {
            override fun canAuthenticate() = true
            override suspend fun authenticateToDisable(expected: AppSettings, write: suspend () -> Boolean) = false
        })
        val presenter = koin.get<PreferencesPresenter> { parametersOf(SettingsRoute.Preferences, screenScope) }
        withTimeout(5_000) {
            presenter.state.first { !it.loading }
            presenter.onIntent(PreferencesIntent.SetAppLock(true))
            presenter.state.first { it.appLockEnabled && !it.appLockBusy }
            presenter.onIntent(PreferencesIntent.SetAppLock(false))
            val result = presenter.state.first { !it.appLockBusy }
            assertEquals(true, result.appLockEnabled)
            assertEquals(PreferencesError.AuthenticationFailed, result.error)
        }
    }

    @Test
    fun `the guide starts on its first page, one presenter per destination`() {
        val koin = koin()
        val first = koin.get<GuidePresenter> { parametersOf(SettingsRoute.Guide, screenScope) }

        assertEquals(GuideState(), first.state.value)
        assertNotSame(first, koin.get<GuidePresenter> { parametersOf(SettingsRoute.Guide, screenScope) })
    }

    @Test
    fun `the language is applied through AppCompat, one for the app`() {
        val koin = koin()

        assertIs<AppCompatLocaleApplier>(koin.get<LocaleApplier>())
        assertSame(koin.get<LocaleApplier>(), koin.get<LocaleApplier>())
    }

    @Test
    fun `disconnecting ends the app's connection`() {
        val koin = koin()

        runBlocking { koin.get<Disconnector>().disconnect() }

        assertEquals(ConnectionState.Idle, connection.state.value)
    }
}
