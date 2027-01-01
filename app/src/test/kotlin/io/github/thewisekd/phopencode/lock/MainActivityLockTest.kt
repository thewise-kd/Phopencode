package io.github.thewisekd.phopencode.lock

import android.content.Context
import android.content.Intent
import android.graphics.Insets
import android.net.Uri
import android.view.View
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.biometric.BiometricManager.Authenticators
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import io.github.thewisekd.phopencode.MainActivity
import io.github.thewisekd.phopencode.StopKoinRule
import io.github.thewisekd.phopencode.ThemeSettingsFake
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.core.navigation.DeepLinks
import io.github.thewisekd.phopencode.core.navigation.NotifyRoute
import io.github.thewisekd.phopencode.core.navigation.SettingsRoute
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.feature.settings.logic.contract.AppLockAuthentication
import io.github.thewisekd.phopencode.navigation.placeholderTag
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class MainActivityLockTest {
    @get:Rule(order = 0) val koin = StopKoinRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val enabled = ThemeSettingsFake(AppSettings(guideSeen = true, appLockEnabled = true))
    private val pending = Intent(Intent.ACTION_VIEW, Uri.parse(DeepLinks.PENDING))
        .setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    private val prompts = mutableListOf<(Boolean) -> Unit>()
    private var removed = false

    private fun install(settings: SettingsRepository = enabled) {
        loadKoinModules(module {
            single<SettingsRepository> { settings }
            single<PromptFactory> { object : PromptFactory {
                override fun canAuthenticate(context: Context) = !removed
                override fun create(activity: ComponentActivity, complete: (Boolean) -> Unit) = object : DevicePrompt {
                    override fun launch(title: String) {
                        check(!removed)
                        prompts.add(complete)
                    }
                    override fun cancel() = Unit
                }
            } }
        })
    }

    private fun checkLock(label: String) {
        compose.onNodeWithText("Phopencode").assertIsDisplayed()
        compose.onNodeWithTag(LockTags.UNLOCK).assertIsDisplayed().assertTextEquals(label)
            .assertHasClickAction().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending), useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Servers", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun unlockToServerList(scenario: ActivityScenario<MainActivity>) {
        checkLock("Unlock")
        scenario.onActivity { prompts.single()(true) }
        awaitNode(placeholderTag(ConnectRoute.ServerList)).assertIsDisplayed()
    }

    // Compose can be idle while a destination is still loading, e.g. the form awaits the key index.
    private fun awaitNode(tag: String): SemanticsNodeInteraction {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1
        }
        return compose.onNodeWithTag(tag)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w411dp-h891dp")
    fun `IME insets resize ordinary destinations but never shrink the lock cover`() {
        install()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            checkLock("Unlock")
            val keyboard = with(compose.density) { 300.dp.roundToPx() }
            fun showKeyboard() {
                scenario.onActivity { activity ->
                    activity.findViewById<View>(android.R.id.content).dispatchApplyWindowInsets(
                        WindowInsets.Builder().setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, keyboard))
                            .setVisible(WindowInsets.Type.ime(), true).build(),
                    )
                }
            }
            val cover = compose.onNodeWithTag(LockTags.COVER)
            val screen = cover.fetchSemanticsNode().boundsInRoot
            showKeyboard()
            assertEquals(screen, cover.fetchSemanticsNode().boundsInRoot)
            unlockToServerList(scenario)
            showKeyboard()
            val list = compose.onNodeWithTag(placeholderTag(ConnectRoute.ServerList))
            assertEquals(screen.bottom - keyboard, list.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        }
    }

    @Test
    fun `cold notification and rotation stay covered until a successful retry`() {
        install()
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            assertEquals(1, prompts.size)
            scenario.recreate()
            checkLock("Unlock")
            assertEquals(1, prompts.size)
            scenario.onActivity { prompts.last()(false) }
            checkLock("Unlock")
            compose.onNodeWithTag(LockTags.UNLOCK).performClick()
            assertEquals(2, prompts.size)
            scenario.onActivity { prompts.last()(true) }
            compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending)).assertIsDisplayed()
            scenario.recreate()
            compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending)).assertIsDisplayed()
            assertEquals(2, prompts.size)
        }
    }

    @Test
    @Config(qualifiers = "tr")
    fun `read with no fallback and a warm notification cannot bypass the Turkish cover`() {
        val delayed = ThemeSettingsFake(null)
        install(object : SettingsRepository by enabled {
            override fun observe() = ThemeSettingsFake(AppSettings(guideSeen = true)).observe()
            override fun observeForAppLock() = delayed.observe()
        })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText("Sunucular", useUnmergedTree = true).assertDoesNotExist()
            assertTrue(prompts.isEmpty())
            scenario.onActivity {
                val original = it.intent
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, pending)
                it.intent = original
            }
            runBlocking { delayed.setAppLock(true, 0) }
            checkLock("Kilidi aç")
            scenario.onActivity { prompts.single()(true) }
            compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending)).assertIsDisplayed()
        }
    }

    @Test
    fun `a restored policy rejects the old credential at STARTED and allows a fresh retry`() {
        install()
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            scenario.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                enabled.setAppLock(true, 60)
                enabled.setAppLock(true, 0)
            }
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { prompts.single()(true) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
            compose.onNodeWithTag(LockTags.UNLOCK).performClick()
            assertEquals(2, prompts.size)
            scenario.onActivity { prompts.last()(true) }
            compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending)).assertIsDisplayed()
        }
    }

    @Test
    fun `a wipe and re-enable do not authorize a task with an outstanding unlock`() {
        runBlocking { enabled.setAppLock(true, 60) }
        install()
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { runBlocking { enabled.deleteAllData() } }
            scenario.onActivity { runBlocking { enabled.setAppLock(true, 60) } }
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { prompts.single()(true) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
        }
    }

    @Test
    fun `rotation retains the original prompt policy even when a new read is delayed`() {
        val next = ThemeSettingsFake(null)
        var source = enabled
        install(object : SettingsRepository by enabled {
            override fun observeForAppLock() = source.observe()
        })
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            source = next
            scenario.recreate()
            scenario.onActivity { prompts.single()(true) }
            checkLock("Unlock")
            runBlocking { next.setAppLock(true, 0) }
            checkLock("Unlock")
        }
    }

    @Test
    fun `rotation and unrelated settings keep a valid unlock prompt`() {
        install()
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            runBlocking { enabled.acceptPreviewNotice() }
            scenario.recreate()
            scenario.onActivity { prompts.single()(true) }
            compose.onNodeWithTag(placeholderTag(NotifyRoute.Pending)).assertIsDisplayed()
        }
    }

    @Test
    fun `immediate lock rejects a success before the activity starts again`() {
        install()
        ActivityScenario.launch<MainActivity>(pending).use { scenario ->
            checkLock("Unlock")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { prompts.single()(true) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
        }
    }

    @Test
    fun `a dialog and back stack survive a lock and the system credential round trip`() {
        install()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            unlockToServerList(scenario)
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            awaitNode("settings:prefs:delete").performScrollTo().performClick()
            compose.onNodeWithText("Delete").assertIsDisplayed()
            scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
            compose.onNodeWithText("Delete", useUnmergedTree = true).assertDoesNotExist()
            scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
                assertTrue(assertNotNull(it.navController?.currentDestination).hasRoute<SettingsRoute.Preferences>())
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { prompts.last()(true) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithText("Delete").assertIsDisplayed()
            assertEquals(2, prompts.size)
        }
    }

    @Test
    fun `removing enrollment leaves the draft covered until authentication works again`() {
        install()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            unlockToServerList(scenario)
            scenario.onActivity { assertNotNull(it.navController).navigate(ConnectRoute.ServerForm()) }
            awaitNode("serverform:name").assertIsDisplayed().performTextInput("Unfinished draft")
            compose.onNodeWithText("Unfinished draft").assertIsDisplayed()
            removed = true
            scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
            compose.onNodeWithText("Unfinished draft", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(1, prompts.size)
            removed = false
            compose.onNodeWithTag(LockTags.UNLOCK).performClick()
            assertEquals(2, prompts.size)
            scenario.onActivity { prompts.last()(true) }
            compose.onNodeWithText("Unfinished draft").assertIsDisplayed()
        }
    }

    @Test
    fun `a local disable committed after credential return allows re-enabling until the next return`() {
        withPendingDisable { scenario, commit ->
            commit.complete(Unit)
            val tag = "settings:prefs:app-lock"
            awaitNode(tag).performScrollTo().assertIsOff().performClick()
            compose.onNodeWithTag(tag).assertIsOn().assertIsDisplayed()
            assertEquals(2, prompts.size)
            scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
            assertEquals(3, prompts.size)
        }
    }

    @Test
    fun `a failed disable write restores the automatic prompt without another resume`() {
        withPendingDisable { scenario, commit ->
            commit.completeExceptionally(java.io.IOException("write failed"))
            checkLock("Unlock")
            assertEquals(3, prompts.size)
            scenario.onActivity { prompts.last()(true) }
            awaitNode("settings:prefs:app-lock").performScrollTo().assertIsOn()
        }
    }

    @Test
    fun `a wipe winning the conditional disable cannot authorize a subsequent re-enable`() {
        withPendingDisable { _, commit ->
            runBlocking { enabled.deleteAllData() }
            compose.waitForIdle()
            runBlocking { enabled.setAppLock(true, 0) }
            checkLock("Unlock")
            commit.complete(Unit)
            checkLock("Unlock")
        }
    }

    private fun withPendingDisable(check: (ActivityScenario<MainActivity>, CompletableDeferred<Unit>) -> Unit) {
        val commit = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        install(object : SettingsRepository by enabled {
            override suspend fun compareAndSetAppLock(expected: AppSettings, enabled: Boolean, graceSeconds: Int): Boolean {
                if (!enabled) {
                    writing.complete(Unit)
                    commit.await()
                }
                return this@MainActivityLockTest.enabled.compareAndSetAppLock(expected, enabled, graceSeconds)
            }
        })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            unlockToServerList(scenario)
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            val tag = "settings:prefs:app-lock"
            awaitNode(tag).performScrollTo().assertIsOn().performClick()
            compose.waitForIdle()
            assertEquals(2, prompts.size)
            scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { prompts.last()(true) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            checkLock("Unlock")
            assertTrue(writing.isCompleted)
            assertEquals(2, prompts.size)
            check(scenario, commit)
        }
    }

    @Test
    fun `disabling from settings needs a separate successful prompt`() {
        install()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            unlockToServerList(scenario)
            scenario.onActivity { assertNotNull(it.navController).navigate(SettingsRoute.Preferences) }
            awaitNode("settings:prefs:app-lock").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(2, prompts.size)
            scenario.onActivity { prompts.last()(false) }
            compose.onNodeWithTag("settings:prefs:app-lock").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(3, prompts.size)
            scenario.onActivity { prompts.last()(true) }
            compose.waitForIdle()
            scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithTag("settings:prefs:app-lock").performScrollTo().assertIsDisplayed()
            assertEquals(3, prompts.size)
        }
    }

    @Test
    fun `settings uses the same device policy and no host cannot authorize disabling`() {
        val authentication = GlobalContext.get().get<AppLockAuthentication>()
        assertIs<BiometricAuthenticator>(authentication)
        assertFalse(runBlocking {
            authentication.authenticateToDisable(AppSettings(appLockEnabled = true)) { error("no host") }
        })
        for (api in 26..36) {
            val biometric = if (api < 30) Authenticators.BIOMETRIC_WEAK else Authenticators.BIOMETRIC_STRONG
            assertEquals(biometric or Authenticators.DEVICE_CREDENTIAL, allowedAuthenticators(api))
        }
    }
}
