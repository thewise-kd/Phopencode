package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import io.github.thewisekd.phopencode.feature.preview.logic.contract.LoadError
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageState
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageStatus
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import io.github.thewisekd.phopencode.feature.preview.ui.page.viewport.ViewportSettings

private const val LOADED = 100

/**
 * Keeps the preview's WebView for as long as the page's destination is on the back stack, so a
 * rotation keeps the page, its history and its storage, and nothing longer.
 *
 * - The WebView is made on the first [PageState.load] and loads each new [io.github.thewisekd.phopencode.feature.preview.logic.contract.LoadRequest.id] once.
 * - A system WebView that cannot block WebRTC ([WebViewTooOld]) gets no WebView, loads nothing,
 *   sets [webViewTooOld] for the screen and sends [PageIntent.WebViewTooOld] so the loopback
 *   bridge and SSH tunnel close at once.
 * - [attach]/[detach] and activity lifecycle [onResume]/[onPause] call [WebView.onResume] and
 *   [WebView.onPause] so backgrounded or detached preview pages do not keep running timers/media.
 * - [PageStatus.Closed], or the destination leaving the back stack ([onCleared]), clears the
 *   WebView's data and destroys it ([release]). Leaving also tells the page logic to close, which
 *   closes the bridge and the tunnel; that is a no-op if it closed already.
 * - A dead renderer destroys the WebView the same way and reports a network failure. The request it
 *   was loading is not replayed: only the next new load request makes a new WebView.
 *
 * The WebView's context is a [MutableContextWrapper] around the activity while it is on screen and
 * around the application in between ([attach], [detach]), so the kept WebView never holds an old
 * activity.
 *
 * Main thread, but for [send] and [origin], which the WebView's network thread uses.
 *
 * @param create Makes the WebView; the instrumented tests serve pages from memory through it.
 */
internal class PreviewWebHolder(
    private val create: (Context, PreviewWebHost) -> PreviewWebView = { context, host ->
        PreviewWebViews.create(context, host)
    },
) : ViewModel(), PreviewWebHost {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    override var origin: PreviewOrigin? = null
        private set

    @Volatile
    private var decider: (String) -> NavigationDecision = { NavigationDecision.Refuse }
    private var sink: (PageIntent) -> Unit = {}
    private var loadedId: Long? = null
    private var loadedOrigin: PreviewOrigin? = null
    private var attached = false
    private var resumed = true

    /** The WebView, once a load was asked for; null before, after [release] and after its renderer died. */
    var webView: PreviewWebView? by mutableStateOf(null)
        private set

    /**
     * The system WebView cannot block WebRTC ahead of the page ([WebViewTooOld]), so no WebView was
     * made and nothing was loaded; the screen says so in the WebView's place.
     */
    var webViewTooOld: Boolean by mutableStateOf(false)
        private set

    /** The main frame's load progress, 0..100. */
    var progress: Int by mutableIntStateOf(LOADED)
        private set

    /** How far the page is pulled down, 0..1. */
    var pull: Float by mutableFloatStateOf(0f)
        private set

    /** Takes the page logic's latest origin, intents and navigation policy. */
    fun bind(origin: PreviewOrigin?, onIntent: (PageIntent) -> Unit, decide: (String) -> NavigationDecision) {
        this.origin = origin
        sink = onIntent
        decider = decide
    }

    /** Brings the WebView in line with [state]: makes it, loads a new request, or releases it. */
    fun sync(context: Context, state: PageState) {
        if (state.status == PageStatus.Closed) {
            release()
            return
        }
        if (state.status == PageStatus.ConnectionLost) {
            destroyWebView()
            return
        }
        if (webViewTooOld) return
        val load = state.load ?: return
        if (load.id == loadedId) return
        if (state.origin != null && loadedOrigin != null && state.origin != loadedOrigin) {
            destroyWebView()
        }
        loadedId = load.id
        val view = webView ?: newWebView(context) ?: return
        loadedOrigin = state.origin
        progress = 0
        // A user agent takes effect on the next load only, so the mode is set before each one.
        ViewportSettings.apply(view.settings, state.viewport, context)
        view.loadUrl(load.url)
    }

    /**
     * A new WebView, kept as [webView]; null, with [webViewTooOld] set and [PageIntent.WebViewTooOld]
     * sent to the presenter, when the system WebView cannot isolate the preview.
     */
    private fun newWebView(context: Context): PreviewWebView? = try {
        create(MutableContextWrapper(context), this).also {
            webView = it
            webViewTooOld = false
            if (!resumed) it.onPause()
        }
    } catch (_: WebViewTooOld) {
        webViewTooOld = true
        send(PageIntent.WebViewTooOld)
        null
    }

    /** [view], ready to go on screen in [context]: off any old parent, on [context], and resumed when active. */
    fun attach(view: View, context: Context): View {
        (view.parent as? ViewGroup)?.removeView(view)
        (view.context as? MutableContextWrapper)?.baseContext = context
        val current = webView
        if (current != null && view === current) {
            attached = true
            if (resumed) current.onResume() else current.onPause()
        }
        return view
    }

    /** [view] left the screen: paused, off its parent, and on the application, so no activity is kept. */
    fun detach(view: View) = detachView(view, pause = true)

    private fun detachView(view: View, pause: Boolean) {
        val current = webView
        if (current != null && view === current) {
            attached = false
            if (pause) current.onPause()
        }
        (view.parent as? ViewGroup)?.removeView(view)
        (view.context as? MutableContextWrapper)?.let { it.baseContext = it.baseContext.applicationContext }
    }

    /** The host activity or destination paused: pause the active WebView. */
    fun onPause() {
        resumed = false
        webView?.onPause()
    }

    /** The host activity or destination resumed: resume the active WebView while attached. */
    fun onResume() {
        resumed = true
        val current = webView ?: return
        if (attached) current.onResume()
    }

    /** Clears the WebView's data and destroys it, and forgets the last load. Idempotent. */
    fun release() {
        loadedId = null
        loadedOrigin = null
        webViewTooOld = false
        destroyWebView()
    }

    /**
     * Detaches (and pauses while alive) the WebView, clears its data and destroys it, keeping the
     * last load's id so that only a new load request makes a new WebView.
     */
    private fun destroyWebView(pause: Boolean = true) {
        val view = webView ?: return
        detachView(view, pause = pause)
        webView = null
        loadedOrigin = null
        progress = LOADED
        pull = 0f
        PreviewWebViews.clearAndDestroy(view)
    }

    override fun onCleared() {
        release()
        sink(PageIntent.Close)
        sink = {}
        decider = { NavigationDecision.Refuse }
        origin = null
    }

    override fun decide(url: String): NavigationDecision = decider(url)

    override fun send(intent: PageIntent) {
        if (Looper.myLooper() == Looper.getMainLooper()) sink(intent) else main.post { sink(intent) }
    }

    override fun progress(percent: Int) {
        progress = percent.coerceIn(0, LOADED)
    }

    override fun pulled(fraction: Float) {
        pull = fraction
    }

    override fun renderGone(view: WebView) {
        if (view !== webView) {
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            return
        }
        // The last load stays remembered: replaying it on a new WebView by itself could loop on a
        // page that keeps killing its renderer. The user's reload brings a new load request.
        // Never invoke onPause() on a WebView whose renderer process has already exited.
        destroyWebView(pause = false)
        sink(PageIntent.LoadFailed(LoadError.Network))
    }
}
