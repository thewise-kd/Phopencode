package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleKind
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ExternalLink
import io.github.thewisekd.phopencode.feature.preview.logic.contract.LoadError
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowCookieManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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

    private data class LoadSample(val viewIndex: Int, val url: String, val hasCookies: Boolean)

    private class RecordingView(
        context: Context,
        private val events: MutableList<String>,
        private val onLoadUrl: (String) -> Unit = {},
    ) : PreviewWebView(context) {
        override fun loadUrl(url: String) {
            onLoadUrl(url)
            events += "load:$url"
        }

        override fun clearCache(includeDiskFiles: Boolean) {
            events += "clearCache:$includeDiskFiles"
            super.clearCache(includeDiskFiles)
        }

        override fun clearHistory() {
            events += "clearHistory"
            super.clearHistory()
        }

        override fun clearFormData() {
            events += "clearFormData"
            super.clearFormData()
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
    fun `stale host origin after bridge close or connection loss is refused by ServiceWorkerClient and WebViewClient`() {
        val host = FakeHost(origin = ORIGIN)
        val serviceWorkers = FakeServiceWorkerControl()
        val passed = mutableListOf<String>()
        val view = PreviewWebViews.create(
            context = context,
            host = host,
            passThrough = { req ->
                passed += req.url.toString()
                WebResourceResponse("text/plain", "utf-8", 200, "OK", emptyMap(), ByteArrayInputStream("ok".toByteArray()))
            },
            scripts = FakeDocumentStartScripts(),
            serviceWorkers = serviceWorkers,
        )
        val swClient = assertNotNull(serviceWorkers.last).client
        val webClient = view.webViewClient as PreviewWebViewClient

        val swUrl = "${ORIGIN.url}/sw.js"
        val pageUrl = "${ORIGIN.url}/index.html"
        // Simulate both connection loss (an open presenter with cleared origin returns AskExternal)
        // and bridge close / WebViewTooOld (presenter returns Refuse) synchronously before Compose
        // SideEffect clears host.origin.
        val cases: List<Pair<String, (String) -> NavigationDecision>> = listOf(
            "connection lost (AskExternal)" to { url: String -> NavigationDecision.AskExternal(ExternalLink(url)) },
            "bridge closed (Refuse)" to { _: String -> NavigationDecision.Refuse },
        )
        cases.forEach { (label, decision) ->
            passed.clear()
            host.intents.clear()
            host.decision = decision
            assertEquals(ORIGIN, host.origin, "$label: precondition host.origin is still stale")

            val swResponse = assertNotNull(swClient.shouldInterceptRequest(FakeRequest(swUrl)), label)
            assertEquals(403, swResponse.statusCode, label)
            assertTrue(swResponse.data.readBytes().isEmpty(), label)

            val webResponse = assertNotNull(webClient.shouldInterceptRequest(view, FakeRequest(pageUrl)), label)
            assertEquals(403, webResponse.statusCode, label)
            assertTrue(webResponse.data.readBytes().isEmpty(), label)

            assertTrue(passed.isEmpty(), "$label: stale origin must never pass requests through")
            assertEquals(listOf(swUrl, pageUrl), host.refused(), label)
        }

        PreviewWebViews.clearAndDestroy(view)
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

    @Test
    fun `create destroys the WebView if pre-session wipe throws`() {
        val events = mutableListOf<String>()
        val host = FakeHost()

        assertFailsWith<IllegalStateException> {
            PreviewWebViews.create(
                context = context,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                clearWebStorage = { throw IllegalStateException("storage unavailable") },
                newView = { RecordingView(it, events) },
            )
        }

        assertTrue("destroy" in events, "leaked WebView must be destroyed when clearData throws: $events")
    }

    @Test
    fun `failed pre-session wipe stops the holder and signals bridge and tunnel shutdown once`() {
        val events = mutableListOf<String>()
        val sent = mutableListOf<PageIntent>()
        val holder = PreviewWebHolder { viewContext, host ->
            events += "create"
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                clearWebStorage = {
                    events += "wipe"
                    throw IllegalStateException("storage unavailable")
                },
                newView = { RecordingView(it, events) },
            )
        }
        holder.bind(ORIGIN, { sent += it }, { NavigationDecision.Allow })
        val state = PageState(port = 5173, status = PageStatus.Opening, origin = ORIGIN, load = LoadRequest(1, "${ORIGIN.url}/"))

        holder.sync(context, state)
        holder.sync(context, state.copy(load = LoadRequest(2, "${ORIGIN.url}/")))

        assertNull(holder.webView)
        assertTrue(holder.startupFailed)
        assertFalse(holder.webViewTooOld)
        assertEquals(1, events.count { it == "create" })
        assertEquals(1, events.count { it == "wipe" })
        assertEquals(1, events.count { it == "destroy" })
        assertTrue(events.none { it.startsWith("load:") })
        assertEquals(listOf<PageIntent>(PageIntent.WebViewTooOld), sent)
    }

    @Test
    fun `fatal WebView startup errors propagate`() {
        val holder = PreviewWebHolder { _, _ -> throw LinkageError() }
        val state = PageState(port = 5173, status = PageStatus.Opening, origin = ORIGIN, load = LoadRequest(1, "${ORIGIN.url}/"))

        assertFailsWith<LinkageError> { holder.sync(context, state) }
    }

    @Test
    fun `clearAndDestroy still clears data and destroys WebView if ServiceWorkerController shutdown throws`() {
        val events = mutableListOf<String>()
        val host = FakeHost()
        var configureCalls = 0
        val failingOnTeardown = object : ServiceWorkerControl {
            override fun configure(
                allowFileAccess: Boolean,
                allowContentAccess: Boolean,
                blockNetworkLoads: Boolean,
                client: ServiceWorkerClient,
            ) {
                configureCalls++
                if (blockNetworkLoads) throw IllegalStateException("controller teardown failed")
            }
        }
        val view = PreviewWebViews.create(
            context = context,
            host = host,
            scripts = FakeDocumentStartScripts(),
            serviceWorkers = failingOnTeardown,
            newView = { RecordingView(it, events) },
        )
        val cookies = CookieManager.getInstance()
        cookies.setCookie(ORIGIN.url, "session=1; path=/")
        assertTrue(cookies.hasCookies(), "precondition: cookie stored")
        events.clear()

        assertFailsWith<IllegalStateException> {
            PreviewWebViews.clearAndDestroy(view)
        }

        assertEquals(2, configureCalls)
        assertFalse(cookies.hasCookies(), "cookies must still be cleared when SW teardown throws")
        assertTrue("clearCache:true" in events, "cache must still be cleared: $events")
        assertTrue("clearHistory" in events, "history must still be cleared: $events")
        assertTrue("clearFormData" in events, "form data must still be cleared: $events")
        assertTrue("destroy" in events, "WebView must still be destroyed: $events")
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

    // Robolectric's default WebViewDatabase never stores HTTP auth credentials.
    @Implements(WebViewDatabase::class)
    class DatabaseShadow {
        companion object {
            lateinit var database: WebViewDatabase

            @JvmStatic
            @Implementation
            fun getInstance(context: Context): WebViewDatabase = database
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private class TestDatabase : WebViewDatabase() {
        private var credentials: Array<String>? = null
        private var formData = true

        override fun setHttpAuthUsernamePassword(host: String, realm: String, username: String, password: String) {
            credentials = arrayOf(username, password)
        }

        override fun getHttpAuthUsernamePassword(host: String, realm: String): Array<String>? = credentials
        override fun hasHttpAuthUsernamePassword() = credentials != null
        override fun clearHttpAuthUsernamePassword() { credentials = null }
        override fun hasFormData() = formData
        override fun clearFormData() { formData = false }
        override fun hasUsernamePassword() = false
        override fun clearUsernamePassword() = Unit
    }

    @Test
    @Config(shadows = [DatabaseShadow::class])
    @Suppress("DEPRECATION")
    fun `create wipes leftover cookies, web storage, HTTP cache and database before loading a fresh session`() {
        val events = mutableListOf<String>()
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setCookie("http://127.0.0.1:40001", "preview_marker=leftover; path=/")
        assertTrue(cookies.hasCookies(), "precondition: stale loopback cookie exists")

        val db = TestDatabase()
        DatabaseShadow.database = db
        db.setHttpAuthUsernamePassword("127.0.0.1:40001", "preview", "user", "placeholder-pass")
        assertTrue(db.hasHttpAuthUsernamePassword(), "precondition: stale HTTP auth exists")
        assertTrue(db.hasFormData(), "precondition: stale form data exists")

        var hadCookiesAtLoad: Boolean? = null
        var cookieAtLoad: String? = "unset"
        var hadHttpAuthAtLoad: Boolean? = null
        var hadFormDataAtLoad: Boolean? = null
        var clearCacheCalledAtLoad: Boolean? = null
        var clearWebStorageCalledAtLoad: Boolean? = null

        val holder = PreviewWebHolder { viewContext, host ->
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                clearWebStorage = { events += "clearWebStorage" },
                newView = {
                    RecordingView(it, events) {
                        hadCookiesAtLoad = cookies.hasCookies()
                        cookieAtLoad = cookies.getCookie("http://127.0.0.1:40001")
                        hadHttpAuthAtLoad = db.hasHttpAuthUsernamePassword()
                        hadFormDataAtLoad = db.hasFormData()
                        clearCacheCalledAtLoad = "clearCache:true" in events
                        clearWebStorageCalledAtLoad = "clearWebStorage" in events
                    }
                },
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
        assertEquals(false, hadCookiesAtLoad, "stale 127.0.0.1 cookies must already be cleared when loadUrl runs")
        assertNull(cookieAtLoad, "stale loopback cookie must be null when loadUrl runs")
        assertEquals(false, hadHttpAuthAtLoad, "database HTTP auth must already be cleared when loadUrl runs")
        assertEquals(false, hadFormDataAtLoad, "database form data must already be cleared when loadUrl runs")
        assertEquals(true, clearCacheCalledAtLoad, "HTTP cache must already be cleared when loadUrl runs")
        assertEquals(true, clearWebStorageCalledAtLoad, "web storage must already be cleared when loadUrl runs")
        assertFalse(cookies.hasCookies(), "stale 127.0.0.1 cookies must be cleared before first load")
        assertNull(cookies.getCookie("http://127.0.0.1:40001"))
        assertTrue(cookies.acceptCookie(), "first-party cookies stay enabled for the new session")
        assertTrue(shadowOf(view).wasClearCacheCalled())
        assertTrue(shadowOf(view).didClearCacheIncludeDiskFiles())
        assertTrue(shadowOf(view).wasClearHistoryCalled())
        assertTrue(shadowOf(view).wasClearFormDataCalled())
        assertFalse(db.hasHttpAuthUsernamePassword(), "database HTTP auth must be cleared")
        assertFalse(db.hasFormData(), "database form data must be cleared")

        val clearCacheIndex = events.indexOf("clearCache:true")
        val clearStorageIndex = events.indexOf("clearWebStorage")
        val loadIndex = events.indexOf("load:${ORIGIN.url}/")
        assertTrue(clearCacheIndex in 0 until loadIndex, "cache wipe must happen before loadUrl: $events")
        assertTrue(clearStorageIndex in 0 until loadIndex, "web storage wipe must happen before loadUrl: $events")

        holder.release()
    }

    @Test
    fun `reconnecting after connection loss or to a new bridge origin recreates WebView and wipes cookies`() {
        val events = mutableListOf<String>()
        val cookies = CookieManager.getInstance()
        val loadSamples = mutableListOf<LoadSample>()
        var created = 0
        val holder = PreviewWebHolder { viewContext, host ->
            val viewIndex = ++created
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                clearWebStorage = { events += "clearWebStorage:$viewIndex" },
                newView = {
                    RecordingView(it, events) { url ->
                        loadSamples += LoadSample(viewIndex, url, cookies.hasCookies())
                    }
                },
            )
        }
        val firstOrigin = PreviewOrigin(41234)
        val secondOrigin = PreviewOrigin(41235)

        // Initial load creates view #1.
        holder.sync(
            context,
            PageState(port = 5173, status = PageStatus.Opening, origin = firstOrigin, load = LoadRequest(1, "${firstOrigin.url}/")),
        )
        val firstView = assertNotNull(holder.webView)
        assertEquals(1, created)
        assertEquals(1, loadSamples.size)
        assertEquals(LoadSample(1, "${firstOrigin.url}/", hasCookies = false), loadSamples.last())

        // Same-origin reload reuses view #1 without recreating it.
        holder.sync(
            context,
            PageState(port = 5173, status = PageStatus.Opening, origin = firstOrigin, load = LoadRequest(2, "${firstOrigin.url}/page2")),
        )
        assertSame(firstView, holder.webView)
        assertEquals(1, created)
        assertEquals(2, loadSamples.size)
        assertEquals(LoadSample(1, "${firstOrigin.url}/page2", hasCookies = false), loadSamples.last())

        // ConnectionLost destroys view #1 so a reconnect creates view #2 and runs pre-session wipe.
        cookies.setCookie(firstOrigin.url, "session=from-first; path=/")
        assertTrue(cookies.hasCookies())
        holder.sync(context, PageState(port = 5173, status = PageStatus.ConnectionLost, origin = null, load = null))
        assertNull(holder.webView)
        assertFalse(cookies.hasCookies(), "connection loss must wipe cookies")
        assertEquals(2, loadSamples.size)

        // Even if a stale cookie appeared before reconnect, opening the new session wipes before loadUrl.
        cookies.setCookie(firstOrigin.url, "session=leftover; path=/")
        assertTrue(cookies.hasCookies())
        holder.sync(
            context,
            PageState(port = 5173, status = PageStatus.Opening, origin = firstOrigin, load = LoadRequest(3, "${firstOrigin.url}/reconnect")),
        )
        val secondView = assertNotNull(holder.webView)
        assertNotEquals(firstView, secondView)
        assertEquals(2, created)
        assertEquals(3, loadSamples.size, "reconnect after ConnectionLost must invoke loadUrl on view #2")
        assertEquals(
            LoadSample(2, "${firstOrigin.url}/reconnect", hasCookies = false),
            loadSamples.last(),
            "reconnect after ConnectionLost must wipe cookies before loadUrl",
        )

        // Direct origin change without seeing ConnectionLost also recreates the WebView and wipes cookies.
        cookies.setCookie(firstOrigin.url, "session=from-second; path=/")
        assertTrue(cookies.hasCookies())
        holder.sync(
            context,
            PageState(port = 5173, status = PageStatus.Opening, origin = secondOrigin, load = LoadRequest(4, "${secondOrigin.url}/")),
        )
        val thirdView = assertNotNull(holder.webView)
        assertNotEquals(secondView, thirdView)
        assertEquals(3, created)
        assertEquals(4, loadSamples.size, "origin change must invoke loadUrl on view #3")
        assertEquals(
            LoadSample(3, "${secondOrigin.url}/", hasCookies = false),
            loadSamples.last(),
            "origin change must wipe cookies before loadUrl",
        )

        holder.release()
    }

    @Test
    fun `renderGone destroys the dead WebView without calling onPause`() {
        val events = mutableListOf<String>()
        val sent = mutableListOf<PageIntent>()
        val holder = PreviewWebHolder { viewContext, host ->
            PreviewWebViews.create(
                context = viewContext,
                host = host,
                scripts = FakeDocumentStartScripts(),
                serviceWorkers = FakeServiceWorkerControl(),
                newView = { RecordingView(it, events) },
            )
        }
        holder.bind(ORIGIN, { sent += it }, { NavigationDecision.Allow })
        holder.sync(
            context,
            PageState(port = 5173, status = PageStatus.Opening, origin = ORIGIN, load = LoadRequest(1, "${ORIGIN.url}/")),
        )
        val view = assertNotNull(holder.webView)
        holder.attach(view, context)
        events.clear()

        holder.renderGone(view)

        assertNull(holder.webView)
        assertFalse("pause" in events, "renderGone must not call onPause() on a dead WebView: $events")
        assertTrue("destroy" in events, "renderGone must destroy the dead WebView: $events")
        assertEquals(listOf<PageIntent>(PageIntent.LoadFailed(LoadError.Network)), sent)

        // A subsequent Compose onRelease detach for the dead view must not invoke onPause() either.
        events.clear()
        holder.detach(view)
        assertFalse("pause" in events, "detaching a dead view after renderGone must not call onPause(): $events")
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
