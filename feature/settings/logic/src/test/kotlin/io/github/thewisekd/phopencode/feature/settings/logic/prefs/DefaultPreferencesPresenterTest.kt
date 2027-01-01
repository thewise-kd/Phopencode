package io.github.thewisekd.phopencode.feature.settings.logic.prefs

import io.github.thewisekd.phopencode.core.storage_api.AppLanguage
import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SettingsClearedException
import io.github.thewisekd.phopencode.core.storage_api.ThemePreference
import io.github.thewisekd.phopencode.feature.settings.logic.contract.AppLockAuthentication
import io.github.thewisekd.phopencode.feature.settings.logic.contract.DataDeletion
import io.github.thewisekd.phopencode.feature.settings.logic.contract.Disconnector
import io.github.thewisekd.phopencode.feature.settings.logic.contract.FileSizeProblem
import io.github.thewisekd.phopencode.feature.settings.logic.contract.LocaleApplier
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesError
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesEvent
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesIntent
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesState
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * [DefaultPreferencesPresenter] stores the language, theme and file size limit through the settings
 * store, applies a stored language at once, and deletes the app's own data only after a confirmation,
 * ending the connection first. Its only ways out are the three ports it is given: nothing reaches the
 * server, no process is stopped.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPreferencesPresenterTest {
    private val mib = PreferencesState.BYTES_PER_MIB

    /** Every call any port received, in order, across the store, the locale applier and the disconnector. */
    private val calls = mutableListOf<String>()

    private inner class FakeSettings(initial: AppSettings = AppSettings()) : SettingsRepository {
        val stored = MutableStateFlow(initial)
        var observed = 0
        var saveFailure: Throwable? = null
        var deleteFailure: Throwable? = null
        var policyResetFailure: IOException? = null
        var saveGate: CompletableDeferred<Unit>? = null
        var deleteGate: CompletableDeferred<Unit>? = null

        override fun observe(): Flow<AppSettings> {
            observed++
            return stored
        }

        private suspend fun save(call: String, change: (AppSettings) -> AppSettings) {
            beforeSave(call)
            stored.update(change)
            returnGate?.await()
        }

        private suspend fun beforeSave(call: String) {
            calls += call
            callGates[call]?.await()
            saveGate?.await()
            saveFailure?.let { throw it }
        }

        /** Holds the one write named here, such as `setLanguage(TURKISH)`, before it is stored. */
        val callGates = mutableMapOf<String, CompletableDeferred<Unit>>()

        /** Holds a write after it was stored, before it returns. */
        var returnGate: CompletableDeferred<Unit>? = null

        /** Holds the deletion after it was done, before it returns. */
        var deleteReturnGate: CompletableDeferred<Unit>? = null

        override suspend fun setLanguage(language: AppLanguage) =
            save("setLanguage($language)") { it.copy(language = language) }

        override suspend fun setTheme(theme: ThemePreference) = save("setTheme($theme)") { it.copy(theme = theme) }

        override suspend fun setAppLock(enabled: Boolean, graceSeconds: Int) = save("lock($enabled,$graceSeconds)") {
            it.withNewAppLock(enabled, graceSeconds)
        }

        override suspend fun compareAndSetAppLock(expected: AppSettings, enabled: Boolean, graceSeconds: Int): Boolean {
            beforeSave("lock($enabled,$graceSeconds)")
            // update retries the whole check and change on a failed compare-and-set.
            stored.update {
                if (!it.sameAppLockAs(expected)) return false
                it.withNewAppLock(enabled, graceSeconds)
            }
            returnGate?.await()
            return true
        }

        override suspend fun setFileSizeLimit(bytes: Long) =
            save("setFileSizeLimit($bytes)") { it.copy(fileSizeLimitBytes = bytes) }

        override suspend fun markGuideSeen() = save("markGuideSeen()") { it.copy(guideSeen = true) }

        override suspend fun acceptPreviewNotice() =
            save("acceptPreviewNotice()") { it.copy(previewNoticeAccepted = true) }

        override suspend fun deleteAllData() {
            calls += "deleteAllData"
            deleteGate?.await()
            deleteFailure?.let { throw it }
            policyResetFailure?.let { failure ->
                stored.update { it.copy(language = AppLanguage.SYSTEM, theme = ThemePreference.SYSTEM) }
                deleteReturnGate?.await()
                throw SettingsClearedException(failure, appLockCleared = false)
            }
            stored.update { it.cleared() }
            deleteReturnGate?.await()
        }
    }

    private var disconnectFailure: Throwable? = null

    private var applyFailure: Throwable? = null

    private val locales = LocaleApplier {
        calls += "apply($it)"
        applyFailure?.let { failure -> throw failure }
    }

    private val disconnector = Disconnector {
        calls += "disconnect"
        disconnectFailure?.let { throw it }
    }

    private val auth = object : AppLockAuthentication {
        var available = true
        var success = false
        var prompt: CompletableDeferred<Boolean>? = null
        var failure: Exception? = null

        override fun canAuthenticate(): Boolean {
            calls += "available"
            failure?.let { throw it }
            return available
        }

        val writes = mutableListOf<Pair<AppSettings, Boolean>>()

        override suspend fun authenticateToDisable(expected: AppSettings, write: suspend () -> Boolean): Boolean {
            calls += "prompt"
            if (!(prompt?.await() ?: success)) return false
            writes += expected to write()
            return true
        }
    }

    private fun TestScope.presenter(settings: FakeSettings): DefaultPreferencesPresenter =
        DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope, auth)

    /** A presenter whose settings are read, with every event collected into the returned list. */
    private fun TestScope.loaded(
        settings: FakeSettings,
    ): Pair<DefaultPreferencesPresenter, MutableList<PreferencesEvent>> {
        val presenter = presenter(settings)
        val events = mutableListOf<PreferencesEvent>()
        backgroundScope.launch { presenter.events.collect { events += it } }
        runCurrent()
        return presenter to events
    }

    @Test
    fun `shows the initial state until the scope runs, then the stored settings`() = runTest {
        val settings = FakeSettings(AppSettings(AppLanguage.TURKISH, ThemePreference.DARK, 7 * mib))
        val presenter = presenter(settings)

        assertEquals(PreferencesState(), presenter.state.value)
        assertEquals(0, settings.observed)

        runCurrent()

        assertEquals(
            PreferencesState(
                loading = false,
                language = AppLanguage.TURKISH,
                theme = ThemePreference.DARK,
                fileSizeLimitBytes = 7 * mib,
                fileSizeLimitText = "7",
            ),
            presenter.state.value,
        )
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `ignores changes before the settings are read`() = runTest {
        val settings = FakeSettings()
        val presenter = presenter(settings)

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.ENGLISH))
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("5"))
        presenter.onIntent(PreferencesIntent.SetAppLock(true))
        presenter.onIntent(PreferencesIntent.SetAppLockGrace(60))
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(emptyList(), calls)
        assertEquals(AppSettings(), settings.stored.value)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        assertEquals("1", presenter.state.value.fileSizeLimitText)
    }

    @Test
    fun `enabling fails closed without a binding, enrollment or a working availability check`() = runTest {
        val settings = FakeSettings()
        val unbound = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        val (presenter, _) = loaded(settings)
        auth.available = false
        for (target in listOf(unbound, presenter, presenter)) {
            target.onIntent(PreferencesIntent.SetAppLock(true))
            runCurrent()
            assertEquals(PreferencesError.AuthenticationUnavailable, target.state.value.error)
            assertFalse(target.state.value.appLockBusy)
            assertFalse(settings.stored.value.appLockEnabled)
            if (target == presenter) auth.failure = IllegalStateException()
        }
        assertEquals(listOf("available", "available"), calls)
    }

    @Test
    fun `the switch uses the latest grace and only enabled locks accept supported grace changes`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.stored.value = AppSettings(appLockGraceSeconds = 60)
        runCurrent()
        presenter.onIntent(PreferencesIntent.SetAppLockGrace(300))
        presenter.onIntent(PreferencesIntent.SetAppLock(true))
        runCurrent()
        assertTrue(presenter.state.value.appLockEnabled)
        assertEquals(60, presenter.state.value.appLockGraceSeconds)
        presenter.onIntent(PreferencesIntent.SetAppLockGrace(999))
        presenter.onIntent(PreferencesIntent.SetAppLockGrace(300))
        runCurrent()
        assertEquals(300, presenter.state.value.appLockGraceSeconds)
        assertEquals(listOf("available", "lock(true,60)", "lock(true,300)"), calls)
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        presenter.onIntent(PreferencesIntent.SetAppLock(true))
        runCurrent()
        assertFalse(presenter.state.value.appLockEnabled)
        assertEquals(AppSettings.DEFAULT_APP_LOCK_GRACE_SECONDS, presenter.state.value.appLockGraceSeconds)
    }

    @Test
    fun `an unavailable prompt never disables the stored lock`() = runTest {
        val locked = AppSettings(appLockEnabled = true)
        val settings = FakeSettings(locked)
        val (presenter, _) = loaded(settings)
        auth.available = false
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertEquals(locked, settings.stored.value)
        assertEquals(PreferencesError.AuthenticationUnavailable, presenter.state.value.error)
        assertEquals(listOf("available"), calls)
    }

    @Test
    fun `a late write return cannot undo a newer lock or grace change`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.returnGate = gate
        presenter.onIntent(PreferencesIntent.SetAppLock(true))
        runCurrent()
        assertTrue(presenter.state.value.appLockEnabled)
        settings.stored.value = AppSettings(appLockEnabled = true, appLockGraceSeconds = 60)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(60, presenter.state.value.appLockGraceSeconds)
        auth.success = true
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertEquals(AppSettings(appLockGraceSeconds = 60, appLockGeneration = 1), settings.stored.value)
    }

    @Test
    fun `only a successful fresh prompt disables, duplicate taps and grace edits cannot race it`() = runTest {
        val locked = AppSettings(appLockEnabled = true, appLockGraceSeconds = 300)
        val settings = FakeSettings(locked)
        val (presenter, _) = loaded(settings)
        val disable = PreferencesIntent.SetAppLock(false)
        auth.prompt = CompletableDeferred()
        presenter.onIntent(disable)
        presenter.onIntent(disable)
        runCurrent()
        assertTrue(presenter.state.value.appLockBusy)
        assertEquals(locked, settings.stored.value)
        presenter.onIntent(PreferencesIntent.SetAppLockGrace(0))
        auth.prompt!!.complete(false)
        runCurrent()
        assertEquals(locked, settings.stored.value)
        assertEquals(PreferencesError.AuthenticationFailed, presenter.state.value.error)
        auth.prompt = CompletableDeferred<Boolean>().also { it.completeExceptionally(IllegalStateException()) }
        presenter.onIntent(disable)
        runCurrent()
        assertEquals(locked, settings.stored.value)
        assertFalse(presenter.state.value.appLockBusy)
        auth.prompt = null
        auth.success = true
        settings.saveFailure = IOException()
        presenter.onIntent(disable)
        runCurrent()
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)
        assertTrue(presenter.state.value.appLockEnabled)
        settings.saveFailure = null
        presenter.onIntent(disable)
        runCurrent()
        assertEquals(4, calls.count { it == "prompt" })
        assertEquals(listOf(locked to false, locked to true), auth.writes)
        assertEquals(locked.withNewAppLock(false, 300), settings.stored.value)
        assertFalse(presenter.state.value.appLockEnabled)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `a conflated wipe and identical re-enable invalidate the outstanding disable prompt`() = runTest {
        val settings = FakeSettings()
        settings.setAppLock(true, 60)
        val (presenter, _) = loaded(settings)
        auth.prompt = CompletableDeferred()
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertEquals("prompt", calls.last())

        settings.deleteAllData()
        settings.setAppLock(true, 60)
        auth.prompt!!.complete(true)
        runCurrent()
        assertTrue(settings.stored.value.appLockEnabled)
        assertFalse(presenter.state.value.appLockBusy)

        auth.prompt = null
        auth.success = true
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertFalse(settings.stored.value.appLockEnabled)
        assertEquals(2, calls.count { it == "prompt" })
    }

    @Test
    fun `a conditional save checks the latest policy after the write gate opens`() = runTest {
        val settings = FakeSettings(AppSettings(appLockEnabled = true, appLockGraceSeconds = 60))
        val (presenter, _) = loaded(settings)
        auth.success = true
        settings.saveGate = CompletableDeferred()
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertEquals("lock(false,60)", calls.last())
        val updated = settings.stored.value.copy(appLockGraceSeconds = 300)
        settings.stored.value = updated
        settings.saveGate!!.complete(Unit)
        runCurrent()
        assertEquals(updated, settings.stored.value)
        assertEquals(listOf(false), auth.writes.map { it.second })
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)
    }

    @Test
    fun `a prompt result cannot outlive a wipe and re-enable or closing settings`() = runTest {
        val locked = AppSettings(appLockEnabled = true, appLockGraceSeconds = 60)
        val settings = FakeSettings(locked)
        val (presenter, _) = loaded(settings)
        for (close in listOf(false, true)) {
            auth.prompt = CompletableDeferred()
            presenter.onIntent(PreferencesIntent.SetAppLock(false))
            runCurrent()
            if (close) {
                presenter.onIntent(PreferencesIntent.Close)
            } else {
                settings.deleteAllData()
                runCurrent()
                assertFalse(presenter.state.value.appLockEnabled)
                settings.stored.value = locked
                runCurrent()
            }
            auth.prompt!!.complete(true)
            runCurrent()
            assertEquals(locked, settings.stored.value)
            assertFalse(presenter.state.value.appLockBusy)
        }
        assertEquals(2, calls.count { it == "prompt" })
    }

    @Test
    fun `each language is stored, then applied, and the state follows what was stored`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        for (language in listOf(AppLanguage.TURKISH, AppLanguage.ENGLISH, AppLanguage.SYSTEM)) {
            calls.clear()
            presenter.onIntent(PreferencesIntent.SetLanguage(language))
            runCurrent()

            assertEquals(listOf("setLanguage($language)", "apply($language)"), calls)
            assertEquals(language, settings.stored.value.language)
            assertEquals(language, presenter.state.value.language)
            assertNull(presenter.state.value.error)
        }
    }

    @Test
    fun `a language that could not be stored is not applied`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveFailure = IOException("disk full")

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()

        assertEquals(listOf("setLanguage(TURKISH)"), calls)
        assertEquals(AppLanguage.SYSTEM, presenter.state.value.language)
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)

        presenter.onIntent(PreferencesIntent.DismissError)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `the language changes only when the store says so`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveGate = CompletableDeferred()

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.ENGLISH))
        runCurrent()
        assertEquals(AppLanguage.SYSTEM, presenter.state.value.language)
        assertEquals(listOf("setLanguage(ENGLISH)"), calls)

        settings.saveGate!!.complete(Unit)
        runCurrent()
        assertEquals(AppLanguage.ENGLISH, presenter.state.value.language)
        assertEquals(listOf("setLanguage(ENGLISH)", "apply(ENGLISH)"), calls)
    }

    @Test
    fun `the theme is stored and shown, and never touches the locale`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        runCurrent()

        assertEquals(listOf("setTheme(DARK)"), calls)
        assertEquals(ThemePreference.DARK, settings.stored.value.theme)
        assertEquals(ThemePreference.DARK, presenter.state.value.theme)

        settings.saveFailure = IOException("disk full")
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.LIGHT))
        runCurrent()

        assertEquals(ThemePreference.DARK, presenter.state.value.theme)
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)
    }

    @Test
    fun `a valid limit is stored in bytes`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("25"))
        assertEquals("25", presenter.state.value.fileSizeLimitText)
        runCurrent()

        assertEquals(listOf("setFileSizeLimit(${25 * mib})"), calls)
        assertEquals(25 * mib, presenter.state.value.fileSizeLimitBytes)
        assertEquals("25", presenter.state.value.fileSizeLimitText)
        assertNull(presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `both ends of the range are stored`() = runTest {
        val settings = FakeSettings(AppSettings(fileSizeLimitBytes = 10 * mib))
        val (presenter, _) = loaded(settings)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit(PreferencesState.MIN_FILE_SIZE_LIMIT_MIB.toString()))
        runCurrent()
        assertEquals(PreferencesState.MIN_FILE_SIZE_LIMIT_MIB * mib, settings.stored.value.fileSizeLimitBytes)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit(PreferencesState.MAX_FILE_SIZE_LIMIT_MIB.toString()))
        runCurrent()
        assertEquals(PreferencesState.MAX_FILE_SIZE_LIMIT_MIB * mib, settings.stored.value.fileSizeLimitBytes)
        assertNull(presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `surrounding spaces are ignored`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit(" 12 "))
        runCurrent()

        assertEquals(12 * mib, settings.stored.value.fileSizeLimitBytes)
        assertEquals(" 12 ", presenter.state.value.fileSizeLimitText)
        assertNull(presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `a bad limit stores nothing and says why`() = runTest {
        val cases = listOf(
            "" to FileSizeProblem.Blank,
            "   " to FileSizeProblem.Blank,
            "abc" to FileSizeProblem.NotANumber,
            "1.5" to FileSizeProblem.NotANumber,
            "1,5" to FileSizeProblem.NotANumber,
            "5MB" to FileSizeProblem.NotANumber,
            "1e3" to FileSizeProblem.NotANumber,
            "٥" to FileSizeProblem.NotANumber, // Arabic-Indic five: only ASCII digits count.
            "0" to FileSizeProblem.TooSmall,
            "-3" to FileSizeProblem.TooSmall,
            "101" to FileSizeProblem.TooLarge,
            "99999999999999999999999" to FileSizeProblem.TooLarge,
            "9223372036854775807" to FileSizeProblem.TooLarge,
        )
        val settings = FakeSettings(AppSettings(fileSizeLimitBytes = 3 * mib))
        val (presenter, _) = loaded(settings)

        for ((text, problem) in cases) {
            presenter.onIntent(PreferencesIntent.EditFileSizeLimit(text))
            runCurrent()

            assertEquals(problem, presenter.state.value.fileSizeProblem, "for '$text'")
            assertEquals(text, presenter.state.value.fileSizeLimitText)
            assertEquals(3 * mib, presenter.state.value.fileSizeLimitBytes)
        }
        assertEquals(emptyList(), calls)
        assertEquals(3 * mib, settings.stored.value.fileSizeLimitBytes)
    }

    @Test
    fun `editing to a valid value clears the problem`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("500"))
        assertEquals(FileSizeProblem.TooLarge, presenter.state.value.fileSizeProblem)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("50"))
        assertNull(presenter.state.value.fileSizeProblem)
        runCurrent()
        assertEquals(50 * mib, settings.stored.value.fileSizeLimitBytes)
    }

    @Test
    fun `the field follows the stored limit until the user types`() = runTest {
        val settings = FakeSettings(AppSettings(fileSizeLimitBytes = 4 * mib))
        val (presenter, _) = loaded(settings)
        assertEquals("4", presenter.state.value.fileSizeLimitText)

        settings.stored.value = settings.stored.value.copy(fileSizeLimitBytes = 8 * mib)
        runCurrent()
        assertEquals("8", presenter.state.value.fileSizeLimitText)

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("0"))
        settings.stored.value = settings.stored.value.copy(fileSizeLimitBytes = 9 * mib)
        runCurrent()
        assertEquals("0", presenter.state.value.fileSizeLimitText)
        assertEquals(9 * mib, presenter.state.value.fileSizeLimitBytes)
        assertEquals(FileSizeProblem.TooSmall, presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `a limit that could not be stored is a save failure`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveFailure = IOException("disk full")

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("20"))
        runCurrent()

        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)
        assertEquals(AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES, presenter.state.value.fileSizeLimitBytes)
        assertNull(presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `changes are stored one at a time, in the order they were made`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveGate = CompletableDeferred()

        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("2"))
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("20"))
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.LIGHT))
        runCurrent()
        assertEquals(listOf("setFileSizeLimit(${2 * mib})"), calls)

        settings.saveGate!!.complete(Unit)
        runCurrent()

        assertEquals(
            listOf("setFileSizeLimit(${2 * mib})", "setFileSizeLimit(${20 * mib})", "setTheme(LIGHT)"),
            calls,
        )
        assertEquals(20 * mib, settings.stored.value.fileSizeLimitBytes)
        assertEquals(ThemePreference.LIGHT, settings.stored.value.theme)
    }

    @Test
    fun `a later success clears an earlier save failure`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveFailure = IOException("disk full")
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        runCurrent()
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)

        settings.saveFailure = null
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        runCurrent()
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `confirming without asking first deletes nothing`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)

        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(emptyList(), calls)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `cancelling the confirmation deletes nothing`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)

        presenter.onIntent(PreferencesIntent.RequestDelete)
        assertEquals(DataDeletion.Confirming, presenter.state.value.deletion)
        presenter.onIntent(PreferencesIntent.CancelDelete)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(emptyList(), calls)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `deleting ends the connection first, then deletes the app's data, then reports it`() = runTest {
        val settings = FakeSettings(AppSettings(AppLanguage.TURKISH, ThemePreference.DARK, 30 * mib))
        val (presenter, events) = loaded(settings)
        settings.deleteGate = CompletableDeferred()

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        assertEquals(DataDeletion.Deleting, presenter.state.value.deletion)
        assertFalse(presenter.state.value.canEdit)
        runCurrent()

        assertEquals(listOf("disconnect", "deleteAllData"), calls)
        assertEquals(emptyList(), events)

        settings.deleteGate!!.complete(Unit)
        runCurrent()

        assertEquals(listOf("disconnect", "deleteAllData", "apply(SYSTEM)"), calls)
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
        val state = presenter.state.value
        assertEquals(DataDeletion.Idle, state.deletion)
        assertNull(state.error)
        assertEquals(AppLanguage.SYSTEM, state.language)
        assertEquals(ThemePreference.SYSTEM, state.theme)
        assertEquals(AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES, state.fileSizeLimitBytes)
    }

    @Test
    fun `after deleting, the field follows the defaults again`() = runTest {
        val settings = FakeSettings(AppSettings(fileSizeLimitBytes = 30 * mib))
        val (presenter, _) = loaded(settings)
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("40"))
        runCurrent()

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals("1", presenter.state.value.fileSizeLimitText)
        assertNull(presenter.state.value.fileSizeProblem)
    }

    @Test
    fun `leaving preferences during a confirmed wipe does not interrupt deletion or locale reset`() = runTest {
        val settings = FakeSettings(AppSettings(language = AppLanguage.ENGLISH))
        val gate = CompletableDeferred<Unit>()
        settings.deleteGate = gate
        val owner = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, owner)
        runCurrent()
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        owner.cancel()
        gate.complete(Unit)
        runCurrent()
        assertEquals(AppSettings(appLockGeneration = 1), settings.stored.value)
        assertEquals(listOf("disconnect", "deleteAllData", "apply(SYSTEM)"), calls)
    }

    @Test
    fun `while cleanup runs navigation is blocked and a newer language choice wins across presenters`() = runTest {
        val settings = FakeSettings(AppSettings(language = AppLanguage.ENGLISH))
        val (first, events) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.deleteReturnGate = gate
        first.onIntent(PreferencesIntent.RequestDelete)
        first.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        first.onIntent(PreferencesIntent.Close)
        first.onIntent(PreferencesIntent.OpenGuide)
        first.onIntent(PreferencesIntent.OpenLicenses)
        val (second, _) = loaded(settings)
        second.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()
        assertTrue(events.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(AppLanguage.TURKISH, settings.stored.value.language)
        assertEquals("apply(TURKISH)", calls.last())
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
    }

    @Test
    fun `a queued language overtaken by another presenter cannot overwrite the newer choice`() = runTest {
        val settings = FakeSettings()
        val (first, _) = loaded(settings)
        val (second, _) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.callGates["setTheme(DARK)"] = gate
        first.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        first.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()
        second.onIntent(PreferencesIntent.SetLanguage(AppLanguage.ENGLISH))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(AppLanguage.ENGLISH, settings.stored.value.language)
        assertEquals("apply(ENGLISH)", calls.last())
    }

    @Test
    fun `a failed settings erase cannot infer erasure from read fallback defaults`() = runTest {
        val settings = FakeSettings(AppSettings(language = AppLanguage.TURKISH))
        val (presenter, _) = loaded(settings)
        settings.deleteFailure = IOException("still stored")
        settings.stored.value = AppSettings()
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("disconnect", "deleteAllData"), calls)
        assertEquals(1, settings.observed)
        assertEquals(PreferencesError.DeleteFailed, presenter.state.value.error)
    }

    @Test
    fun `a failed policy reset keeps the confirmed lock editable without reopening settings`() = runTest {
        val locked = AppSettings(language = AppLanguage.TURKISH, theme = ThemePreference.DARK).withNewAppLock(true, 60)
        val settings = FakeSettings(locked)
        val (presenter, events) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.deleteReturnGate = gate
        settings.policyResetFailure = IOException("lock file unavailable")
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals(ThemePreference.SYSTEM, presenter.state.value.theme)
        gate.complete(Unit)
        runCurrent()
        assertEquals(PreferencesError.DeleteFailed, presenter.state.value.error)
        assertTrue(events.isEmpty())
        assertEquals("apply(SYSTEM)", calls.last())
        assertTrue(presenter.state.value.appLockEnabled)
        auth.success = true
        presenter.onIntent(PreferencesIntent.SetAppLock(false))
        runCurrent()
        assertTrue("prompt" in calls)
        assertFalse(settings.stored.value.appLockEnabled)
        assertEquals(locked.appLockGeneration + 1, settings.stored.value.appLockGeneration)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `cleanup failure after settings reset restores system language but still offers retry`() = runTest {
        val settings = FakeSettings(AppSettings(language = AppLanguage.TURKISH, fileSizeLimitBytes = 5 * mib))
        val (presenter, events) = loaded(settings)
        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("bad"))
        settings.deleteReturnGate = CompletableDeferred<Unit>().apply { completeExceptionally(SettingsClearedException(IOException("web"))) }
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals("apply(SYSTEM)", calls.last())
        assertEquals(AppLanguage.SYSTEM, presenter.state.value.language)
        assertEquals(PreferencesError.DeleteFailed, presenter.state.value.error)
        assertNull(presenter.state.value.fileSizeProblem)
        assertEquals((AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES / mib).toString(), presenter.state.value.fileSizeLimitText)
        assertTrue(events.isEmpty())
        settings.deleteReturnGate = null
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
    }

    @Test
    fun `nothing is deleted when the connection could not be ended`() = runTest {
        val settings = FakeSettings(AppSettings(language = AppLanguage.ENGLISH))
        val (presenter, events) = loaded(settings)
        disconnectFailure = IllegalStateException("still connected")

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(listOf("disconnect"), calls)
        assertEquals(PreferencesError.DeleteFailed, presenter.state.value.error)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        assertEquals(AppLanguage.ENGLISH, settings.stored.value.language)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a failed deletion says so, and asking again finishes it`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)
        settings.deleteFailure = IOException("could not delete")

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(listOf("disconnect", "deleteAllData"), calls)
        assertEquals(PreferencesError.DeleteFailed, presenter.state.value.error)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        assertTrue(presenter.state.value.canEdit)
        assertEquals(emptyList(), events)

        settings.deleteFailure = null
        calls.clear()
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(listOf("disconnect", "deleteAllData", "apply(SYSTEM)"), calls)
        assertNull(presenter.state.value.error)
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
    }

    @Test
    fun `nothing changes while deleting`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.deleteGate = CompletableDeferred()
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("9"))
        presenter.onIntent(PreferencesIntent.CancelDelete)
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        assertEquals(DataDeletion.Deleting, presenter.state.value.deletion)
        assertEquals("1", presenter.state.value.fileSizeLimitText)

        settings.deleteGate!!.complete(Unit)
        runCurrent()

        assertEquals(listOf("disconnect", "deleteAllData", "apply(SYSTEM)"), calls)
        assertEquals(AppSettings(appLockGeneration = 1), settings.stored.value)
    }

    @Test
    fun `changes made before confirming are stored before the deletion`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        settings.saveGate = CompletableDeferred()

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("setTheme(DARK)"), calls)

        settings.saveGate!!.complete(Unit)
        runCurrent()

        assertEquals(listOf("setTheme(DARK)", "disconnect", "deleteAllData", "apply(SYSTEM)"), calls)
        assertEquals(AppSettings(appLockGeneration = 1), settings.stored.value)
    }

    @Test
    fun `licenses and close are events`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)

        presenter.onIntent(PreferencesIntent.OpenLicenses)
        presenter.onIntent(PreferencesIntent.Close)
        runCurrent()

        assertEquals(listOf(PreferencesEvent.OpenLicenses, PreferencesEvent.Close), events)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `the usage guide is an event, open at any time`() = runTest {
        val settings = FakeSettings(AppSettings(guideSeen = true))
        val (presenter, events) = loaded(settings)

        presenter.onIntent(PreferencesIntent.OpenGuide)
        runCurrent()

        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.OpenGuide), events)
        assertEquals(emptyList(), calls, "opening the guide stores nothing")
    }

    @Test
    fun `an event sent while nobody collects waits for the next collector`() = runTest {
        val settings = FakeSettings()
        val presenter = presenter(settings)
        runCurrent()

        presenter.onIntent(PreferencesIntent.Close)
        val events = mutableListOf<PreferencesEvent>()
        backgroundScope.launch { presenter.events.collect { events += it } }
        runCurrent()

        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.Close), events)
    }

    @Test
    fun `no event is dropped while nobody collects, the deletion's included`() = runTest {
        val settings = FakeSettings()
        val presenter = presenter(settings)
        runCurrent()

        repeat(500) {
            presenter.onIntent(PreferencesIntent.OpenLicenses)
            presenter.onIntent(PreferencesIntent.Close)
        }
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("disconnect", "deleteAllData", "apply(SYSTEM)"), calls)

        val events = mutableListOf<PreferencesEvent>()
        backgroundScope.launch { presenter.events.collect { events += it } }
        runCurrent()

        assertEquals(1001, events.size)
        assertEquals(500, events.count { it == PreferencesEvent.OpenLicenses })
        assertEquals(500, events.count { it == PreferencesEvent.Close })
        assertEquals(PreferencesEvent.DataDeleted, events.last())
    }

    @Test
    fun `a quick second language is applied last, even if the first one is observed during its write`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)
        val turkishGate = CompletableDeferred<Unit>()
        settings.callGates["setLanguage(TURKISH)"] = turkishGate

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.ENGLISH))
        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()
        // English's observation arrived only while Turkish's write waits.
        assertEquals(AppLanguage.ENGLISH, presenter.state.value.language)

        turkishGate.complete(Unit)
        runCurrent()

        assertEquals(
            listOf("setLanguage(ENGLISH)", "apply(ENGLISH)", "setLanguage(TURKISH)", "apply(TURKISH)"),
            calls,
        )
        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
    }

    @Test
    fun `a deletion right after a language choice resets the locale last, even if the choice is observed during it`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.deleteGate = gate

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.ENGLISH))
        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        // English's observation arrived only while the deletion waits.
        assertEquals(AppLanguage.ENGLISH, presenter.state.value.language)

        gate.complete(Unit)
        runCurrent()

        assertEquals(
            listOf("setLanguage(ENGLISH)", "apply(ENGLISH)", "disconnect", "deleteAllData", "apply(SYSTEM)"),
            calls,
        )
        assertEquals(AppLanguage.SYSTEM, presenter.state.value.language)
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
    }

    @Test
    fun `an upstream cancellation of observing, with the scope alive, still lets saves show`() = runTest {
        val stored = MutableStateFlow(AppSettings())
        val settings = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow {
                emit(stored.value)
                throw kotlinx.coroutines.CancellationException("upstream gave up")
            }

            override suspend fun setLanguage(language: AppLanguage) {
                stored.value = stored.value.copy(language = language)
            }

            override suspend fun setTheme(theme: ThemePreference) {
                stored.value = stored.value.copy(theme = theme)
            }

            override suspend fun setFileSizeLimit(bytes: Long) {
                stored.value = stored.value.copy(fileSizeLimitBytes = bytes)
            }

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() {
                stored.value = AppSettings()
            }
        }
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        runCurrent()
        assertFalse(presenter.state.value.loading)

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()

        assertEquals(ThemePreference.DARK, presenter.state.value.theme)
        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
        assertEquals(listOf("apply(TURKISH)"), calls)
    }

    @Test
    fun `writes stored before observing fails, but never observed, still show`() = runTest {
        var stored = AppSettings(fileSizeLimitBytes = 4 * mib)
        val breakObserving = CompletableDeferred<Unit>()
        val settings = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow {
                emit(stored)
                breakObserving.await()
                throw IOException("observation broke before showing the writes")
            }

            override suspend fun setLanguage(language: AppLanguage) {
                stored = stored.copy(language = language)
            }

            override suspend fun setTheme(theme: ThemePreference) {
                stored = stored.copy(theme = theme)
            }

            override suspend fun setFileSizeLimit(bytes: Long) {
                stored = stored.copy(fileSizeLimitBytes = bytes)
            }

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() {
                stored = AppSettings()
            }
        }
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        runCurrent()

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("12"))
        runCurrent()
        assertEquals(AppLanguage.SYSTEM, presenter.state.value.language)

        breakObserving.complete(Unit)
        runCurrent()

        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
        assertEquals(ThemePreference.DARK, presenter.state.value.theme)
        assertEquals(12 * mib, presenter.state.value.fileSizeLimitBytes)
        assertEquals("12", presenter.state.value.fileSizeLimitText)
        assertFalse(presenter.state.value.loading)
    }

    @Test
    fun `an older write observed late, just before observing fails, does not replace a newer write`() = runTest {
        var stored = AppSettings()
        val late = kotlinx.coroutines.channels.Channel<AppSettings>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val settings = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow {
                emit(stored)
                for (value in late) emit(value)
                throw IOException("observation broke after a late value")
            }

            override suspend fun setLanguage(language: AppLanguage) = error("Not called")

            override suspend fun setTheme(theme: ThemePreference) {
                stored = stored.copy(theme = theme)
            }

            override suspend fun setFileSizeLimit(bytes: Long) = error("Not called")

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() = error("Not called")
        }
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        runCurrent()

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        runCurrent()
        val afterFirst = stored
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.LIGHT))
        runCurrent()

        late.send(afterFirst)
        late.close()
        runCurrent()

        assertEquals(ThemePreference.LIGHT, presenter.state.value.theme)
    }

    @Test
    fun `a deletion done before observing fails, but never observed, still shows the defaults`() = runTest {
        var stored = AppSettings(AppLanguage.ENGLISH, ThemePreference.DARK, 9 * mib)
        val breakObserving = CompletableDeferred<Unit>()
        val settings = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow {
                emit(stored)
                breakObserving.await()
                throw IOException("observation broke before showing the deletion")
            }

            override suspend fun setLanguage(language: AppLanguage) = error("Not called")

            override suspend fun setTheme(theme: ThemePreference) = error("Not called")

            override suspend fun setFileSizeLimit(bytes: Long) = error("Not called")

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() {
                stored = AppSettings()
            }
        }
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        runCurrent()

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        breakObserving.complete(Unit)
        runCurrent()

        val state = presenter.state.value
        assertEquals(AppLanguage.SYSTEM, state.language)
        assertEquals(ThemePreference.SYSTEM, state.theme)
        assertEquals(AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES, state.fileSizeLimitBytes)
        assertEquals("1", state.fileSizeLimitText)
    }

    @Test
    fun `a settings store that cannot be read does not crash the scope`() = runTest {
        val broken = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow { throw IOException("unreadable") }

            override suspend fun setLanguage(language: AppLanguage) = error("Not called")

            override suspend fun setTheme(theme: ThemePreference) = error("Not called")

            override suspend fun setFileSizeLimit(bytes: Long) = error("Not called")

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() = error("Not called")
        }
        val presenter = DefaultPreferencesPresenter(broken, locales, disconnector, backgroundScope)
        runCurrent()

        assertTrue(presenter.state.value.loading)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `changes still show after the store stops being observable`() = runTest {
        val stored = MutableStateFlow(AppSettings())
        val settings = object : SettingsRepository {
            override fun observe(): Flow<AppSettings> = kotlinx.coroutines.flow.flow {
                emit(stored.value)
                throw IOException("observation broke")
            }

            override suspend fun setLanguage(language: AppLanguage) {
                stored.value = stored.value.copy(language = language)
            }

            override suspend fun setTheme(theme: ThemePreference) {
                stored.value = stored.value.copy(theme = theme)
            }

            override suspend fun setFileSizeLimit(bytes: Long) {
                stored.value = stored.value.copy(fileSizeLimitBytes = bytes)
            }

            override suspend fun markGuideSeen() = error("Not called")

            override suspend fun acceptPreviewNotice() = error("Not called")

            override suspend fun deleteAllData() {
                stored.value = AppSettings()
            }
        }
        val presenter = DefaultPreferencesPresenter(settings, locales, disconnector, backgroundScope)
        runCurrent()
        assertFalse(presenter.state.value.loading)

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        presenter.onIntent(PreferencesIntent.EditFileSizeLimit("33"))
        runCurrent()

        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
        assertEquals(ThemePreference.DARK, presenter.state.value.theme)
        assertEquals(33 * mib, presenter.state.value.fileSizeLimitBytes)
        assertNull(presenter.state.value.error)

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        val state = presenter.state.value
        assertEquals(AppLanguage.SYSTEM, state.language)
        assertEquals(ThemePreference.SYSTEM, state.theme)
        assertEquals(AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES, state.fileSizeLimitBytes)
        assertEquals("1", state.fileSizeLimitText)
    }

    @Test
    fun `while observing works, a write that returns late does not hide a newer stored value`() = runTest {
        val settings = FakeSettings()
        val (presenter, _) = loaded(settings)

        /** [intent]'s write is stored, then [newer] is stored and observed, then the write returns. */
        fun writeReturningLate(intent: PreferencesIntent, newer: (AppSettings) -> AppSettings) {
            val gate = CompletableDeferred<Unit>()
            settings.returnGate = gate
            presenter.onIntent(intent)
            runCurrent()
            settings.stored.value = newer(settings.stored.value)
            runCurrent()
            gate.complete(Unit)
            runCurrent()
        }

        writeReturningLate(PreferencesIntent.SetLanguage(AppLanguage.TURKISH)) { it.copy(language = AppLanguage.ENGLISH) }
        assertEquals(AppLanguage.ENGLISH, presenter.state.value.language)

        writeReturningLate(PreferencesIntent.SetTheme(ThemePreference.DARK)) { it.copy(theme = ThemePreference.LIGHT) }
        assertEquals(ThemePreference.LIGHT, presenter.state.value.theme)

        writeReturningLate(PreferencesIntent.EditFileSizeLimit("5")) { it.copy(fileSizeLimitBytes = 6 * mib) }
        assertEquals(6 * mib, presenter.state.value.fileSizeLimitBytes)
        assertNull(presenter.state.value.error)
    }

    @Test
    fun `while observing works, a deletion that returns late does not hide a newer stored value`() = runTest {
        val settings = FakeSettings(AppSettings(theme = ThemePreference.DARK))
        val (presenter, events) = loaded(settings)
        val gate = CompletableDeferred<Unit>()
        settings.deleteReturnGate = gate

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()
        settings.stored.value = settings.stored.value.copy(theme = ThemePreference.LIGHT, fileSizeLimitBytes = 2 * mib)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(ThemePreference.LIGHT, presenter.state.value.theme)
        assertEquals(2 * mib, presenter.state.value.fileSizeLimitBytes)
        assertEquals("2", presenter.state.value.fileSizeLimitText)
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)
    }

    @Test
    fun `a language stored but not applied is an error, and later work still runs`() = runTest {
        val settings = FakeSettings()
        val (presenter, events) = loaded(settings)
        applyFailure = IllegalStateException("no activity")

        presenter.onIntent(PreferencesIntent.SetLanguage(AppLanguage.TURKISH))
        runCurrent()

        assertEquals(listOf("setLanguage(TURKISH)", "apply(TURKISH)"), calls)
        assertEquals(AppLanguage.TURKISH, presenter.state.value.language)
        assertEquals(PreferencesError.SaveFailed, presenter.state.value.error)

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.DARK))
        runCurrent()
        assertEquals(ThemePreference.DARK, settings.stored.value.theme)
        assertNull(presenter.state.value.error)

        presenter.onIntent(PreferencesIntent.RequestDelete)
        presenter.onIntent(PreferencesIntent.ConfirmDelete)
        runCurrent()

        assertEquals(
            listOf("setLanguage(TURKISH)", "apply(TURKISH)", "setTheme(DARK)", "disconnect", "deleteAllData", "apply(SYSTEM)"),
            calls,
        )
        assertEquals(AppSettings(appLockGeneration = 1), settings.stored.value)
        assertEquals(DataDeletion.Idle, presenter.state.value.deletion)
        assertNull(presenter.state.value.error)
        assertEquals(listOf<PreferencesEvent>(PreferencesEvent.DataDeleted), events)

        presenter.onIntent(PreferencesIntent.SetTheme(ThemePreference.LIGHT))
        runCurrent()
        assertEquals(ThemePreference.LIGHT, settings.stored.value.theme)
    }

    @Test
    fun `printing the presenter shows its name only`() = runTest {
        assertEquals("DefaultPreferencesPresenter", presenter(FakeSettings()).toString())
    }
}
