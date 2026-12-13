package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.content.Context
import android.content.pm.ApplicationInfo
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageIntent
import java.lang.ref.WeakReference

/**
 * The one place the preview's WebView is made and unmade (P13.13, D9 option (b)). The app has no
 * other WebView, so the process-wide stores cleared here (cookies, web storage, the HTTP cache) hold
 * the preview's data only.
 *
 * The WebView is isolated:
 * - JavaScript runs, as the dev server's pages need it; nothing of the app is handed to it: no
 *   `addJavascriptInterface`, no message channel, no other bridge.
 * - No file or content access, from the page or from `file:` URLs.
 * - Mixed content is never allowed.
 * - Geolocation is off, and every permission request (camera, microphone, the rest) is denied.
 * - The file chooser and downloads are refused; no pop-up windows.
 * - Form data and passwords are not saved; the autofill service sees nothing of the page.
 * - HTTP authentication and TLS errors are cancelled.
 * - Third-party cookies are refused.
 * - Web contents debugging is on only in a debuggable build of the app, never in a release.
 * - Requests off the bridge's origin are refused before they leave the WebView
 *   ([PreviewWebViewClient] and [PreviewServiceWorkerClient] via [ServiceWorkerController], with
 *   Service Worker file/content access off and network loads blocked when no preview is active).
 * - WebRTC is taken out of every frame before the page's scripts run ([WebRtcBlock]); a system
 *   WebView that cannot do that gets no preview WebView at all ([WebViewTooOld]).
 * - Before a fresh session loads, cookies, web storage, HTTP cache and database are wiped so
 *   crash/LMK leftovers never leak `127.0.0.1` cookies or storage across sessions or servers.
 */
internal object PreviewWebViews {
    /** Tracks the preview WebView that currently owns the process-wide ServiceWorkerController. */
    private class ActiveServiceWorker(
        val owner: WeakReference<WebView>,
        val control: ServiceWorkerControl,
    )

    private var activeServiceWorker: ActiveServiceWorker? = null

    /**
     * A new isolated WebView whose callbacks report to [host]. Main thread.
     *
     * [WebRtcBlock.SCRIPT] is registered in it once, here, and process-wide cookies, web storage,
     * HTTP cache and database are cleared before anything of the new session can load.
     *
     * @param passThrough Answers requests on the origin; see [PreviewWebViewClient].
     * @param scripts Registers the WebRTC block; the Robolectric tests stand in for the system WebView.
     * @param serviceWorkers Configures [ServiceWorkerController]; Robolectric tests stand in for it.
     * @param clearWebStorage Clears [WebStorage]; Robolectric tests record that it ran before load.
     * @param newView Makes the bare view; the instrumented tests record what it is asked to clear.
     * @throws WebViewTooOld when the system WebView cannot run [WebRtcBlock.SCRIPT] at document
     *   start or configure Service Workers; then no WebView is left behind.
     */
    fun create(
        context: Context,
        host: PreviewWebHost,
        passThrough: (WebResourceRequest) -> WebResourceResponse? = { null },
        scripts: DocumentStartScripts = SystemDocumentStartScripts,
        serviceWorkers: ServiceWorkerControl = SystemServiceWorkerControl,
        clearWebStorage: () -> Unit = { WebStorage.getInstance().deleteAllData() },
        newView: (Context) -> PreviewWebView = ::PreviewWebView,
    ): PreviewWebView {
        if (!scripts.supported) throw WebViewTooOld()
        WebView.setWebContentsDebuggingEnabled(webContentsDebugging(context))
        val view = newView(context)
        try {
            try {
                scripts.add(view, WebRtcBlock.SCRIPT, WebRtcBlock.ORIGIN_RULES)
            } catch (unsupported: UnsupportedOperationException) {
                throw WebViewTooOld(unsupported)
            }
            // Crash/LMK leftovers from an earlier preview (especially 127.0.0.1 cookies, which are not
            // port-scoped) are wiped before anything of the new session loads (P16.2).
            clearData(view, clearWebStorage)
            try {
                serviceWorkers.configure(
                    allowFileAccess = false,
                    allowContentAccess = false,
                    blockNetworkLoads = false,
                    client = PreviewServiceWorkerClient(host, passThrough),
                )
            } catch (unsupported: UnsupportedOperationException) {
                throw WebViewTooOld(unsupported)
            }
            activeServiceWorker = ActiveServiceWorker(WeakReference(view), serviceWorkers)
            isolate(view.settings)
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            // The page's history and form state never go into the activity's saved state.
            view.isSaveEnabled = false
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(view, false)
            }
            view.webViewClient = PreviewWebViewClient(host, passThrough)
            view.webChromeClient = PreviewChromeClient(host)
            view.setDownloadListener(PreviewDownloads(host))
            view.onPull = host::pulled
            view.onPullRelease = { host.send(PageIntent.Reload) }
            return view
        } catch (failure: RuntimeException) {
            runCatching { blockServiceWorkersIfOwner(view) }
            runCatching { view.destroy() }
            throw failure
        }
    }

    /** Whether the WebView may be debugged: only when the app itself is a debuggable build. */
    fun webContentsDebugging(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    @Suppress("DEPRECATION")
    private fun isolate(settings: WebSettings) = with(settings) {
        javaScriptEnabled = true
        // Dev servers' pages keep state in localStorage; it is cleared when the preview closes.
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setGeolocationEnabled(false)
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        saveFormData = false
    }

    /**
     * Clears what the preview left: [view]'s history, the HTTP cache, form data, TLS choices, every
     * cookie, all web storage, and saved HTTP authentication. Main thread.
     */
    @Suppress("DEPRECATION")
    fun clearData(
        view: WebView,
        clearWebStorage: () -> Unit = { WebStorage.getInstance().deleteAllData() },
    ) {
        view.stopLoading()
        view.clearHistory()
        view.clearCache(true)
        view.clearFormData()
        view.clearSslPreferences()
        view.clearMatches()
        clearWebStorage()
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            removeSessionCookies(null)
            flush()
        }
        WebViewDatabase.getInstance(view.context).apply {
            clearHttpAuthUsernamePassword()
            clearFormData()
        }
    }

    /** Blocks Service Worker network loads if [view] owns the preview, clears data and destroys [view]. Main thread. */
    fun clearAndDestroy(view: WebView) {
        try {
            blockServiceWorkersIfOwner(view)
        } finally {
            try {
                clearData(view)
            } finally {
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
            }
        }
    }

    private fun blockServiceWorkersIfOwner(view: WebView) {
        val active = activeServiceWorker ?: return
        val owner = active.owner.get()
        if (owner != null && owner !== view) return
        activeServiceWorker = null
        active.control.configure(
            allowFileAccess = false,
            allowContentAccess = false,
            blockNetworkLoads = true,
            client = BlockingServiceWorkerClient,
        )
    }
}

/**
 * Configures the process-wide [ServiceWorkerController] (P16.2). The system WebView's own is
 * [SystemServiceWorkerControl]; the Robolectric tests stand in for it because Robolectric has no
 * shadow for [ServiceWorkerController].
 */
internal interface ServiceWorkerControl {
    fun configure(
        allowFileAccess: Boolean,
        allowContentAccess: Boolean,
        blockNetworkLoads: Boolean,
        client: ServiceWorkerClient,
    )
}

/** The system WebView's [ServiceWorkerController]. */
internal object SystemServiceWorkerControl : ServiceWorkerControl {
    override fun configure(
        allowFileAccess: Boolean,
        allowContentAccess: Boolean,
        blockNetworkLoads: Boolean,
        client: ServiceWorkerClient,
    ) {
        val controller = ServiceWorkerController.getInstance()
        val settings = controller.serviceWorkerWebSettings
        settings.allowFileAccess = allowFileAccess
        settings.allowContentAccess = allowContentAccess
        if (blockNetworkLoads) {
            settings.blockNetworkLoads = true
            controller.setServiceWorkerClient(client)
        } else {
            controller.setServiceWorkerClient(client)
            settings.blockNetworkLoads = false
        }
    }
}

/**
 * Registers scripts that run at document start in a WebView. The system WebView's own, through
 * androidx.webkit, is [SystemDocumentStartScripts]; the Robolectric tests stand in for it, since
 * Robolectric has no WebView to ask.
 */
internal interface DocumentStartScripts {
    /** Whether the system WebView runs scripts at document start. */
    val supported: Boolean

    /**
     * Registers [script] in [view] for every frame whose origin matches [originRules]. Main thread,
     * and only when [supported]; throws [UnsupportedOperationException] or [WebViewTooOld] if not.
     */
    fun add(view: WebView, script: String, originRules: Set<String>)
}

/** The system WebView's document start scripts. */
internal object SystemDocumentStartScripts : DocumentStartScripts {
    override val supported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    override fun add(view: WebView, script: String, originRules: Set<String>) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(view, script, originRules)
        } else {
            throw WebViewTooOld()
        }
    }
}

/** The system WebView cannot run [WebRtcBlock.SCRIPT] ahead of a page, so no preview WebView is made. */
internal class WebViewTooOld(cause: Throwable? = null) :
    IllegalStateException("The system WebView cannot run scripts at document start", cause)
