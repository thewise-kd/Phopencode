package io.github.thewisekd.phopencode

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import io.github.thewisekd.phopencode.connection.LeaveFailedRestore
import io.github.thewisekd.phopencode.connection.RestoreConnection
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.navigation.DeepLinks
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.settings.ui.prefs.ProvideAppLanguage
import io.github.thewisekd.phopencode.keepalive.AskForKeepAliveNotifications
import io.github.thewisekd.phopencode.keepalive.KeepAliveConnection
import io.github.thewisekd.phopencode.keepalive.NotificationAsks
import io.github.thewisekd.phopencode.navigation.AppNavHost
import io.github.thewisekd.phopencode.navigation.DeferredNotification
import io.github.thewisekd.phopencode.navigation.DeliverDeferredNotification
import io.github.thewisekd.phopencode.navigation.GuideReset
import io.github.thewisekd.phopencode.navigation.OpenGuideOnFirstLaunch
import io.github.thewisekd.phopencode.navigation.matchingDeepLink
import io.github.thewisekd.phopencode.navigation.openDeepLink
import io.github.thewisekd.phopencode.navigation.wipeInProgress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * The only activity. [ProvideAppLanguage] applies the stored preference below API 33; on newer
 * phones Android owns the app locale. The whole window is protected from screen capture.
 *
 * The theme follows the stored [ThemePreference] (see [rememberDarkTheme]); a change recomposes
 * the content in place, without recreating the activity. The system bar icons follow the same
 * theme, so a forced dark theme on a light phone does not get dark icons on a dark bar.
 *
 * On a launch while the usage guide was never finished or skipped, [OpenGuideOnFirstLaunch] opens
 * it above the server list, once.
 *
 * Deep links, such as a notification's `phopencode://pending`: the NavHost opens the one that
 * starts the activity; one that reaches the running activity opens in [onNewIntent], above the
 * current screen.
 *
 * It hosts the one request for the notification permission of the keep-alive (P9.41): once per
 * install, on API 33 and later, when a connection first becomes active while it is visible.
 *
 * After Android ended the process (P15.16): it keeps the profile ID of the last connection that
 * stood in its saved instance state only, and hands it to [RestoreConnection] on each creation, which
 * reconnects it only when the process was ended; [LeaveFailedRestore] takes the user back to the
 * server list when that fails.
 */
class MainActivity : ComponentActivity() {
    private val settings: SettingsRepository by inject()
    private val guideReset: GuideReset by inject()
    // Restore the tap from this task's saved state only, never from external intent extras.
    private val notification by viewModels<DeferredNotification>(extrasProducer = {
        MutableCreationExtras(defaultViewModelCreationExtras).apply { this[DEFAULT_ARGS_KEY] = Bundle.EMPTY }
    })
    private val keepAliveConnection: KeepAliveConnection by inject()
    private val notificationAsks: NotificationAsks by inject()
    private val restore: RestoreConnection by inject()

    /** The profile ID of the last connection that stood, as [RestoreConnection.keep] decides; saved state only. */
    private var keptProfile: ServerProfileId? = null

    /** The NavHost's controller, once the content is composed; `onNewIntent` hands it deep links. */
    internal var navController: NavHostController? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) intent?.let(::startsOwnTask)
        keptProfile = savedInstanceState?.getString(RestoreConnection.SAVED_PROFILE_KEY)?.let(::ServerProfileId)
        restore.activityCreated(keptProfile)
        // Main.immediate: the current state is taken before onCreate returns.
        lifecycleScope.launch {
            combine(restore.connection, restore.phase, ::Pair).collect { (state, phase) ->
                keptProfile = RestoreConnection.keep(state, phase, keptProfile)
            }
        }
        setContent {
            val navController = rememberNavController()
            val darkTheme = rememberDarkTheme(settings)
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkTheme },
                    navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { darkTheme },
                )
                onDispose {}
            }
            AskForKeepAliveNotifications(keepAliveConnection, notificationAsks)
            ProvideAppLanguage(settings) {
                this.navController = navController
                PhopencodeTheme(darkTheme = darkTheme) {
                    AppNavHost(
                        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                        navController = navController,
                    )
                    DeliverDeferredNotification(navController, guideReset, notification)
                    OpenGuideOnFirstLaunch(navController, settings, guideReset)
                    LeaveFailedRestore(restore, navController)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        keptProfile = RestoreConnection.keep(restore.connection.value, restore.phase.value, keptProfile)
        keptProfile?.let { outState.putString(RestoreConnection.SAVED_PROFILE_KEY, it.value) }
    }

    /**
     * A deep link that reaches the running activity: `singleTop` in the manifest sends it here
     * instead of starting a second activity. The link's screen opens above the current one.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val nav = navController
        val beforeMount = nav?.currentDestination == null
        val recovering = guideReset.pending.value || nav?.wipeInProgress() == true
        if (intent.data != null && (beforeMount || notification.queued.value || recovering)) {
            // Keep the launch intent intact: Navigation can restart a new task or ignore a link
            // entirely when restoring a nonempty stack. Resolve early taps once it mounts instead.
            val matches = if (beforeMount) intent.dataString == DeepLinks.PENDING else nav?.matchingDeepLink(intent) != null
            if (matches && !notification.queued.value) {
                notification.resolveOnMount = beforeMount && !recovering
                notification.queued.value = true
            }
            return
        }
        setIntent(intent)
        nav?.openDeepLink(intent)
    }

    private companion object {
        /** The navigation bar scrims `enableEdgeToEdge` uses by default (androidx.activity 1.13). */
        val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    }
}

/**
 * Marks the [intent] that started a fresh activity in a new task as also clearing that task. The
 * NavHost hands the starting intent to `NavController.handleDeepLink`, which, for a new task that
 * is not cleared, starts the activity again in a cleared task and finishes this one. The activity
 * is already the whole of a new task, so the flag only spares that restart: the deep link opens
 * above the start screen as it would after it.
 */
internal fun startsOwnTask(intent: Intent) {
    if (intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
}

/** Whether this preference means a dark theme on a phone whose own dark mode is [systemDark]. */
internal fun ThemePreference.isDark(systemDark: Boolean): Boolean = when (this) {
    ThemePreference.SYSTEM -> systemDark
    ThemePreference.LIGHT -> false
    ThemePreference.DARK -> true
}

/**
 * Whether the app is dark: the stored [ThemePreference] applied to the phone's dark mode. Until
 * the first settings value arrives it follows the phone, so a dark phone does not flash a light
 * theme while the store loads. If reading the settings fails, the error is dropped and the last
 * value received stays in force, so the theme does not flip suddenly; if none was received yet,
 * it keeps following the phone.
 */
@Composable
internal fun rememberDarkTheme(settings: SettingsRepository): Boolean {
    val preferences: Flow<ThemePreference> = remember(settings) {
        settings.observe()
            .map { it.theme }
            .distinctUntilChanged()
            // Ends the flow without emitting: collectAsState keeps the last value it had.
            .catch { }
    }
    val preference by preferences.collectAsState(initial = ThemePreference.SYSTEM)
    return preference.isDark(systemDark = isSystemInDarkTheme())
}
