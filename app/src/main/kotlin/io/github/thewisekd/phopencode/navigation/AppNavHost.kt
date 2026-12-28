package io.github.thewisekd.phopencode.navigation

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDeepLinkRequest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navOptions
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.core.navigation.SettingsRoute
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.feature.catalog.ui.catalogGraph
import io.github.thewisekd.phopencode.feature.chat.ui.chatGraph
import io.github.thewisekd.phopencode.feature.connect.ui.connectGraph
import io.github.thewisekd.phopencode.feature.files.ui.filesGraph
import io.github.thewisekd.phopencode.feature.git.ui.gitGraph
import io.github.thewisekd.phopencode.feature.notify.ui.notifyGraph
import io.github.thewisekd.phopencode.feature.preview.ui.previewGraph
import io.github.thewisekd.phopencode.feature.sessions.ui.sessionsGraph
import io.github.thewisekd.phopencode.feature.settings.ui.settingsGraph
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * Every screen of the app. Each feature registers its own screens in its graph, so this file
 * does not change when a screen is added.
 */
@Composable
fun AppNavHost(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    NavHost(
        navController = navController,
        startDestination = ConnectRoute.ServerList,
        modifier = modifier,
    ) {
        connectGraph(navController)
        sessionsGraph(navController)
        chatGraph(navController)
        catalogGraph(navController)
        filesGraph(navController)
        gitGraph(navController)
        notifyGraph(navController)
        previewGraph(navController)
        settingsGraph(navController)
    }
}

/**
 * Opens the screen whose deep link [intent] carries, above the current back stack, and returns
 * whether it did; an intent without a matching link changes nothing. Meant for an intent that
 * reaches the running activity; the NavHost handles the one that starts it.
 *
 * `NavController.handleDeepLink` is not used here: it always clears the back stack, and with
 * `FLAG_ACTIVITY_NEW_TASK`, which a notification's tap carries, it restarts the whole task.
 * Opening a screen that is already on top does not add a second copy of it.
 */
fun NavController.openDeepLink(intent: Intent): Boolean {
    val request = matchingDeepLink(intent) ?: return false
    navigate(request, navOptions { launchSingleTop = true })
    return true
}

/** Deferred links must pass the same graph check before replacing a previously accepted URI. */
internal fun NavController.matchingDeepLink(intent: Intent): NavDeepLinkRequest? {
    val uri = intent.data ?: return null
    return NavDeepLinkRequest.Builder.fromUri(uri).build().takeIf { graph.hasDeepLink(it) }
}

/** Survives a locale-driven recreation between the completed wipe and the navigation event. */
class GuideReset {
    internal val pending = MutableStateFlow(false)
}

private const val RECOVERY_GUIDE = "postWipeGuide"

/** The marker survives recreation and leaves with this guide entry, unlike the global reset request. */
internal fun NavController.showsRecoveryGuide(): Boolean =
    currentBackStackEntry?.savedStateHandle?.get<Boolean>(RECOVERY_GUIDE) == true

/** Keeps the latest tap through recreation, only for the activity that received it. */
internal class DeferredNotification : ViewModel() {
    var uri: Uri? = null
}

/** Wait for the server list so the notification cannot cover a retry prompt or the post-wipe guide. */
@Composable
internal fun DeliverDeferredNotification(
    navController: NavHostController,
    reset: GuideReset,
    notification: DeferredNotification,
) {
    LaunchedEffect(navController, reset, notification) {
        // A different host can take the reset while this one is already on Servers. Either event
        // wakes delivery; check the live stack because the winner may just have installed its guide.
        combine(navController.currentBackStackEntryFlow, reset.pending) { _, _ -> Unit }.collect {
            val uri = notification.uri ?: return@collect
            if (reset.pending.value || !navController.showsServerListAlone()) return@collect
            notification.uri = null
            navController.openDeepLink(Intent(Intent.ACTION_VIEW, uri))
        }
    }
}

/**
 * Opens the usage guide, `SettingsRoute.Guide`, above the server list on a launch while
 * [AppSettings.guideSeen] is false (P14.1). Compose it beside [AppNavHost], with the same
 * [navController].
 *
 * - It waits for the stored settings before it decides, so a guide already seen never flashes.
 * - It decides once per activity or successful wipe: the decision is saved state, so a rotation or a restored process
 *   does not open the guide again, even if it was left without being recorded as seen.
 * - It opens the guide only when the server list alone is shown: a deep link that started the
 *   app, or a screen opened while the settings were read, is not covered. The guide then waits for
 *   a later launch.
 * - Settings that cannot be read open no guide: the app must stay usable.
 */
@Composable
fun OpenGuideOnFirstLaunch(navController: NavHostController, settings: SettingsRepository, reset: GuideReset? = null) {
    var decided by rememberSaveable { mutableStateOf(false) }
    if (!decided) {
        LaunchedEffect(navController, settings, reset) {
            if (reset?.pending?.value == true) return@LaunchedEffect
            val seen = guideSeen(settings)
            if (decided || reset?.pending?.value == true) return@LaunchedEffect
            if (!seen && navController.showsServerListAlone()) {
                navController.navigate(SettingsRoute.Guide) { launchSingleTop = true }
            }
            decided = true
        }
    }
    // A successful wipe is authoritative even if the launch read has not returned.
    LaunchedEffect(navController, reset) {
        val requests = reset?.pending ?: return@LaunchedEffect
        requests.collect { pending ->
            if (!pending) return@collect
            decided = true
            // DataDeleted takes Preferences off the stack. Opening earlier would lose the guide
            // in the same pop, or cover the error screen on an incomplete deletion.
            navController.currentBackStackEntryFlow.first { navController.showsServerListAlone() }
            // All hosts claim on Main without suspending between the live check and release.
            // Wake waiting deliveries only once the winning host has its recovery guide in place.
            if (!requests.value) return@collect
            navController.navigate(SettingsRoute.Guide) { launchSingleTop = true }
            val guide = navController.currentBackStackEntry ?: return@collect
            if (!guide.destination.hasRoute<SettingsRoute.Guide>()) return@collect
            guide.savedStateHandle[RECOVERY_GUIDE] = true
            requests.value = false
        }
    }
}

/** Whether the guide was seen; true when the settings cannot be read, so nothing is forced on the user. */
private suspend fun guideSeen(settings: SettingsRepository): Boolean =
    try {
        settings.observe().first().guideSeen
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        true
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        true
    }

private fun NavController.showsServerListAlone(): Boolean =
    currentDestination?.hasRoute<ConnectRoute.ServerList>() == true && previousBackStackEntry == null
