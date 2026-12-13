package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleKind
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ExternalLink
import io.github.thewisekd.phopencode.feature.preview.logic.contract.LoadRequest
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageState
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageStatus
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import java.io.ByteArrayInputStream
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowCookieManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val ORIGIN = PreviewOrigin(41234)
private const val EXTERNAL_TARGET = "https://docs.example.invalid/guide"

/**
 * Robolectric unit tests for P16.2 WebView isolation:
 * - [ServiceWorkerController] configuration and [PreviewServiceWorkerClient] / [BlockingServiceWorkerClient]
 * - [PreviewWebViewClient.shouldOverrideUrlLoading] gesture and non-gesture redirect enforcement
 * - Crash-safe pre-session wipe in [PreviewWebViews.create]
 * - [PreviewWebHolder] `onPause()` / `onResume()` on attach/detach and lifecycle pause/resume
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class PreviewWebIsolationUnitTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class FakeHost(override var origin: PreviewOrigin? = ORIGIN) : PreviewWebHost {
        val intents = mutableListOf<PageIntent>()
        var decision: (String) -> NavigationDecision = { url ->
            when {
                RequestGate.isOnOrigin(url, origin) -> NavigationDecision.Allow
                url.startsWith("http://") || url.startsWith("https://") ->
                    NavigationDecision.AskExternal(ExternalLink(url))
                else -> NavigationDecision.Refuse
            }
        }

        override fun decide(url: String): NavigationDecision = decision(url)

        override fun send(intent: PageIntent) {
            intents += intent
        }

        override fun progress(percent: Int) = Unit

        override fun pulled(fraction: Float) = Unit

        override fun renderGone(view: WebView) = Unit

        fun refused(): List<String> = intents
            .filterIsInstance<PageIntent.Report>()
            .filter { it.entry.kind == ConsoleKind.RefusedRequest }
            .map { it.entry.text }
    }

    private class FakeRequest(
        url: String,
        private val mainFrame: Boolean = true,
        private val gesture: Boolean = true,
        private val redirect: Boolean = false,
        private val httpMethod: String = "GET",
    ) : WebResourceRequest {
        private val parsed: Uri = Uri.parse(url)

        override fun getUrl(): Uri = parsed

        override fun isForMainFrame(): Boolean = mainFrame

        override fun isRedirect(): Boolean = redirect

        override fun hasGesture(): Boolean = gesture

        override fun getMethod(): String = httpMethod

        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    private class RecordingView(
        context: Context,
        private val events: MutableList<String>,
    ) : PreviewWebView(context) {
        override fun loadUrl(url: String) {
            events += "load:$url"
        }

        override fun clearCache(includeDiskFiles: Boolean) {
            events += "clearCache:$includeDiskFiles"
            super.clearCache(includeDiskFiles)
        }

        override fun onPause() {
            events += "pause"
            super.onPause()
        }

        override fun onResume() {
            events += "resume"
            super.onResume()
        }

        override fun destroy() {
            events += "destroy"
            super.destroy()
        }
    }

    @Before
    fun resetStores() {
        ShadowCookieManager.resetCookies()
        val db = WebViewDatabase.getInstance(context)
        @Suppress("DEPRECATION")
        db.clearHttpAuthUsernamePassword()
        shadowOf(db).resetClearFormData()
    }

    @After
    fun cleanStores() {
        ShadowCookieManager.resetCookies()
    }

    // ServiceWorkerController isolation

    @Test
    fun `create configures ServiceWorkerController with file and content access off and origin-gated client`() {
        val host = FakeHost()
        val serviceWorkers = FakeServiceWorkerControl()
        val allowedResponse = WebResourceResponse(
            "application/javascript",
            "utf-8",
            200,
            "OK",
            emptyMap(),
            ByteArrayInputStream("self.addEventListener('fetch', function() {});".toByteArray()),
        )
        val passed = mutableListOf<String>()
        val view = PreviewWebViews.create(
            context = context,
            host = host,
            passThrough = { req ->
                passed += req.url.toString()
                allowedResponse
            },
            scripts = FakeDocumentStartScripts(),
            serviceWorkers = serviceWorkers,
        )

        val configured = assertNotNull(serviceWorkers.last)
        assertFalse(configured.allowFileAccess)
        assertFalse(configured.allowContentAccess)
        assertFalse(configured.blockNetworkLoads)

        // On-origin and same-origin blob requests pass through.
        val sameOriginUrl = "${ORIGIN.url}/sw.js"
        assertSame(allowedResponse, configured.client.shouldInterceptRequest(FakeRequest(sameOriginUrl)))
        assertEquals(listOf(sameOriginUrl), passed)
        val sameBlobUrl = "blob:${ORIGIN.url}/worker-id"
        assertSame(allowedResponse, configured.client.shouldInterceptRequest(FakeRequest(sameBlobUrl)))

        // Off-origin, other loopback port, file, content, and foreign blob requests get empty 403.
        val blocked = listOf(
            "https://evil.example.invalid/steal",
            "http://127.0.0.1:${ORIGIN.bridgePort + 1}/other.js",
            "file:///etc/hosts",
            "content://io.github.thewisekd.phopencode.provider/x",
            "blob:https://evil.example.invalid/worker-id",
        )
        blocked.forEach { url ->
            val response = assertNotNull(configured.client.shouldInterceptRequest(FakeRequest(url)), url)
            assertEquals(403, response.statusCode, url)
            assertTrue(response.data.readBytes().isEmpty(), url)
        }
        assertEquals(blocked, host.refused())

        // Once the active preview origin becomes null (e.g. connection lost), even old-origin fetches get 403.
        host.origin = null
        val afterLoss = assertNotNull(configured.client.shouldInterceptRequest(FakeRequest(sameOriginUrl)))
        assertEquals(403, afterLoss.statusCode)
        assertTrue(afterLoss.data.readBytes().isEmpty())

        // Destroying the preview blocks Service Worker network loads and installs a stateless 403 client.
        host.intents.clear()
        PreviewWebViews.clearAndDestroy(view)
        val closedConfig = assertNotNull(serviceWorkers.last)
        assertFalse(closedConfig.allowFileAccess)
        assertFalse(closedConfig.allowContentAccess)
        assertTrue(closedConfig.blockNetworkLoads)
        val afterClose = assertNotNull(closedConfig.client.shouldInterceptRequest(FakeRequest(sameOriginUrl)))
        assertEquals(403, afterClose.statusCode)
        assertTrue(afterClose.data.readBytes().isEmpty())
        assertTrue(host.intents.isEmpty(), "blocking client must not retain or report to the old host")
    }

    @Test
    fun `unsupported ServiceWorkerController destroys the view and throws WebViewTooOld`() {
        val events = mutableListOf<String>()
        val host = FakeHost()
        val failingServiceWorkers = FakeServiceWorkerControl(
            failure = UnsupportedOperationException("no service worker controller"),
        )

        assertFailsWith<WebViewTooOld> {
            PreviewWebViews.create(
                context = context,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = failingServiceWorkers,
                newView = { RecordingView(it, events) },
            )
        }

        assertTrue("destroy" in events)
    }

    // External-link gesture and redirect enforcement

    @Test
    fun `shouldOverrideUrlLoading emits RequestExternal only for main-frame navigations with a user gesture`() {
        val host = FakeHost()
        val view = PreviewWebViews.create(
            context = context,
            host = host,
            scripts = FakeDocumentStartScripts(),
            serviceWorkers = FakeServiceWorkerControl(),
        )
        val client = view.webViewClient as PreviewWebViewClient

        // Main-frame + gesture -> asks confirmation and keeps the WebView on origin.
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest(EXTERNAL_TARGET, mainFrame = true, gesture = true, redirect = false)))
        assertEquals(listOf<PageIntent>(PageIntent.RequestExternal(EXTERNAL_TARGET)), host.intents)

        // Gesture-initiated redirect -> still asks confirmation for the final external URL.
        host.intents.clear()
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest(EXTERNAL_TARGET, mainFrame = true, gesture = true, redirect = true)))
        assertEquals(listOf<PageIntent>(PageIntent.RequestExternal(EXTERNAL_TARGET)), host.intents)

        // Script navigation without gesture -> refused, never prompts.
        host.intents.clear()
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest(EXTERNAL_TARGET, mainFrame = true, gesture = false, redirect = false)))
        assertTrue(host.intents.none { it is PageIntent.RequestExternal })
        assertEquals(listOf(EXTERNAL_TARGET), host.refused())

        // Non-gesture redirect (e.g. automatic server 302) -> refused, never prompts.
        host.intents.clear()
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest(EXTERNAL_TARGET, mainFrame = true, gesture = false, redirect = true)))
        assertTrue(host.intents.none { it is PageIntent.RequestExternal })
        assertEquals(listOf(EXTERNAL_TARGET), host.refused())

        // Subframe even with gesture -> refused, never prompts.
        host.intents.clear()
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest(EXTERNAL_TARGET, mainFrame = false, gesture = true, redirect = false)))
        assertTrue(host.intents.none { it is PageIntent.RequestExternal })
        assertEquals(listOf(EXTERNAL_TARGET), host.refused())

        // Same-origin navigation -> allowed (not overridden).
        host.intents.clear()
        assertFalse(client.shouldOverrideUrlLoading(view, FakeRequest("${ORIGIN.url}/app", mainFrame = true, gesture = false)))
        assertTrue(host.intents.isEmpty())

        // Non-HTTP scheme even with gesture -> refused and reported.
        assertTrue(client.shouldOverrideUrlLoading(view, FakeRequest("intent://scan/#Intent;end", mainFrame = true, gesture = true)))
        assertTrue(host.intents.none { it is PageIntent.RequestExternal })
        assertEquals(listOf("intent://scan/#Intent;end"), host.refused())

        PreviewWebViews.clearAndDestroy(view)
    }

    // Crash-safe pre-session wipe

    @Test
    @Suppress("DEPRECATION")
    fun `create wipes leftover cookies, web storage, HTTP cache and database before loading a fresh session`() {
        val events = mutableListOf<String>()
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setCookie("http://127.0.0.1:40001", "preview_marker=leftover; path=/")
        assertTrue(cookies.hasCookies(), "precondition: stale loopback cookie exists")

        val db = WebViewDatabase.getInstance(context)
        db.setHttpAuthUsernamePassword("127.0.0.1:40001", "preview", "user", "placeholder-pass")
        assertTrue(db.hasHttpAuthUsernamePassword(), "precondition: stale HTTP auth exists")

        val holder = PreviewWebHolder { viewContext, host ->
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                clearWebStorage = { events += "clearWebStorage" },
                newView = { RecordingView(it, events) },
            )
        }
        val state = PageState(
            port = 5173,
            status = PageStatus.Opening,
            origin = ORIGIN,
            load = LoadRequest(1, "${ORIGIN.url}/"),
        )

        holder.sync(context, state)

        val view = assertNotNull(holder.webView)
        assertFalse(cookies.hasCookies(), "stale 127.0.0.1 cookies must be cleared before first load")
        assertNull(cookies.getCookie("http://127.0.0.1:40001"))
        assertTrue(cookies.acceptCookie(), "first-party cookies stay enabled for the new session")
        assertTrue(shadowOf(view).wasClearCacheCalled())
        assertTrue(shadowOf(view).didClearCacheIncludeDiskFiles())
        assertTrue(shadowOf(view).wasClearHistoryCalled())
        assertTrue(shadowOf(view).wasClearFormDataCalled())
        assertFalse(db.hasHttpAuthUsernamePassword(), "database HTTP auth must be cleared")
        assertTrue(shadowOf(db).wasClearFormDataCalled(), "database form data must be cleared")

        val clearCacheIndex = events.indexOf("clearCache:true")
        val clearStorageIndex = events.indexOf("clearWebStorage")
        val loadIndex = events.indexOf("load:${ORIGIN.url}/")
        assertTrue(clearCacheIndex in 0 until loadIndex, "cache wipe must happen before loadUrl: $events")
        assertTrue(clearStorageIndex in 0 until loadIndex, "web storage wipe must happen before loadUrl: $events")

        holder.release()
    }

    // PreviewWebHolder lifecycle (attach/detach and pause/resume)

    @Test
    fun `holder pauses and resumes WebView on detach, attach, lifecycle pause and lifecycle resume`() {
        val events = mutableListOf<String>()
        val holder = PreviewWebHolder { viewContext, host ->
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                newView = { RecordingView(it, events) },
            )
        }
        val state = PageState(
            port = 5173,
            status = PageStatus.Opening,
            origin = ORIGIN,
            load = LoadRequest(1, "${ORIGIN.url}/"),
        )
        holder.sync(context, state)
        val view = assertNotNull(holder.webView)
        events.clear()

        // Attaching while resumed resumes the WebView.
        holder.attach(view, context)
        assertEquals(listOf("resume"), events)

        // Activity pause pauses; activity resume resumes while attached.
        events.clear()
        holder.onPause()
        assertEquals(listOf("pause"), events)
        events.clear()
        holder.onResume()
        assertEquals(listOf("resume"), events)

        // Detaching pauses; activity resume while detached does NOT resume until re-attached.
        events.clear()
        holder.detach(view)
        assertEquals(listOf("pause"), events)
        events.clear()
        holder.onResume()
        assertEquals(emptyList(), events)
        holder.attach(view, context)
        assertEquals(listOf("resume"), events)

        // Attaching while paused keeps the WebView paused until activity resumes.
        events.clear()
        holder.detach(view)
        holder.onPause()
        events.clear()
        holder.attach(view, context)
        assertEquals(listOf("pause"), events)
        events.clear()
        holder.onResume()
        assertEquals(listOf("resume"), events)

        // Release pauses BEFORE destroy, and later detach/pause/resume never touch the destroyed view.
        events.clear()
        holder.release()
        val pauseIndex = events.indexOf("pause")
        val destroyIndex = events.indexOf("destroy")
        assertTrue(pauseIndex in 0 until destroyIndex, "WebView must pause before destroy: $events")

        events.clear()
        holder.detach(view)
        holder.onPause()
        holder.onResume()
        assertEquals(emptyList(), events)
    }
}
