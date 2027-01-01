package io.github.thewisekd.phopencode

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.core.view.WindowCompat
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.core.navigation.DeepLinks
import io.github.thewisekd.phopencode.core.navigation.NotifyRoute
import io.github.thewisekd.phopencode.core.navigation.SettingsRoute
import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.di.WipingSettingsRepository
import io.github.thewisekd.phopencode.navigation.GuideReset
import io.github.thewisekd.phopencode.navigation.placeholderTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivity
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The lowest level the app supports and the highest level Robolectric 4.17 can run:
 * the manifest's target of 37 is newer, so the level cannot be left to its default.
 * Level 36 needs Robolectric's native runtime, which has no arm64 Linux build: on the
 * Pi only level 26 passes, and x86-64 CI runs both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class MainActivityTest {
    @get:Rule(order = 0)
    val koin = StopKoinRule()

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Settings in memory, with the usage guide [seen] or not, in place of the app's store. */
    private fun storeGuide(seen: Boolean): ThemeSettingsFake {
        val settings = ThemeSettingsFake(AppSettings(guideSeen = seen))
        loadKoinModules(module { single<SettingsRepository> { settings } })
        return settings
    }

    @Test
    fun `the launcher opens the server list`() {
        storeGuide(seen = true)
        val launcher = assertNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        ActivityScenario.launch<MainActivity>(launcher).use { scenario ->
            scenario.onActivity { assertIs<MainActivity>(it) }
            compose.onNodeWithTag(placeholderTag(ConnectRoute.ServerList)).assertIsDisplayed()
        }
    }

    @Test
    fun `the application starts Koin with its context`() {
        val application = assertIs<PhopencodeApplication>(context)

        assertSame(application, GlobalContext.get().get<Application>())
    }

    @Test
    fun `the merged manifest declares API 26 as the minimum`() {
        assertEquals(26, context.applicationInfo.minSdkVersion)
    }

    @Test
    @Suppress("DEPRECATION") // The manifest's adjustResize flag is needed for insets on pre-R too.
    fun `the edge to edge window delivers IME insets instead of panning on first focus`() {
        storeGuide(seen = true)
        launch { scenario ->
            scenario.onActivity { activity ->
                val mode = activity.window.attributes.softInputMode
                assertEquals(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                    mode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
                )
            }
        }
    }

    private fun storeTheme(theme: ThemePreference): ThemeSettingsFake {
        val settings = ThemeSettingsFake.storing(theme)
        loadKoinModules(module { single<SettingsRepository> { settings } })
        return settings
    }

    /** Light status bar icons mean a light theme behind them, dark icons a dark one. */
    private fun MainActivity.lightBars(): Pair<Boolean, Boolean> {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        return controller.isAppearanceLightStatusBars to controller.isAppearanceLightNavigationBars
    }

    private fun launch(block: (ActivityScenario<MainActivity>) -> Unit) {
        val launcher = assertNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        ActivityScenario.launch<MainActivity>(launcher).use { scenario ->
            compose.waitForIdle()
            block(scenario)
        }
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `stored dark darkens the system bars on a light phone`() {
        storeTheme(ThemePreference.DARK)

        launch { scenario -> scenario.onActivity { assertEquals(false to false, it.lightBars()) } }
    }

    @Test
    @Config(qualifiers = "night")
    fun `stored light lightens the system bars on a dark phone`() {
        storeTheme(ThemePreference.LIGHT)

        launch { scenario -> scenario.onActivity { assertEquals(true to true, it.lightBars()) } }
    }

    @Test
    @Config(qualifiers = "night")
    fun `stored system follows the phone`() {
        storeTheme(ThemePreference.SYSTEM)

        launch { scenario -> scenario.onActivity { assertEquals(false to false, it.lightBars()) } }
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `a theme change applies without recreating the activity`() {
        val settings = storeTheme(ThemePreference.SYSTEM)

        launch { scenario ->
            lateinit var before: MainActivity
            scenario.onActivity {
                before = it
                assertTrue(it.lightBars().first)
            }

            runBlocking { settings.setTheme(ThemePreference.DARK) }
            compose.waitForIdle()

            scenario.onActivity {
                assertSame(before, it)
                assertFalse(it.lightBars().first)
            }
        }
    }

    @Test
    fun `the first launch opens the usage guide above the server list`() {
        storeGuide(seen = false)

        launch { scenario ->
            compose.onNodeWithTag(placeholderTag(SettingsRoute.Guide)).assertIsDisplayed()
            scenario.onActivity {
                val navController = assertNotNull(it.navController)
                assertEquals(2, navController.stack().size, "back stack: ${navController.stack()}")
                assertTrue(assertNotNull(navController.currentDestination).hasRoute(SettingsRoute.Guide::class))
                val previous = assertNotNull(navController.previousBackStackEntry)
                assertTrue(previous.destination.hasRoute(ConnectRoute.ServerList::class))
            }
        }
    }

    // Robolectric 4.17 does not track this per-activity setting.
    @Implements(Activity::class)
    class RecentsShadow : ShadowActivity() {
        var recentsEnabled = true
            private set

        @Implementation(minSdk = 33)
        protected fun setRecentsScreenshotEnabled(enabled: Boolean) {
            recentsEnabled = enabled
        }
    }

    @Test
    @Config(shadows = [RecentsShadow::class])
    fun `the window allows system screenshots but hides supported Recents previews after launch and recreation`() {
        storeGuide(seen = true)
        launch { scenario ->
            repeat(2) { index ->
                if (index == 1) scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        assertFalse(Shadow.extract<RecentsShadow>(activity).recentsEnabled)
                    }
                }
            }
        }
    }

    @Test
    @Config(sdk = [26], qualifiers = "en")
    fun `stored language changes visible resources on a plain activity and system removes the override`() {
        val settings = storeGuide(seen = true)
        launch { scenario ->
            compose.onNodeWithText("Servers").assertIsDisplayed()
            runBlocking { settings.setLanguage(AppLanguage.TURKISH) }
            compose.onNodeWithText("Sunucular").assertIsDisplayed()
            scenario.recreate()
            compose.onNodeWithText("Sunucular").assertIsDisplayed()
            runBlocking { settings.setLanguage(AppLanguage.SYSTEM) }
            compose.onNodeWithText("Servers").assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [26], qualifiers = "en")
    fun `pending locale keeps the app usable and a failed observer retries`() {
        val stored = ThemeSettingsFake(AppSettings(guideSeen = true, language = AppLanguage.TURKISH))
        val ready = CompletableDeferred<Unit>()
        var fail = true
        val flaky = object : SettingsRepository by stored {
            override fun observe(): Flow<AppSettings> = flow {
                ready.await()
                if (fail) {
                    emit(AppSettings(guideSeen = true, language = AppLanguage.TURKISH))
                    error("temporary read failure")
                }
                emitAll(stored.observe())
            }
        }
        loadKoinModules(module { single<SettingsRepository> { flaky } })
        launch {
            compose.onNodeWithText("Servers").assertIsDisplayed()
            ready.complete(Unit)
            compose.onNodeWithText("Sunucular").assertIsDisplayed()
            fail = false
            runBlocking { stored.setLanguage(AppLanguage.ENGLISH) }
            compose.mainClock.advanceTimeBy(2_000)
            compose.onNodeWithText("Servers").assertIsDisplayed()
            runBlocking { stored.setLanguage(AppLanguage.TURKISH) }
            compose.onNodeWithText("Sunucular").assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [26])
    fun `a stalled initial read keeps the restored stack and accepts new deep links`() {
        val settings = ThemeSettingsFake(null)
        loadKoinModules(module { single<SettingsRepository> { settings } })
        launch { scenario ->
            scenario.onActivity { assertNotNull(it.navController).navigate(ConnectRoute.Keys) }
            compose.waitForIdle()
            repeat(2) { scenario.recreate(); compose.waitForIdle() }
            scenario.onActivity {
                val nav = assertNotNull(it.navController)
                assertEquals(2, nav.stack().size)
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<ConnectRoute.Keys>())
                assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.ServerList>())
                val initial = it.intent
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, view(DeepLinks.PENDING))
                it.intent = initial
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<NotifyRoute.Pending>())
                assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.Keys>())
            }
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `system back during deletion keeps preferences and its failure visible`() {
        val reset = GlobalContext.get().get<GuideReset>()
        val gate = CompletableDeferred<Unit>()
        val settings = WipingSettingsRepository(ThemeSettingsFake(AppSettings(guideSeen = true)), reset) {
            gate.await()
            throw java.io.IOException("cache")
        }
        loadKoinModules(module { single<SettingsRepository> { settings } })
        launch { scenario ->
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            compose.onNodeWithTag("settings:prefs:delete").performScrollTo().performClick()
            compose.onNodeWithText("Delete").performClick()
            compose.waitForIdle()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            scenario.onActivity {
                val initial = it.intent
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, view(DeepLinks.PENDING))
                it.intent = initial
            }
            compose.waitForIdle()
            gate.complete(Unit)
            compose.waitForIdle()
            compose.onNodeWithText("Not all data could be deleted. Delete again to finish.").performScrollTo().assertIsDisplayed()
            assertFalse(reset.pending.value)
            compose.onNodeWithTag("settings:prefs:licenses").performScrollTo().performClick()
            compose.waitForIdle()
            scenario.onActivity {
                val nav = assertNotNull(it.navController)
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<SettingsRoute.Licenses>())
                nav.popBackStack()
            }
            compose.waitForIdle()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            scenario.onActivity { assertTrue(assertNotNull(it.navController?.currentDestination).hasRoute<NotifyRoute.Pending>()) }
        }
    }

    @Test
    fun `a wipe reset bypasses a stalled guide read and a late value cannot reopen the guide`() {
        val reset = GlobalContext.get().get<GuideReset>()
        val settings = ThemeSettingsFake(null)
        // Stall only the guide read: an unknown app-lock policy must cover even the guide.
        val stalledGuide = object : SettingsRepository by settings {
            override fun observeForAppLock() = kotlinx.coroutines.flow.flowOf(AppSettings())
        }
        loadKoinModules(module { single<SettingsRepository> { stalledGuide } })
        launch { scenario ->
            reset.pending.value = true
            compose.onNodeWithTag(placeholderTag(SettingsRoute.Guide)).assertIsDisplayed()
            assertFalse(reset.pending.value)
            scenario.onActivity { assertNotNull(it.navController).popBackStack() }
            compose.waitForIdle()
            runBlocking { settings.deleteAllData() }
            compose.waitForIdle()
            scenario.onActivity { assertEquals(1, assertNotNull(it.navController).stack().size) }
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `a fresh notification task discards a link abandoned by the previous task`() {
        withWipeGuide { /* Close the owner without dismissing the guide. */ }
        ActivityScenario.launch<MainActivity>(view(DeepLinks.PENDING)).use { scenario ->
            compose.waitForIdle()
            popPendingToServers(scenario)
            scenario.onActivity { assertNotNull(it.navController).navigate(ConnectRoute.Keys) }
            compose.waitForIdle()
            deliver(scenario, DeepLinks.PENDING)
            scenario.onActivity {
                val nav = assertNotNull(it.navController)
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<NotifyRoute.Pending>())
                assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.Keys>())
            }
        }
    }

    @Test
    fun `launch extras cannot supply a saved pending tap`() {
        storeGuide(seen = true)
        val intent = view("phopencode://unknown").putExtra("pendingNotification", true)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.waitForIdle()
            assertServersAlone(scenario)
        }
    }

    @Test
    fun `a tap opens immediately over the ordinary first launch guide`() {
        storeGuide(seen = false)
        launch { scenario ->
            deliver(scenario, DeepLinks.PENDING)
            scenario.onActivity {
                val nav = assertNotNull(it.navController)
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<NotifyRoute.Pending>())
                assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<SettingsRoute.Guide>())
            }
        }
    }

    @Test
    fun `a fresh launcher can handle the pending guide but not another activity's queued tap`() =
        checkGuideHandoff(tapOnGuide = false)

    @Test
    fun `the launcher taking the recovery guide defers its own first tap until dismissal`() =
        checkGuideHandoff(tapOnGuide = true)

    private fun checkGuideHandoff(tapOnGuide: Boolean) {
        storeGuide(seen = true)
        val reset = GlobalContext.get().get<GuideReset>()
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { owner ->
            compose.waitForIdle()
            owner.onActivity { assertNotNull(it.navController).navigate(ConnectRoute.Keys) }
            compose.waitForIdle()
            reset.pending.value = true
            deliver(owner, DeepLinks.PENDING)
            assertTrue(reset.pending.value)
            launch { other ->
                if (tapOnGuide) {
                    other.recreate()
                    compose.waitForIdle()
                    deliver(other, DeepLinks.PENDING)
                }
                dismissGuide(other)
                if (tapOnGuide) popPendingToServers(other) else assertServersAlone(other)
            }
            owner.onActivity { assertNotNull(it.navController).popBackStack() }
            compose.waitForIdle()
            popPendingToServers(owner)
        }
    }

    @Test
    fun `a tap wakes delivery even if the reset is claimed in the same main thread turn`() {
        storeGuide(seen = true)
        val reset = GlobalContext.get().get<GuideReset>()
        launch { scenario ->
            scenario.onActivity {
                reset.pending.value = true
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, view(DeepLinks.PENDING))
                reset.pending.value = false
            }
            compose.waitForIdle()
            popPendingToServers(scenario)
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `another live activity cannot clear or consume the wipe guide owner's notification`() {
        withWipeGuide { owner ->
            val intent = view(DeepLinks.PENDING).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { other ->
                compose.waitForIdle()
                popPendingToServers(other)
            }
            dismissGuide(owner)
            popPendingToServers(owner)
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `a single notification during a wipe survives guide recreation`() {
        withWipeGuide { scenario ->
            scenario.recreate()
            compose.waitForIdle()
            dismissGuide(scenario)
            popPendingToServers(scenario)
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `notification taps during a wipe and its guide open Pending only once after the guide`() {
        withWipeGuide { scenario ->
            deliver(scenario, DeepLinks.PENDING)
            dismissGuide(scenario)
            popPendingToServers(scenario)
        }
    }

    private fun deliver(scenario: ActivityScenario<MainActivity>, uri: String) {
        scenario.onActivity {
            val initial = it.intent
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, view(uri))
            it.intent = initial
        }
        compose.waitForIdle()
    }

    private fun withWipeGuide(block: (ActivityScenario<MainActivity>) -> Unit) {
        val reset = GlobalContext.get().get<GuideReset>()
        val gate = CompletableDeferred<Unit>()
        val settings = WipingSettingsRepository(ThemeSettingsFake(AppSettings(guideSeen = true)), reset) { gate.await() }
        loadKoinModules(module { single<SettingsRepository> { settings } })
        launch { scenario ->
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            compose.onNodeWithTag("settings:prefs:delete").performScrollTo().performClick()
            compose.onNodeWithText("Delete").performClick()
            compose.waitForIdle()
            for (uri in listOf(DeepLinks.PENDING, "phopencode://unknown")) {
                deliver(scenario, uri)
                scenario.onActivity {
                    assertTrue(assertNotNull(it.navController?.currentDestination).hasRoute<SettingsRoute.Preferences>())
                }
            }
            gate.complete(Unit)
            compose.waitForIdle()
            compose.onNodeWithTag(placeholderTag(SettingsRoute.Guide)).assertIsDisplayed()
            assertFalse(reset.pending.value)
            block(scenario)
        }
    }

    private fun dismissGuide(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            val nav = assertNotNull(it.navController)
            assertTrue(assertNotNull(nav.currentDestination).hasRoute<SettingsRoute.Guide>())
            assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.ServerList>())
            nav.popBackStack()
        }
        compose.waitForIdle()
    }

    private fun popPendingToServers(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            val nav = assertNotNull(it.navController)
            assertTrue(assertNotNull(nav.currentDestination).hasRoute<NotifyRoute.Pending>())
            assertTrue(assertNotNull(nav.previousBackStackEntry).destination.hasRoute<ConnectRoute.ServerList>())
            nav.popBackStack()
        }
        compose.waitForIdle()
        assertServersAlone(scenario)
    }

    private fun assertServersAlone(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            val nav = assertNotNull(it.navController)
            assertTrue(assertNotNull(nav.currentDestination).hasRoute<ConnectRoute.ServerList>())
            assertEquals(1, nav.stack().size)
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `wipe opens the guide once when preferences returns to the server list`() {
        val reset = GlobalContext.get().get<GuideReset>()
        val settings = WipingSettingsRepository(ThemeSettingsFake(AppSettings(guideSeen = true)), reset) {}
        loadKoinModules(module { single<SettingsRepository> { settings } })
        launch { scenario ->
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            compose.onNodeWithTag("settings:prefs:delete").performScrollTo().performClick()
            compose.onNodeWithText("Delete").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(placeholderTag(SettingsRoute.Guide)).assertIsDisplayed()
            scenario.onActivity { assertNotNull(it.navController).popBackStack() }
            compose.waitForIdle()
            scenario.recreate()
            compose.onNodeWithTag(placeholderTag(ConnectRoute.ServerList)).assertIsDisplayed()
        }
    }

    @Test
    fun `a seen guide does not open`() {
        storeGuide(seen = true)

        launch { scenario ->
            compose.onNodeWithTag(placeholderTag(ConnectRoute.ServerList)).assertIsDisplayed()
            compose.onNodeWithTag(placeholderTag(SettingsRoute.Guide)).assertDoesNotExist()
            scenario.onActivity { assertEquals(1, assertNotNull(it.navController).stack().size) }
        }
    }

    @Test
    fun `a rotation does not open the guide again`() {
        storeGuide(seen = false)

        launch { scenario ->
            // Left without being recorded as seen, as when storing failed.
            scenario.onActivity { assertNotNull(it.navController).popBackStack() }
            compose.waitForIdle()

            scenario.recreate()
            compose.waitForIdle()

            compose.onNodeWithTag(placeholderTag(ConnectRoute.ServerList)).assertIsDisplayed()
            scenario.onActivity { assertEquals(1, assertNotNull(it.navController).stack().size) }
        }
    }

    @Test
    fun `a rotation keeps one guide open`() {
        storeGuide(seen = false)

        launch { scenario ->
            scenario.recreate()
            compose.waitForIdle()

            scenario.onActivity {
                val navController = assertNotNull(it.navController)
                assertEquals(2, navController.stack().size, "back stack: ${navController.stack()}")
                assertTrue(assertNotNull(navController.currentDestination).hasRoute(SettingsRoute.Guide::class))
            }
        }
    }

    /** The routes on the back stack, bottom first; the NavHost's own graph entry is left out. */
    private fun NavHostController.stack(): List<String?> =
        currentBackStack.value.map { it.destination }.filter { it.parent != null }.map { it.route }

    private fun view(uri: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        .setClass(context, MainActivity::class.java)
        // As ntfy sends it: with a new task flag, which must not make Navigation restart the task.
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Opens [ConnectRoute.Keys] above the server list, delivers [intent] to the running activity as
     * a new intent, and hands [check] the back stack before and after.
     */
    private fun deliverOverKeys(
        intent: Intent,
        check: (before: List<String?>, after: List<String?>, navController: NavHostController) -> Unit,
    ) {
        storeGuide(seen = true)
        launch { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            val navController = assertNotNull(activity.navController)
            compose.runOnIdle { navController.navigate(ConnectRoute.Keys) }
            compose.waitForIdle()
            val before = navController.stack()
            val launchIntent = activity.intent

            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { instrumentation.callActivityOnNewIntent(activity, intent) }
            compose.waitForIdle()

            try {
                scenario.onActivity {
                    assertSame(activity, it)
                    assertFalse(it.isFinishing)
                    assertSame(intent, it.intent)
                    assertSame(navController, it.navController)
                }
                check(before, navController.stack(), navController)
            } finally {
                // ActivityScenario recognises its activity by the intent it launched it with; without
                // that intent back, closing the scenario waits forever for the activity's end.
                scenario.onActivity { it.intent = launchIntent }
            }
        }
    }

    @Test
    fun `the pending link opens the pending list above the current screen`() {
        deliverOverKeys(view(DeepLinks.PENDING)) { before, after, navController ->
            assertEquals(3, after.size, "back stack: $after")
            assertEquals(before, after.dropLast(1))
            val destination = assertNotNull(navController.currentDestination)
            assertTrue(destination.hasRoute(NotifyRoute.Pending::class), "opened ${destination.route}")
            val previous = assertNotNull(navController.previousBackStackEntry)
            assertTrue(previous.destination.hasRoute(ConnectRoute.Keys::class))
        }
    }

    @Test
    fun `an unknown link changes nothing`() {
        deliverOverKeys(view("phopencode://unknown")) { before, after, _ -> assertEquals(before, after) }
    }

    @Test
    fun `a launcher intent changes nothing`() {
        val launcher = assertNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        deliverOverKeys(launcher) { before, after, _ -> assertEquals(before, after) }
    }

    @Test
    fun `a notification reopens Pending after the sole browser destination was popped`() {
        storeGuide(seen = true)
        val browser = view(DeepLinks.PENDING).setFlags(0)
        ActivityScenario.launch<MainActivity>(browser).use { scenario ->
            compose.waitForIdle()
            scenario.onActivity {
                val nav = assertNotNull(it.navController)
                assertTrue(assertNotNull(nav.currentDestination).hasRoute<NotifyRoute.Pending>())
                nav.popBackStack()
                assertTrue(nav.stack().isEmpty())
            }
            compose.waitForIdle()
            deliver(scenario, DeepLinks.PENDING)
            scenario.onActivity {
                assertTrue(assertNotNull(it.navController?.currentDestination).hasRoute<NotifyRoute.Pending>())
            }
        }
    }

    @Test
    fun `a cold start from the pending link opens the pending list above the server list`() {
        // Not covered by the guide, even on a first launch: the guide waits for a plain launch.
        storeGuide(seen = false)
        ActivityScenario.launch<MainActivity>(view(DeepLinks.PENDING)).use { scenario ->
            compose.waitForIdle()
            scenario.onActivity {
                assertFalse(it.isFinishing)
                val navController = assertNotNull(it.navController)
                val destination = assertNotNull(navController.currentDestination)
                assertTrue(destination.hasRoute(NotifyRoute.Pending::class), "opened ${destination.route}")
                val previous = assertNotNull(navController.previousBackStackEntry)
                assertTrue(previous.destination.hasRoute(ConnectRoute.ServerList::class))
                assertEquals(2, navController.stack().size, "back stack: ${navController.stack()}")
            }
        }
    }
}
