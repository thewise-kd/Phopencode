package io.github.thewisekd.phopencode.feature.preview.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffStore
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.navigation.LegacyChat
import io.github.thewisekd.phopencode.core.navigation.PreviewRoute
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageEvent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PagePresenter
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsEvent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsPresenter
import io.github.thewisekd.phopencode.feature.preview.logic.contract.Presenter
import io.github.thewisekd.phopencode.feature.preview.ui.page.PageScreen
import io.github.thewisekd.phopencode.feature.preview.ui.ports.PortsScreen
import kotlinx.coroutines.CoroutineScope
import org.koin.core.parameter.parametersOf
import org.koin.mp.KoinPlatform

/**
 * The live preview's screens, one destination per [PreviewRoute]. The app's NavHost calls this; a
 * new screen of the feature is added here only.
 *
 * Each screen gets its presenter from `previewModule`; the graph turns the presenters' one-time
 * events into navigation, and the screens never see [navController]:
 * - The port picker opens `PreviewRoute.Page(port)` above itself, so going back returns to the
 *   list, and goes back when closed.
 * - The page goes back when closed. [PageScreen] opens external links on confirmation.
 *
 * The page presenter lives as long as its back stack entry: across rotation, so the viewport and
 * the console hold, and no longer, so its scope's end closes the tunnel and the bridge.
 */
fun NavGraphBuilder.previewGraph(navController: NavController) {
    composable<PreviewRoute.Ports> { entry ->
        previewChat(navController, entry)
        val route = entry.toRoute<PreviewRoute.Ports>()
        val ports = rememberPresenter<PortsPresenter>(route)
        CollectEvents(ports) { event ->
            when (event) {
                is PortsEvent.OpenPage -> navController.navigate(PreviewRoute.Page(event.port))
                PortsEvent.Close -> navController.popBackStack()
            }
        }
        val state by ports.state.collectAsStateWithLifecycle()
        PortsScreen(route, state, ports::onIntent)
    }
    composable<PreviewRoute.Page> { entry ->
        val target = previewChat(navController, entry)
        val route = entry.toRoute<PreviewRoute.Page>()
        val page = rememberPresenter<PagePresenter>(route)
        CollectEvents(page) { event ->
            if (event == PageEvent.Close && navController.currentBackStackEntry === entry) navController.popBackStack()
        }
        val state by page.state.collectAsStateWithLifecycle()
        PageScreen(
            route, state, page::onIntent, page::decide,
            onSend = target?.let { chat -> { payload -> chat.send(navController, entry, payload) } },
        )
    }
}

/** Bind once at the picker (or a directly opened page), before opening a tunnel. Never search
 * through a session list for an older chat, or acquire a new connection scope on rotation. */
@Composable
private fun previewChat(nav: NavController, entry: NavBackStackEntry): PreviewChat? {
    if (nav.currentBackStackEntry !== entry) return null
    val previous = nav.previousBackStackEntry
    val picker = previous?.takeIf { it.destination.hasRoute<PreviewRoute.Ports>() }
    val target = viewModel<PreviewChat>(viewModelStoreOwner = picker ?: entry) {
        PreviewChat(KoinPlatform.getKoin().getOrNull(), previous)
    }
    return target.takeIf { it.available }
}

internal class PreviewChat(private val store: ChatHandoffStore?, previous: NavBackStackEntry?) : ViewModel() {
    private val sessionId = when {
        previous == null -> null
        previous.destination.hasRoute<ChatRoute.Chat>() -> previous.toRoute<ChatRoute.Chat>().sessionId
        previous.destination.hasRoute<LegacyChat>() -> previous.toRoute<LegacyChat>().sessionId
        else -> null
    }
    private val chatDestinationId = previous?.destination?.id
    private val chatId = previous?.id
    private val scope = store?.scope()
    val available: Boolean get() = sessionId != null && scope != null && scope === store?.scope()

    /** Main thread, including after encoding. Check the actual entries, not just their routes. */
    fun send(nav: NavController, page: NavBackStackEntry, payload: ChatHandoffPayload): Boolean {
        val destinationId = chatDestinationId
        if (store == null || sessionId == null || destinationId == null || nav.currentBackStackEntry !== page ||
            page.lifecycle.currentState != Lifecycle.State.RESUMED ||
            runCatching { nav.getBackStackEntry(destinationId).id }.getOrNull() != chatId
        ) {
            payload.image?.close()
            return false
        }
        if (!store.offer(sessionId, payload, scope)) return false
        val popped = try {
            nav.popBackStack(destinationId, inclusive = false)
        } catch (_: IllegalStateException) {
            false
        }
        if (popped) return true
        store.clear(sessionId, scope)
        return false
    }
}

/** Keeps a presenter, and the scope it runs in, for as long as its back stack entry lives. */
private class PresenterHolder<P : Any>(create: (CoroutineScope) -> P) : ViewModel() {
    val presenter: P = create(viewModelScope)
}

/**
 * The presenter of the destination showing [route], from Koin with the parameters `previewModule`
 * expects: the route and the scope of the destination's view model. It survives configuration
 * changes and stops when the destination leaves the back stack, which cancels whatever it runs.
 *
 * Koin is the one the app started, looked up when the presenter is made. Compose's `getKoin()` is
 * not used: it can keep a Koin that was stopped since, as Robolectric tests stop and start it.
 */
@Composable
private inline fun <reified P : Any> rememberPresenter(route: PreviewRoute): P {
    val holder = viewModel<PresenterHolder<P>>(key = P::class.java.name) {
        PresenterHolder { scope -> KoinPlatform.getKoin().get<P> { parametersOf(route, scope) } }
    }
    return holder.presenter
}

/** Delivers [presenter]'s one-time events while the destination is at least started. */
@Composable
private fun <E> CollectEvents(presenter: Presenter<*, *, E>, onEvent: suspend (E) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val handle by rememberUpdatedState(onEvent)
    LaunchedEffect(presenter, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            presenter.events.collect { handle(it) }
        }
    }
}
