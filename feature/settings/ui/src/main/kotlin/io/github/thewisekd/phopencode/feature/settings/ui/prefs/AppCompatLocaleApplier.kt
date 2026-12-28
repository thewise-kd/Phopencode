package io.github.thewisekd.phopencode.feature.settings.ui.prefs

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.view.ContextThemeWrapper
import android.view.View
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.os.LocaleListCompat
import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.feature.settings.logic.contract.LocaleApplier
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import org.koin.mp.KoinPlatform

/**
 * Applies the chosen language as the app's own locale: `tr`, `en`, or none for
 * [AppLanguage.SYSTEM], so the phone's language applies. `SettingsModule` makes one for the app; the
 * presenter calls it on the main thread once the choice is stored.
 *
 * Two routes, because the app's one activity is a plain `ComponentActivity`:
 * - [AppCompatDelegate.setApplicationLocales] is always called. Below API 33 it keeps the choice and
 *   applies it to AppCompat activities only; from API 33 it hands it to the framework, but only
 *   through a live AppCompat activity's context, so with none it does nothing.
 * - From API 33 the framework's [LocaleManager] is therefore also set directly, with [context]. The
 *   framework then changes the configuration of every activity of the app, and an activity that does
 *   not handle `locale` itself is recreated in the new language at once.
 *
 * Below API 33, [ProvideAppLanguage] applies that same stored choice to the activity's screens.
 *
 * @param context Any context of the app; by default the Android context the app gave Koin at startup.
 *   Null when there is none yet, which leaves only the AppCompat route.
 */
class AppCompatLocaleApplier(
    private val context: () -> Context? = { KoinPlatform.getKoinOrNull()?.getOrNull<Context>() },
) : LocaleApplier {
    override fun apply(language: AppLanguage) {
        val locales = language.toLocales()
        AppCompatDelegate.setApplicationLocales(locales)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context()?.let { setFrameworkLocales(it, locales) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun setFrameworkLocales(context: Context, locales: LocaleListCompat) {
        val manager = context.getSystemService(LocaleManager::class.java) ?: return
        val wanted = LocaleList.forLanguageTags(locales.toLanguageTags())
        if (manager.applicationLocales != wanted) manager.applicationLocales = wanted
    }
}

/**
 * A ComponentActivity does not apply AppCompat locales. On 26–32 scope the override to the UI,
 * retaining the activity in the context chain and never mutating system resources. Reading the
 * stored value also works on a fresh process, before the user opens preferences again.
 */
@Composable
fun ProvideAppLanguage(settings: SettingsRepository, content: @Composable () -> Unit) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        content()
        return
    }
    val observed by produceState<AppLanguage?>(null, settings) {
        flow { emitAll(settings.observe()) }
            .retryWhen { failure, _ ->
                if (failure !is Exception || failure is CancellationException) return@retryWhen false
                // Keep a known locale during a transient failure. With no value yet, unblock
                // startup using the system language while waiting to reconnect to the store.
                if (value == null) value = AppLanguage.SYSTEM
                delay(1_000)
                true
            }
            .collect { value = it.language }
        if (value == null) value = AppLanguage.SYSTEM
    }
    val language = observed ?: return
    val base = LocalContext.current
    val system = LocalConfiguration.current
    val context = remember(base, system, language) {
        val locale = language.toLocales()[0]
        if (locale == null) base else ContextThemeWrapper(base, 0).apply {
            applyOverrideConfiguration(Configuration().apply { setLocale(locale) })
        }
    }
    val configuration = if (context === base) system else context.resources.configuration
    val rtl = configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    CompositionLocalProvider(
        LocalContext provides context,
        LocalResources provides context.resources,
        LocalConfiguration provides configuration,
        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        content = content,
    )
}

/** The app's own locales for [this]: empty for the system language. */
internal fun AppLanguage.toLocales(): LocaleListCompat = when (this) {
    AppLanguage.SYSTEM -> LocaleListCompat.getEmptyLocaleList()
    AppLanguage.TURKISH -> LocaleListCompat.forLanguageTags("tr")
    AppLanguage.ENGLISH -> LocaleListCompat.forLanguageTags("en")
}
