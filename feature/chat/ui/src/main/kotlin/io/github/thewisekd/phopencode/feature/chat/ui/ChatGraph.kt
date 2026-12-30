package io.github.thewisekd.phopencode.feature.chat.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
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
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffStore
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.navigation.FilesRoute
import io.github.thewisekd.phopencode.core.navigation.GitRoute
import io.github.thewisekd.phopencode.core.navigation.LegacyChat
import io.github.thewisekd.phopencode.core.navigation.PreviewRoute
import io.github.thewisekd.phopencode.core.navigation.SessionsRoute
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSession
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.Presenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ReasoningPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.StatusPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelineIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.TimelinePresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ToolPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsageEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.UsagePresenter
import io.github.thewisekd.phopencode.feature.chat.logic.form.webUrlHost
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.ActionsPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.BuiltInRun
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FormPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PaletteIntent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PalettePresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PermissionPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.RevertEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.RevertPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SlashWord
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentEvent
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SubagentPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.SwitcherPresenter
import io.github.thewisekd.phopencode.feature.chat.ui.composer.ImageAttachmentReader
import io.github.thewisekd.phopencode.feature.chat.ui.revert.TurnDiffScreen
import io.github.thewisekd.phopencode.feature.chat.ui.subagent.SubagentListScreen
import io.github.thewisekd.phopencode.feature.chat.ui.usage.UsageDetailScreen
import kotlin.reflect.KClass
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.parameter.parametersOf
import org.koin.mp.KoinPlatform

/**
 * The chat screens, one destination per [ChatRoute]. The app's NavHost calls this; a new screen of
 * the feature is added here only.
 *
 * Each destination gets one [ChatSession] and its presenters from `chatModule`, hands each part of
 * the screen its presenter's state and intents, and turns the presenters' one-time events into
 * navigation, or into an intent of another part. The screens never see [navController].
 *
 * - [ChatRoute.Chat]: every part of the chat, with a back arrow when a screen is under it. The
 *   composer's draft goes to the palette as its query; a palette pick comes back to the composer as its new draft and an attachment. Session
 *   actions open a turn's diff or switch to a fork; subagents open their list. The session's
 *   folder opens the files ([FilesRoute.Tree]) and git ([GitRoute.Status]) screens on top, and the
 *   menu's live preview the port list ([PreviewRoute.Ports]).
 *   Sending a draft that starts with a slash word goes to the palette ([PaletteIntent.Submit]), not
 *   the composer; the palette hands back a prompt to send, or a skill to send with the rest of
 *   the draft, both through the composer, or a built-in, which runs here: see [runBuiltIn].
 * - [ChatRoute.Subagents]: the subagent list; a subagent opens its [ChatRoute.ChildSession].
 * - [ChatRoute.ChildSession]: a subagent's timeline, read only, with its way back to the parent.
 * - [ChatRoute.TurnDiff]: one turn's changes and their revert.
 * - [ChatRoute.TokenUsage]: the usage page.
 *
 * Leaving through a status, as for a session the active server does not have, goes back.
 */
fun NavGraphBuilder.chatGraph(navController: NavController) {
    val chat: @Composable (NavBackStackEntry, ChatRoute.Chat) -> Unit = { entry, route ->
        val status = rememberPresenter<StatusPresenter>(route)
        val usage = rememberPresenter<UsagePresenter>(route)
        val timeline = rememberPresenter<TimelinePresenter>(route)
        val reasoning = rememberPresenter<ReasoningPresenter>(route)
        val tool = rememberPresenter<ToolPresenter>(route)
        val composer = rememberPresenter<ComposerPresenter>(route, entry.savedStateHandle)
        val destination = chatDestination(route)
        destination.handoffs?.let { ReceiveHandoff(it, route.sessionId, composer) }
        val picker = rememberLauncherForActivityResult(PickVisualMedia()) { destination.picked(it, composer) }
        val forms = rememberPresenter<FormPresenter>(route)
        val permissions = rememberPresenter<PermissionPresenter>(route)
        val subagents = rememberPresenter<SubagentPresenter>(route)
        val palette = rememberPresenter<PalettePresenter>(route)
        val switcher = rememberPresenter<SwitcherPresenter>(route)
        val actions = rememberPresenter<ActionsPresenter>(route)
        CollectEvents(status) { event ->
            when (event) {
                StatusEvent.Close -> navController.popBackStack()
            }
        }
        CollectEvents(usage) { event ->
            when (event) {
                UsageEvent.OpenDetail -> navController.navigate(ChatRoute.TokenUsage(route.sessionId))
                // The bar has no page to leave.
                UsageEvent.Close -> Unit
            }
        }
        CollectEvents(composer) { event ->
            when (event) {
                ComposerEvent.Sent -> timeline.onIntent(TimelineIntent.JumpToLatest)
            }
        }
        CollectFormEvents(forms)
        CollectEvents(subagents) { navController.onSubagentEvent(it, route) }
        CollectEvents(palette) { event ->
            when (event) {
                is PaletteEvent.Attached -> {
                    composer.onIntent(ComposerIntent.DraftChanged(event.draft))
                    composer.onIntent(ComposerIntent.Attach(event.attachment))
                }
                is PaletteEvent.CommandSent -> {
                    // Only the draft the command was sent from empties; newer text stays.
                    if (composer.state.value.draft == event.from) composer.onIntent(ComposerIntent.DraftChanged(""))
                    timeline.onIntent(TimelineIntent.JumpToLatest)
                }
                is PaletteEvent.RunBuiltIn -> navController.runBuiltIn(event, entry, composer, palette, actions, switcher)
                // The composer sends it only if it still holds the draft the skill came from.
                is PaletteEvent.SendSkill ->
                    composer.onIntent(ComposerIntent.SendSkill(from = event.from, text = event.text, skill = event.skill))
                // Sent only if the composer still holds what was handed over.
                is PaletteEvent.SendPrompt -> if (composer.state.value.draft == event.draft) {
                    composer.onIntent(ComposerIntent.Send)
                }
            }
        }
        CollectEvents(actions) { event ->
            when (event) {
                is ActionsEvent.OpenTurnDiff ->
                    navController.navigate(ChatRoute.TurnDiff(route.sessionId, event.messageId.value))
                is ActionsEvent.OpenSession -> navController.navigate(ChatRoute.Chat(event.sessionId.value)) {
                    popUpTo(entry.destination.id) { inclusive = true }
                }
                ActionsEvent.CompactionStarted -> timeline.onIntent(TimelineIntent.JumpToLatest)
                is ActionsEvent.OpenFiles -> navController.navigate(FilesRoute.Tree(event.directory))
                is ActionsEvent.OpenGit -> navController.navigate(GitRoute.Status(event.directory))
                ActionsEvent.OpenPreview -> navController.navigate(PreviewRoute.Ports)
            }
        }
        ForwardDraft(composer, palette)
        val statusState by status.state.collectAsStateWithLifecycle()
        val usageState by usage.state.collectAsStateWithLifecycle()
        val timelineState by timeline.state.collectAsStateWithLifecycle()
        val reasoningState by reasoning.state.collectAsStateWithLifecycle()
        val toolState by tool.state.collectAsStateWithLifecycle()
        val composerState by composer.state.collectAsStateWithLifecycle()
        val formsState by forms.state.collectAsStateWithLifecycle()
        val permissionsState by permissions.state.collectAsStateWithLifecycle()
        val subagentState by subagents.state.collectAsStateWithLifecycle()
        val paletteState by palette.state.collectAsStateWithLifecycle()
        val switcherState by switcher.state.collectAsStateWithLifecycle()
        val actionsState by actions.state.collectAsStateWithLifecycle()
        ChatScreen(
            route = route,
            status = statusState,
            onStatusIntent = status::onIntent,
            usage = usageState,
            onUsageIntent = usage::onIntent,
            timeline = timelineState,
            onTimelineIntent = timeline::onIntent,
            reasoning = reasoningState,
            onReasoningIntent = reasoning::onIntent,
            tool = toolState,
            onToolIntent = tool::onIntent,
            composer = composerState,
            onComposerIntent = { intent ->
                if (intent == ComposerIntent.PickImage) {
                    destination.pick(composer) { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
                } else {
                    sendThroughPalette(intent, composer, palette)
                }
            },
            forms = formsState,
            onFormIntent = forms::onIntent,
            permissions = permissionsState,
            onPermissionIntent = permissions::onIntent,
            subagents = subagentState,
            onSubagentIntent = subagents::onIntent,
            palette = paletteState,
            onPaletteIntent = palette::onIntent,
            switcher = switcherState,
            onSwitcherIntent = switcher::onIntent,
            actions = actionsState,
            onActionsIntent = actions::onIntent,
            // A chat opened with nothing under it has nowhere to go back to.
            onBack = if (navController.previousBackStackEntry != null) ({ navController.popBackStack() }) else null,
        )
    }
    composable<ChatRoute.Chat> { entry -> chat(entry, entry.toRoute<ChatRoute.Chat>()) }
    // Older saved stacks contain this destination ID. Render in place, including beneath child screens.
    composable<LegacyChat> { entry -> chat(entry, ChatRoute.Chat(entry.toRoute<LegacyChat>().sessionId)) }
    composable<ChatRoute.TokenUsage> { entry ->
        val route = entry.toRoute<ChatRoute.TokenUsage>()
        val usage = rememberPresenter<UsagePresenter>(route)
        CollectEvents(usage) { event ->
            when (event) {
                // Already here.
                UsageEvent.OpenDetail -> Unit
                UsageEvent.Close -> navController.popBackStack()
            }
        }
        val state by usage.state.collectAsStateWithLifecycle()
        UsageDetailScreen(route, state, usage::onIntent)
    }
    composable<ChatRoute.Subagents> { entry ->
        val route = entry.toRoute<ChatRoute.Subagents>()
        val subagents = rememberPresenter<SubagentPresenter>(route)
        CollectEvents(subagents) { navController.onSubagentEvent(it, route) }
        val state by subagents.state.collectAsStateWithLifecycle()
        SubagentListScreen(route, state, subagents::onIntent)
    }
    composable<ChatRoute.ChildSession> { entry ->
        val route = entry.toRoute<ChatRoute.ChildSession>()
        val status = rememberPresenter<StatusPresenter>(route)
        val subagents = rememberPresenter<SubagentPresenter>(route)
        val timeline = rememberPresenter<TimelinePresenter>(route)
        val reasoning = rememberPresenter<ReasoningPresenter>(route)
        val tool = rememberPresenter<ToolPresenter>(route)
        val forms = rememberPresenter<FormPresenter>(route)
        val permissions = rememberPresenter<PermissionPresenter>(route)
        CollectEvents(status) { event ->
            when (event) {
                StatusEvent.Close -> navController.popBackStack()
            }
        }
        CollectEvents(subagents) { navController.onSubagentEvent(it, route) }
        CollectFormEvents(forms)
        val statusState by status.state.collectAsStateWithLifecycle()
        val subagentState by subagents.state.collectAsStateWithLifecycle()
        val timelineState by timeline.state.collectAsStateWithLifecycle()
        val reasoningState by reasoning.state.collectAsStateWithLifecycle()
        val toolState by tool.state.collectAsStateWithLifecycle()
        val formsState by forms.state.collectAsStateWithLifecycle()
        val permissionsState by permissions.state.collectAsStateWithLifecycle()
        ChildSessionScreen(
            route = route,
            status = statusState,
            onStatusIntent = status::onIntent,
            subagents = subagentState,
            onSubagentIntent = subagents::onIntent,
            timeline = timelineState,
            onTimelineIntent = timeline::onIntent,
            reasoning = reasoningState,
            onReasoningIntent = reasoning::onIntent,
            tool = toolState,
            onToolIntent = tool::onIntent,
            forms = formsState,
            onFormIntent = forms::onIntent,
            permissions = permissionsState,
            onPermissionIntent = permissions::onIntent,
        )
    }
    composable<ChatRoute.TurnDiff> { entry ->
        val route = entry.toRoute<ChatRoute.TurnDiff>()
        val revert = rememberPresenter<RevertPresenter>(route)
        CollectEvents(revert) { event ->
            when (event) {
                RevertEvent.Reverted, RevertEvent.Close -> navController.popBackStack()
            }
        }
        val state by revert.state.collectAsStateWithLifecycle()
        TurnDiffScreen(route, state, revert::onIntent)
    }
}

/** Resume includes popping back to an existing entry. Never take an offer while its draft is locked. */
@Composable
internal fun ReceiveHandoff(store: ChatHandoffStore, sessionId: String, composer: ComposerPresenter) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, store, sessionId, composer) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val bound = store.scope() ?: return@repeatOnLifecycle
            composer.state.first { it.enabled && !it.sending }
            store.consume(sessionId, bound)?.let { composer.onIntent(ComposerIntent.Handoff(it)) }
        }
    }
}

/**
 * A subagent event of the destination showing [current]:
 * - the list and a subagent's timeline open on top;
 * - the way back to the parent goes back to the parent's screen when it is on the back stack, and
 *   otherwise opens it in place of [current], as a pending item can open a subagent with no parent
 *   below it;
 * - closing leaves the list; the chat and a subagent's timeline have nothing to close this way.
 */
private fun NavController.onSubagentEvent(event: SubagentEvent, current: ChatRoute) {
    when (event) {
        is SubagentEvent.OpenList -> navigate(ChatRoute.Subagents(event.sessionId.value))
        is SubagentEvent.OpenChild -> navigate(ChatRoute.ChildSession(event.sessionId.value))
        is SubagentEvent.OpenParent -> {
            val id = event.sessionId.value
            val parent: ChatRoute = if (event.root) ChatRoute.Chat(id) else ChatRoute.ChildSession(id)
            val returned = if (event.root) popToChat(id) else popBackStack(parent, inclusive = false)
            if (!returned) {
                navigate(parent) { popUpTo(current) { inclusive = true } }
            }
        }
        SubagentEvent.Close -> if (current is ChatRoute.Subagents) popBackStack()
    }
}

/** A chat's identity is its session, even when its route also carries a first-prompt skill. */
private fun NavController.popToChat(id: String): Boolean {
    val stack = navigatorProvider.getNavigator(ComposeNavigator::class.java).backStack.value
    for (entry in stack.asReversed()) {
        when {
            entry.destination.hasRoute<ChatRoute.Chat>() -> {
                val route = entry.toRoute<ChatRoute.Chat>()
                if (route.sessionId == id) return popBackStack(route, inclusive = false)
            }
            entry.destination.hasRoute<LegacyChat>() -> {
                val route = entry.toRoute<LegacyChat>()
                if (route.sessionId == id) return popBackStack(route, inclusive = false)
            }
        }
    }
    return false
}

/**
 * Opens a form's web step outside the app. Only `http` and `https` are opened, whatever the
 * presenter sends: the URL comes from the server. A device with nothing to open it opens nothing.
 */
@Composable
private fun CollectFormEvents(forms: FormPresenter) {
    val uriHandler = LocalUriHandler.current
    CollectEvents(forms) { event ->
        when (event) {
            is FormEvent.OpenUrl -> if (webUrlHost(event.url) != null) {
                try {
                    uriHandler.openUri(event.url)
                } catch (_: ActivityNotFoundException) {
                    // Nothing on the device opens web pages.
                } catch (_: IllegalArgumentException) {
                    // Not a URL the platform can open.
                }
            }
        }
    }
}

/**
 * Hands [intent] to [composer], except a send of a draft that starts with a slash word
 * ([SlashWord]): that goes to [palette] as [PaletteIntent.Submit], which tells a server command, a
 * built-in, a skill and a prompt apart.
 */
private fun sendThroughPalette(intent: ComposerIntent, composer: ComposerPresenter, palette: PalettePresenter) {
    val draft = composer.state.value.draft
    if (intent == ComposerIntent.Send && SlashWord.of(draft) != null) {
        palette.onIntent(PaletteIntent.Submit(draft))
    } else {
        composer.onIntent(intent)
    }
}

/**
 * Runs the built-in of [event] from the chat showing [current], as [BuiltInRun] says for the
 * current states of [actions] and [switcher]. When it runs, the composer's draft becomes the one the
 * event leaves, if the composer still holds the one it came from; when it does not, [palette] shows
 * why and the draft stays. The session list is the one on the back stack, else the session folder's
 * list in place of the chat.
 */
private fun NavController.runBuiltIn(
    event: PaletteEvent.RunBuiltIn,
    current: NavBackStackEntry,
    composer: ComposerPresenter,
    palette: PalettePresenter,
    actions: ActionsPresenter,
    switcher: SwitcherPresenter,
) {
    val run = event.command.resolve(actions.state.value, switcher.state.value)
    if (run is BuiltInRun.Refused) {
        palette.onIntent(PaletteIntent.ShowNotice(run.notice))
        return
    }
    if (composer.state.value.draft == event.from) composer.onIntent(ComposerIntent.DraftChanged(event.draft))
    when (run) {
        is BuiltInRun.Actions -> actions.onIntent(run.intent)
        is BuiltInRun.Switcher -> switcher.onIntent(run.intent)
        is BuiltInRun.OpenSessions -> if (hasSessionList()) {
            popBackStack<SessionsRoute.SessionList>(inclusive = false)
        } else {
            navigate(SessionsRoute.SessionList(directory = run.directory)) { popUpTo(current.destination.id) { inclusive = true } }
        }
        is BuiltInRun.Refused -> Unit
    }
}

/** Whether a session list is on the back stack; the lookup throws when there is none. */
private fun NavController.hasSessionList(): Boolean = try {
    getBackStackEntry<SessionsRoute.SessionList>()
    true
} catch (_: IllegalArgumentException) {
    false
}

/** Hands every draft of [composer] to [palette], which opens on a `/` or `@` word. */
@Composable
private fun ForwardDraft(composer: ComposerPresenter, palette: PalettePresenter) {
    LaunchedEffect(composer, palette) {
        composer.state
            .map { it.draft }
            .distinctUntilChanged()
            .collect { palette.onIntent(PaletteIntent.QueryChanged(it)) }
    }
}

/**
 * Keeps, for as long as its back stack entry lives, a destination's [ChatSession] and the
 * presenters built on it, all in the scope of the entry's view model.
 *
 * Koin is the one the app started, looked up when the holder is made. Compose's `getKoin()` is not
 * used: it can keep a Koin that was stopped since, as Robolectric tests stop and start it.
 */
private class ChatDestination(private val route: ChatRoute) : ViewModel() {
    private val koin = KoinPlatform.getKoin()

    private val session: ChatSession = koin.get { parametersOf(route, viewModelScope) }

    private val presenters = HashMap<KClass<*>, Any>()

    val handoffs = koin.getOrNull<ChatHandoffStore>()
    private var pickerScope: ChatHandoffStore.Scope? = null

    fun pick(composer: ComposerPresenter, launch: () -> Unit) {
        if (pickerScope != null || composer.state.value.readingImage) return
        pickerScope = handoffs?.scope() ?: return
        try {
            launch()
        } catch (_: RuntimeException) {
            pickerScope = null
            composer.onIntent(ComposerIntent.ImageResult(null))
        }
    }

    /** Keep a read across rotation, but reject late results after a wipe, switch or process death. */
    fun picked(uri: Uri?, composer: ComposerPresenter) {
        val bound = pickerScope ?: return
        pickerScope = null
        if (uri == null || bound !== handoffs?.scope()) return
        composer.onIntent(ComposerIntent.ReadingImage)
        viewModelScope.launch {
            val image = try {
                ImageAttachmentReader(koin.get<Context>().contentResolver).read(uri)
            } catch (_: Exception) {
                ensureActive()
                null
            }
            if (bound !== handoffs.scope()) {
                image?.close()
                composer.onIntent(ComposerIntent.ImageResult(null))
            } else {
                composer.onIntent(ComposerIntent.ImageResult(image))
            }
        }
    }

    fun <P : Any> presenter(type: KClass<P>, saved: SavedStateHandle?): P = synchronized(presenters) {
        @Suppress("UNCHECKED_CAST")
        presenters.getOrPut(type) {
            koin.get<P>(type, null) {
                if (saved != null) parametersOf(route, viewModelScope, session, saved)
                else parametersOf(route, viewModelScope, session)
            }
        } as P
    }
}

@Composable
private fun chatDestination(route: ChatRoute): ChatDestination =
    viewModel(key = ChatDestination::class.java.name) { ChatDestination(route) }

/**
 * The presenter of type [P] of the destination showing [route], from Koin with the parameters
 * `chatModule` expects: the route, the scope of the destination's view model, and the
 * destination's [ChatSession], which every presenter of the destination shares. It survives
 * configuration changes and stops when the destination leaves the back stack.
 */
@Composable
private inline fun <reified P : Any> rememberPresenter(route: ChatRoute, saved: SavedStateHandle? = null): P {
    val destination = chatDestination(route)
    return remember(destination) { destination.presenter(P::class, saved) }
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
