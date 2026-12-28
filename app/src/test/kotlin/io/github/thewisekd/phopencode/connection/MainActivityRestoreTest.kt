package io.github.thewisekd.phopencode.connection

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.MainActivity
import io.github.thewisekd.phopencode.StopKoinRule
import io.github.thewisekd.phopencode.ThemeSettingsFake
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.core.navigation.DeepLinks
import io.github.thewisekd.phopencode.core.navigation.NotifyRoute
import io.github.thewisekd.phopencode.core.navigation.SettingsRoute
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionError
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.core.ssh.api.HostKey
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.navigation.GuideReset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The restore of a connection by [MainActivity] (P15.16), on a fake manager. Each test is a new
 * process: Robolectric makes a new application, and with it a new Koin graph. A recreation from a
 * saved state that the test builds stands for one after Android ended the process. The levels of
 * `MainActivityTest`: on the Pi only level 26 runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class MainActivityRestoreTest {
    @get:Rule(order = 0)
    val koin = StopKoinRule()

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var manager = FakeRestoreManager()
    private val profiles = FakeProfiles(RESTORE_PROFILE)
    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    @Before
    fun fakes() {
        loadKoinModules(module { single<SettingsRepository> { ThemeSettingsFake(AppSettings(guideSeen = true)) } })
        loadProcess()
    }

    /**
     * What a process holds: a new manager, idle, and a new restore on the app's real record of a
     * disconnect in the no-backup directory, which outlives the process.
     */
    private fun loadProcess() {
        val now = FakeRestoreManager().also { manager = it }
        val context = ApplicationProvider.getApplicationContext<Context>()
        loadKoinModules(
            module {
                single {
                    RestoreConnection(
                        now.state,
                        now::connect,
                        now::disconnect,
                        profiles,
                        FileDisconnectRecord(context.noBackupFilesDir),
                        scope,
                    )
                }
            },
        )
    }

    /** Stops the activity and returns the state it saved, as Android does before it ends the process. */
    private fun stop(controller: ActivityController<MainActivity>): Bundle {
        controller.pause()
        val saved = saveState(controller)
        controller.stop()
        idle()
        return saved
    }

    /** Android ends the process: the activity is gone, and the next one starts in a new process. */
    private fun endProcess(controller: ActivityController<MainActivity>) {
        controller.destroy()
        controllers.remove(controller)
        idle()
        loadProcess()
    }

    @After
    fun end() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        scope.cancel()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The activity, created from [saved] as after the end of the process when it is not null. */
    private fun create(saved: Bundle?): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java).also(controllers::add)
            .let { if (saved == null) it.setup() else it.setup(saved) }
            .also { idle() }

    private fun savedWith(profile: String): Bundle = Bundle().apply { putString(RestoreConnection.SAVED_PROFILE_KEY, profile) }

    private fun saveState(controller: ActivityController<MainActivity>): Bundle =
        Bundle().also { controller.saveInstanceState(it) }

    private val ActivityController<MainActivity>.nav: NavHostController
        get() = assertNotNull(get().navController)

    private fun tapPending() = Intent(Intent.ACTION_VIEW, Uri.parse(DeepLinks.PENDING))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun tapBeforeMount(saved: Bundle?): ActivityController<MainActivity> {
        val controller = Robolectric.buildActivity(MainActivity::class.java).also(controllers::add)
        controller.create(saved).start()
        if (saved != null) controller.restoreInstanceState(saved)
        controller.postCreate(saved)
        assertNull(controller.get().navController)
        controller.newIntent(tapPending()).resume().visible()
        idle()
        return controller
    }

    @Test
    fun `the first tap on a recovery guide survives process death and is consumed once`() {
        val controller = create(null)
        GlobalContext.get().get<GuideReset>().pending.value = true
        idle()
        controller.newIntent(tapPending())
        idle()
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute<SettingsRoute.Guide>())
        val saved = stop(controller)
        endProcess(controller)
        checkGuideThenPending(create(saved))
    }

    @Test
    fun `a tap before mounting the restored recovery guide waits for its dismissal`() {
        val controller = create(null)
        GlobalContext.get().get<GuideReset>().pending.value = true
        idle()
        val saved = stop(controller)
        endProcess(controller)
        checkGuideThenPending(tapBeforeMount(saved))
    }

    private fun checkGuideThenPending(controller: ActivityController<MainActivity>) {
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute<SettingsRoute.Guide>())
        controller.nav.popBackStack()
        idle()
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute<NotifyRoute.Pending>())
        controller.nav.popBackStack()
        idle()
        assertServerListAlone(controller)
    }

    @Test
    fun `a tap before mount opens over restored Keys`() {
        val controller = create(null)
        controller.nav.navigate(ConnectRoute.Keys)
        idle()
        val saved = stop(controller)
        endProcess(controller)
        val restored = tapBeforeMount(saved)
        assertTrue(assertNotNull(restored.nav.currentDestination).hasRoute<NotifyRoute.Pending>())
        assertTrue(assertNotNull(restored.nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.Keys>())
    }

    @Test
    fun `a tap before initial mount opens Pending once without restarting the task`() {
        val controller = tapBeforeMount(null)
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute<NotifyRoute.Pending>())
        controller.nav.popBackStack()
        idle()
        assertServerListAlone(controller)
    }

    @Test
    fun `a recreation after the process ended connects the saved profile once`() {
        create(savedWith(RESTORE_PROFILE.id.value))

        assertEquals(listOf(RESTORE_PROFILE), manager.connects)
    }

    @Test
    fun `a disconnect after the activity stopped, then the end of the process, connects nothing and shows the server list`() {
        val controller = create(null)
        manager.state.value = connectedTo(RESTORE_PROFILE)
        idle()
        // A screen above the server list, which the saved state brings back.
        controller.nav.navigate(SettingsRoute.Guide)
        idle()
        val saved = stop(controller)
        assertEquals(RESTORE_PROFILE.id.value, saved.getString(RestoreConnection.SAVED_PROFILE_KEY))

        // The notification's Disconnect, with the activity stopped and its state already saved.
        runBlocking { manager.disconnect() }
        idle()
        endProcess(controller)
        val restored = create(saved)

        assertTrue(manager.connects.isEmpty())
        assertServerListAlone(restored)
        assertNull(saveState(restored).getString(RestoreConnection.SAVED_PROFILE_KEY))
    }

    @Test
    fun `a connection that stood, then the end of the process without a disconnect, restores once`() {
        val controller = create(null)
        manager.state.value = connectedTo(RESTORE_PROFILE)
        idle()
        val saved = stop(controller)

        endProcess(controller)
        create(saved)

        assertEquals(listOf(RESTORE_PROFILE), manager.connects)
    }

    @Test
    fun `a rotation connects nothing`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            idle()
            manager.state.value = connectedTo(RESTORE_PROFILE)
            idle()
            manager.state.value = ConnectionState.Idle
            idle()

            scenario.recreate()
            idle()

            assertTrue(manager.connects.isEmpty())
        }
    }

    @Test
    fun `a restored process connects once, and not again after a rotation`() {
        val controller = create(savedWith(RESTORE_PROFILE.id.value))
        manager.state.value = ConnectionState.Error(ConnectionError.Unreachable)
        idle()
        manager.state.value = ConnectionState.Idle
        idle()

        controller.recreate()
        idle()

        assertEquals(1, manager.connects.size)
    }

    @Test
    fun `the saved state holds the profile ID of the last connection that stood, and nothing about the server`() {
        val controller = create(null)
        assertNull(saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))

        manager.state.value = connectedTo(RESTORE_PROFILE)
        idle()
        manager.state.value = ConnectionState.Reconnecting(attempt = 1, retryIn = kotlin.time.Duration.ZERO, cause = ConnectionError.Disconnected)
        idle()

        val saved = saveState(controller)
        assertEquals(RESTORE_PROFILE.id.value, saved.getString(RestoreConnection.SAVED_PROFILE_KEY))
        val text = saved.deepText()
        assertTrue(RESTORE_HOST !in text && RESTORE_USER !in text, "saved state: $text")
    }

    @Test
    fun `a disconnect forgets the saved profile`() {
        val controller = create(null)
        manager.state.value = connectedTo(RESTORE_PROFILE)
        idle()

        manager.state.value = ConnectionState.Idle
        idle()

        assertNull(saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))
    }

    @Test
    fun `a missing profile takes the user back to the server list alone`() {
        val controller = create(savedWith("gone-profile"))

        assertTrue(manager.connects.isEmpty())
        assertServerListAlone(controller)
        assertNull(saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))
    }

    @Test
    fun `a restore that fails takes the user back to the server list with the back stack cleared`() {
        val controller = create(savedWith(RESTORE_PROFILE.id.value))
        controller.nav.navigate(SettingsRoute.Guide)
        idle()
        assertEquals(2, controller.nav.stack().size)

        manager.state.value = ConnectionState.Error(ConnectionError.AuthenticationFailed)
        idle()

        assertServerListAlone(controller)
        assertNull(saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))
        assertEquals(0, manager.disconnects)
    }

    @Test
    fun `a restore that stops on a host key approval ends it and takes the user back to the server list`() {
        val controller = create(savedWith(RESTORE_PROFILE.id.value))
        controller.nav.navigate(SettingsRoute.Guide)
        idle()

        manager.state.value = ConnectionState.HostApproval(
            HostKey("ssh-ed25519", ByteArray(32) { it.toByte() }),
            server = connectedTo(RESTORE_PROFILE).server,
        )
        idle()

        assertEquals(1, manager.disconnects)
        assertEquals(ConnectionState.Idle, manager.state.value)
        assertServerListAlone(controller)
        assertNull(saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))
    }

    @Test
    fun `during a restore, a connect the user starts from the connect screen is never ended or left`() {
        val controller = create(savedWith(RESTORE_PROFILE.id.value))
        assertEquals(listOf(RESTORE_PROFILE), manager.connects)

        controller.nav.navigate(ConnectRoute.Progress(serverId = OTHER_RESTORE_PROFILE.id.value))
        idle()
        // What that screen's connect shows on the app's manager.
        manager.state.value = ConnectionState.HostApproval(
            HostKey("ssh-ed25519", ByteArray(32) { it.toByte() }),
            server = connectedTo(OTHER_RESTORE_PROFILE).server,
        )
        idle()

        assertEquals(0, manager.disconnects)
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute(ConnectRoute.Progress::class))
        assertEquals(RestoreConnection.Phase.None, controller.get().restorePhase())

        manager.state.value = ConnectionState.Error(ConnectionError.AuthenticationFailed)
        idle()
        assertEquals(0, manager.disconnects)
        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute(ConnectRoute.Progress::class))
    }

    private fun MainActivity.restorePhase(): RestoreConnection.Phase =
        org.koin.core.context.GlobalContext.get().get<RestoreConnection>().phase.value

    @Test
    fun `a restore that stands keeps the screen shown`() {
        val controller = create(savedWith(RESTORE_PROFILE.id.value))
        controller.nav.navigate(SettingsRoute.Guide)
        idle()

        manager.state.value = connectedTo(RESTORE_PROFILE)
        idle()

        assertTrue(assertNotNull(controller.nav.currentDestination).hasRoute(SettingsRoute.Guide::class))
        assertEquals(RESTORE_PROFILE.id.value, saveState(controller).getString(RestoreConnection.SAVED_PROFILE_KEY))
    }

    private fun assertServerListAlone(controller: ActivityController<MainActivity>) {
        val nav = controller.nav
        assertTrue(assertNotNull(nav.currentDestination).hasRoute(ConnectRoute.ServerList::class), "on ${nav.currentDestination}")
        assertEquals(1, nav.stack().size, "back stack: ${nav.stack()}")
    }

    private fun NavHostController.stack(): List<String?> =
        currentBackStack.value.map { it.destination }.filter { it.parent != null }.map { it.route }

    /** Every string and key in the bundle, nested bundles included. */
    private fun Bundle.deepText(): String = buildString {
        keySet().forEach { key ->
            append(key).append('=')
            @Suppress("DEPRECATION")
            when (val value = get(key)) {
                is Bundle -> append(value.deepText())
                else -> append(value.toString())
            }
            append(';')
        }
    }
}
