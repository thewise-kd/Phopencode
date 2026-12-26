package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleEntry
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleKind
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleLevel
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleState
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageStatus
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewFailure
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ViewportMode
import io.github.thewisekd.phopencode.feature.preview.ui.page.console.ConsoleTags
import io.github.thewisekd.phopencode.feature.preview.ui.page.viewport.ViewportTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** core/ui's top bar back button, in English. */
private const val BACK = "Go back"

/** A console with two errors among other entries. */
private val consoleWithErrors = ConsoleState(
    entries = List(12) { index ->
        val level = if (index % 6 == 5) ConsoleLevel.Error else ConsoleLevel.Log
        ConsoleEntry(ConsoleKind.Console, level, "message $index", source = null, line = null)
    },
)

/**
 * What the preview page sends and which controls it offers; the texts are in English and checked in
 * [PageLanguageContract]. Level 36 has no arm64 Linux runtime, so the Pi runs 26 only; CI runs both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class PageScreenBehaviorTest {
    @get:Rule
    val compose = createComposeRule()

    private val sent = mutableListOf<PageIntent>()

    private val application: Application
        get() = ApplicationProvider.getApplicationContext()

    /** Each problem state, with the tag of the panel that explains it. */
    private val problems = listOf(
        connectionLost to PageTags.CONNECTION_LOST,
        failedToOpen(PreviewFailure.ConnectionLost) to PageTags.CONNECTION_LOST,
        nothingListens to PageTags.NOTHING_LISTENS,
        failedToOpen(PreviewFailure.NothingListens) to PageTags.NOTHING_LISTENS,
        httpError to PageTags.LOAD_ERROR,
        networkError to PageTags.LOAD_ERROR,
        failedToOpen(PreviewFailure.NotConnected) to PageTags.LOAD_ERROR,
        failedToOpen(PreviewFailure.BridgeFailed) to PageTags.LOAD_ERROR,
        failedToOpen(PreviewFailure.Unknown) to PageTags.LOAD_ERROR,
    )

    @Test
    fun `the root keeps the route's placeholder tag in every state`() {
        val states = PageStates(compose) { sent += it }
        (listOf(opening, closed, askingExternal) + problems.map { it.first }).forEach { state ->
            states.show(state)
            compose.onNodeWithTag("placeholder:$pageRoute").assertIsDisplayed()
        }
    }

    @Test
    fun `the reload button reloads, and is a 48 dp target`() {
        compose.setPageScreen(opening) { sent += it }

        compose.onNodeWithTag(PageTags.RELOAD)
            .assertIsEnabled()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals(listOf<PageIntent>(PageIntent.Reload), sent)
    }

    @Test
    fun `a closed preview offers no reload`() {
        compose.setPageScreen(closed) { sent += it }

        compose.onNodeWithTag(PageTags.RELOAD).assertIsNotEnabled()
    }

    @Test
    fun `the top bar's viewport toggle shows the page's mode and asks for the other one`() {
        val states = PageStates(compose) { sent += it }
        states.show(opening.copy(status = PageStatus.Loaded))

        compose.onNodeWithTag(ViewportTags.TOGGLE)
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertIsOff()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(listOf<PageIntent>(PageIntent.SetViewport(ViewportMode.Desktop)), sent)

        sent.clear()
        states.show(opening.copy(status = PageStatus.Loaded, viewport = ViewportMode.Desktop))
        compose.onNodeWithTag(ViewportTags.TOGGLE).assertIsOn().performClick()
        assertEquals(listOf<PageIntent>(PageIntent.SetViewport(ViewportMode.Mobile)), sent)
    }

    @Test
    fun `a closed preview offers no viewport switch`() {
        compose.setPageScreen(closed) { sent += it }

        compose.onNodeWithTag(ViewportTags.TOGGLE).assertIsNotEnabled().assertIsOff()
    }

    @Test
    fun `the top bar's console button shows the error count and opens the console over the page`() {
        val withErrors = opening.copy(status = PageStatus.Loaded, console = consoleWithErrors)
        compose.setPageScreen(withErrors) { sent += it }
        compose.onNodeWithTag(ConsoleTags.PANEL).assertDoesNotExist()

        compose.onNodeWithTag(ConsoleTags.BUTTON)
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Show console, 2 errors")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        compose.onNodeWithTag(ConsoleTags.PANEL).assertIsDisplayed()
        val content = compose.onNodeWithTag(PageTags.CONTENT).fetchSemanticsNode().boundsInRoot
        val panel = compose.onNodeWithTag(ConsoleTags.PANEL).fetchSemanticsNode().boundsInRoot
        assertEquals(content.bottom, panel.bottom, 0.5f)
        assertTrue(panel.top > content.top, "the panel lies over the bottom of the page only")

        compose.onNodeWithTag(ConsoleTags.CLEAR).performClick()
        assertEquals(listOf<PageIntent>(PageIntent.ClearConsole), sent)

        compose.onNodeWithTag(ConsoleTags.BUTTON).assertContentDescriptionEquals("Hide console, 2 errors").performClick()
        compose.onNodeWithTag(ConsoleTags.PANEL).assertDoesNotExist()
    }

    @Test
    fun `pulling the console's list down does not reload the page`() {
        // Short enough to fit, so the whole pull is left over for whatever lies under the list.
        val short = ConsoleState(entries = consoleWithErrors.entries.take(2))
        compose.setPageScreen(connectionLost.copy(console = short)) { sent += it }
        compose.onNodeWithTag(ConsoleTags.BUTTON).performClick()

        compose.onNodeWithTag(ConsoleTags.LIST).performTouchInput { swipeDown() }
        compose.waitForIdle()

        assertEquals(emptyList(), sent)
    }

    @Test
    fun `back closes the preview`() {
        compose.setPageScreen(opening) { sent += it }

        compose.onNodeWithContentDescription(BACK).performClick()

        assertEquals(listOf<PageIntent>(PageIntent.Close), sent)
    }

    @Test
    fun `each problem has its panel and a reload action`() {
        val states = PageStates(compose) { sent += it }
        problems.forEach { (state, tag) ->
            sent.clear()
            states.show(state)

            compose.onNodeWithTag(tag).assertIsDisplayed()
            compose.onNodeWithText("Reload").assertHeightIsAtLeast(48.dp).performClick()

            assertEquals(listOf<PageIntent>(PageIntent.Reload), sent, "$tag")
        }
    }

    @Test
    fun `pulling a problem down reloads`() {
        val states = PageStates(compose) { sent += it }
        listOf(connectionLost, nothingListens, httpError).forEach { state ->
            sent.clear()
            states.show(state)

            compose.onNodeWithTag(PageTags.CONTENT).performTouchInput { swipeDown() }
            compose.waitForIdle()

            assertEquals(listOf<PageIntent>(PageIntent.Reload), sent)
        }
    }

    @Test
    fun `a closed preview shows no WebView and no problem`() {
        compose.setPageScreen(closed) { sent += it }

        listOf(PageTags.WEB_VIEW, PageTags.OPENING, PageTags.LOAD_ERROR, PageTags.CONNECTION_LOST, PageTags.NOTHING_LISTENS)
            .forEach { compose.onNodeWithTag(it).assertDoesNotExist() }
    }

    @Test
    fun `nothing opens outside the app until the address is confirmed`() {
        compose.setPageScreen(askingExternal) { sent += it }

        compose.onNodeWithTag(PageTags.EXTERNAL_DIALOG).assertIsDisplayed()
        assertNull(shadowOf(application).nextStartedActivity)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `confirming opens the shown address in another app`() {
        compose.setPageScreen(askingExternal) { sent += it }

        compose.onNodeWithText("Open").performClick()

        val started = assertNotNull(shadowOf(application).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(Uri.parse(EXTERNAL_URL), started.data)
        assertTrue(started.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(listOf<PageIntent>(PageIntent.ConfirmExternal), sent)
    }

    @Test
    fun `cancelling keeps the page and opens nothing`() {
        compose.setPageScreen(askingExternal) { sent += it }

        compose.onNodeWithText("Cancel").performClick()

        assertNull(shadowOf(application).nextStartedActivity)
        assertEquals(listOf<PageIntent>(PageIntent.DismissExternal), sent)
    }

    @Test
    fun `an old system WebView notifies the presenter and disables reload while Back still closes`() {
        compose.setPageScreenOnOldWebView(loading) { sent += it }
        compose.waitForIdle()

        assertEquals(listOf<PageIntent>(PageIntent.WebViewTooOld), sent)
        compose.onNodeWithTag(PageTags.WEB_VIEW_TOO_OLD).assertIsDisplayed()
        compose.onNodeWithTag(PageTags.RELOAD).assertIsNotEnabled()
        compose.onNodeWithTag(ViewportTags.TOGGLE).assertIsNotEnabled()

        compose.onNodeWithContentDescription(BACK).performClick()
        assertEquals(listOf<PageIntent>(PageIntent.WebViewTooOld, PageIntent.Close), sent)
    }

    @Test
    fun `WebView startup failure shows a generic error and disables reload while Back still closes`() {
        compose.setContent {
            PhopencodeTheme(darkTheme = false) {
                PageScreenContent(
                    route = pageRoute,
                    state = loading,
                    onIntent = { sent += it },
                    decide = { NavigationDecision.Refuse },
                    modifier = Modifier,
                    newHolder = { PreviewWebHolder { _, _ -> error("storage unavailable") } },
                )
            }
        }

        compose.onNodeWithTag(PageTags.LOAD_ERROR).assertIsDisplayed()
        compose.onNodeWithText(ENGLISH_PAGE_STRINGS.startFailed.title).assertIsDisplayed()
        compose.onNodeWithText(ENGLISH_PAGE_STRINGS.webViewTooOld.message).assertDoesNotExist()
        compose.onNodeWithTag(PageTags.RELOAD).assertIsNotEnabled()
        compose.onNodeWithText(ENGLISH_PAGE_STRINGS.reload).assertDoesNotExist()

        compose.onNodeWithContentDescription(BACK).performClick()
        assertEquals(listOf<PageIntent>(PageIntent.WebViewTooOld, PageIntent.Close), sent)
    }

    @Test
    fun `activity lifecycle pause and resume pause and resume the preview WebView`() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val lifecycleCalls = mutableListOf<String>()
        val scripts = FakeDocumentStartScripts()
        val serviceWorkers = FakeServiceWorkerControl()

        compose.setContent {
            PhopencodeTheme(darkTheme = false) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    Surface {
                        PageScreenContent(
                            route = pageRoute,
                            state = loading,
                            onIntent = { sent += it },
                            decide = { NavigationDecision.Refuse },
                            modifier = Modifier,
                            newHolder = {
                                PreviewWebHolder { viewContext, host ->
                                    PreviewWebViews.create(
                                        viewContext,
                                        host,
                                        scripts = scripts,
                                        serviceWorkers = serviceWorkers,
                                        newView = { RecordingLifecycleWebView(it, lifecycleCalls) },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(lifecycleCalls.isNotEmpty() && lifecycleCalls.last() == "resume", "attached while resumed: $lifecycleCalls")

        lifecycleCalls.clear()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertEquals(listOf("pause"), lifecycleCalls)

        lifecycleCalls.clear()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(listOf("resume"), lifecycleCalls)
    }

    @Test
    fun `a screen composed while paused keeps the WebView paused until resumed`() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.STARTED
        val lifecycleCalls = mutableListOf<String>()
        val scripts = FakeDocumentStartScripts()
        val serviceWorkers = FakeServiceWorkerControl()

        compose.setContent {
            PhopencodeTheme(darkTheme = false) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    Surface {
                        PageScreenContent(
                            route = pageRoute,
                            state = loading,
                            onIntent = { sent += it },
                            decide = { NavigationDecision.Refuse },
                            modifier = Modifier,
                            newHolder = {
                                PreviewWebHolder { viewContext, host ->
                                    PreviewWebViews.create(
                                        viewContext,
                                        host,
                                        scripts = scripts,
                                        serviceWorkers = serviceWorkers,
                                        newView = { RecordingLifecycleWebView(it, lifecycleCalls) },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(lifecycleCalls.isNotEmpty() && lifecycleCalls.all { it == "pause" }, "must stay paused while STARTED: $lifecycleCalls")

        lifecycleCalls.clear()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(listOf("resume"), lifecycleCalls)
    }
}

private class RecordingLifecycleWebView(
    context: Context,
    private val calls: MutableList<String>,
) : PreviewWebView(context) {
    override fun loadUrl(url: String) = Unit

    override fun onPause() {
        calls += "pause"
        super.onPause()
    }

    override fun onResume() {
        calls += "resume"
        super.onResume()
    }
}
