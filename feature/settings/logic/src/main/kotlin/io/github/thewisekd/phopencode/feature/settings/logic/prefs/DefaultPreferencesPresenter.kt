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
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesPresenter
import io.github.thewisekd.phopencode.feature.settings.logic.contract.PreferencesState
import kotlin.coroutines.cancellation.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * The preferences: language, theme, app lock, file size limit, and deleting the app's data.
 *
 * - The state follows [SettingsRepository.observeForAppLock], collected in [scope] after a `yield()`. Until
 *   its first value the screen is loading and every change is ignored; a store that cannot be read
 *   leaves it loading rather than showing defaults that a change would then overwrite.
 * - Every write, and the deletion, runs in one worker in [scope], one at a time, in the order the
 *   intents came, so the last change made is the one stored. A failed write sets
 *   [PreferencesError.SaveFailed]; a successful one clears the error.
 * - While observing works, the stored language, theme and limit in the state come from it alone, so
 *   a write that returns late never hides a newer stored value. The presenter also keeps the
 *   settings as it knows them stored: the first observed value, with each later successful write
 *   or deletion on top, in order (later observed values may be late copies of older writes, so
 *   they never change it). When observing has failed or finished, the state shows that snapshot at
 *   once, so a write stored but never observed still shows; after that, a successful write puts its
 *   value in the state itself, and a deletion the defaults, so the screen stays right (the contract has no error for a failed read, so that failure itself
 *   is not shown).
 * - Every port call in the worker is guarded: an exception that is not the scope's own cancellation
 *   becomes the contract's error, and the worker goes on with the next item.
 * - Observing has ended once it failed, finished, or was cancelled from upstream while [scope] is
 *   still active; only the cancellation of [scope] itself is rethrown.
 * - A language is applied with [LocaleApplier] only once stored, and it is exactly the language
 *   written (the system's after a deletion), never one read back from observing; see "Single
 *   writer". If storing worked but applying did not, the state shows the stored language (the state follows what was stored) with
 *   [PreferencesError.SaveFailed], since the choice did not take effect; choosing it again retries.
 *   The theme is only stored: the app applies it from the stored settings.
 * - The limit field takes whole mebibytes in ASCII digits, spaces around them ignored. A valid
 *   value is stored in bytes; anything else sets a [FileSizeProblem] and stores nothing. The field
 *   follows the stored limit until the user types in it, and again after all data is deleted.
 * - Deleting needs [PreferencesIntent.RequestDelete], then [PreferencesIntent.ConfirmDelete]. The
 *   worker ends the connection with [Disconnector]; only if that worked does it call
 *   [SettingsRepository.deleteAllData], which removes what the app stored on the phone and nothing
 *   else. The state shows the defaults, the language goes back to the system's, then
 *   [PreferencesEvent.DataDeleted] is sent; if only that last locale call fails, the data is still
 *   gone and the event is still sent. Any failure before that sets [PreferencesError.DeleteFailed] and returns to [DataDeletion.Idle], so asking again
 *   finishes the job.
 *
 * Single writer: each presenter's worker stores and applies one choice fully before the next.
 * Language writes and deletion also share a process-wide lock across destinations, so the last choice made
 * is the last one written and the last one applied; that is why the written language is applied,
 * not what observing shows at that moment, which may still be an earlier write of this same
 * worker. The state and the applied locale are correct under that assumption. Interleavings with
 * another concurrent writer of the settings are out of scope (accepted for P10.8).
 *
 * App lock is also changed by other destinations. Its fields and generation follow live reads and are
 * compared again in storage after authentication. No prompt result is saved or reused.
 * Nothing is sent to a server, and no process is stopped. The state holds preferences only.
 *
 * @param settings The stored preferences.
 * @param locales Puts a stored language on screen at once.
 * @param disconnector Ends the active connection before all data is deleted.
 * @param scope The destination's scope; only a confirmed wipe already underway outlives it.
 */
class DefaultPreferencesPresenter(
    private val settings: SettingsRepository,
    private val locales: LocaleApplier,
    private val disconnector: Disconnector,
    private val scope: CoroutineScope,
    private val authentication: AppLockAuthentication? = null,
) : PreferencesPresenter {
    private val mutableState = MutableStateFlow(PreferencesState())

    override val state: StateFlow<PreferencesState> = mutableState.asStateFlow()

    /** Unlimited, so `trySend` never drops an event, [PreferencesEvent.DataDeleted] above all. */
    private val eventChannel = Channel<PreferencesEvent>(Channel.UNLIMITED)

    override val events: Flow<PreferencesEvent> = eventChannel.receiveAsFlow()

    /** Guards [edited] and every state change that reads the state first. */
    private val lock = Any()

    /** Guarded by [lock]: whether the user typed in the limit field, so it no longer follows the store. */
    private var edited = false

    /** Guarded by [lock]: whether [SettingsRepository.observe] failed or finished, so it shows no more changes. */
    private var observationEnded = false

    /**
     * Guarded by [lock]: the settings as this presenter, the single writer, knows them to be stored:
     * the first observed value, then each successful write or deletion on top, in order. Later
     * observed values only update app lock (which may change externally). Null until the first read.
     */
    private var known: AppSettings? = null

    /** Guarded by [lock]. Even changing away and back invalidates an outstanding prompt. */
    private var lockRevision = 0L

    private val work = Channel<Work>(Channel.UNLIMITED)

    init {
        scope.launch {
            yield()
            read()
        }
        scope.launch {
            yield()
            for (item in work) run(item)
        }
    }

    override fun onIntent(intent: PreferencesIntent) {
        when (intent) {
            is PreferencesIntent.SetLanguage -> enqueue(Work.Language(intent.language))
            is PreferencesIntent.SetTheme -> enqueue(Work.Theme(intent.theme))
            is PreferencesIntent.SetAppLock -> changeLock(enabled = intent.enabled)
            is PreferencesIntent.SetAppLockGrace -> changeLock(grace = intent.seconds)
            is PreferencesIntent.EditFileSizeLimit -> editLimit(intent.text)
            PreferencesIntent.RequestDelete -> synchronized(lock) {
                mutableState.update {
                    if (it.canEdit && it.deletion == DataDeletion.Idle) it.copy(deletion = DataDeletion.Confirming) else it
                }
            }
            PreferencesIntent.CancelDelete -> synchronized(lock) {
                mutableState.update {
                    if (it.deletion == DataDeletion.Confirming) it.copy(deletion = DataDeletion.Idle) else it
                }
            }
            PreferencesIntent.ConfirmDelete -> synchronized(lock) {
                val current = mutableState.value
                if (current.canEdit && current.deletion == DataDeletion.Confirming) {
                    mutableState.value = current.copy(deletion = DataDeletion.Deleting)
                    work.trySend(Work.DeleteAll())
                }
            }
            PreferencesIntent.DismissError -> synchronized(lock) { mutableState.update { it.copy(error = null) } }
            PreferencesIntent.OpenLicenses -> navigate(PreferencesEvent.OpenLicenses)
            PreferencesIntent.OpenGuide -> navigate(PreferencesEvent.OpenGuide)
            PreferencesIntent.Close -> navigate(PreferencesEvent.Close)
        }
    }

    private fun navigate(event: PreferencesEvent) = synchronized(lock) {
        if (mutableState.value.appLockBusy) lockRevision++
        if (state.value.deletion != DataDeletion.Deleting) eventChannel.trySend(event)
    }

    private fun changeLock(enabled: Boolean? = null, grace: Int? = null): Unit = synchronized(lock) {
        val current = mutableState.value
        if (!current.canEdit || current.deletion != DataDeletion.Idle) return
        if (grace != null && (!current.appLockEnabled || grace !in AppSettings.APP_LOCK_GRACE_OPTIONS)) return
        val expected = known ?: return
        // A completed write can still be on its way to the screen. Never turn a grace tap into a toggle.
        if (expected.appLockEnabled != current.appLockEnabled || expected.appLockGraceSeconds != current.appLockGraceSeconds) return
        val target = expected.copy(
            appLockEnabled = enabled ?: current.appLockEnabled,
            appLockGraceSeconds = grace ?: current.appLockGraceSeconds,
        )
        if (expected.sameAppLockAs(target)) return
        mutableState.value = current.copy(appLockBusy = true, error = null)
        work.trySend(Work.AppLock(expected, target, lockRevision))
    }

    private fun enqueue(item: Work) {
        synchronized(lock) {
            if (mutableState.value.canEdit) work.trySend(item)
        }
    }

    private fun editLimit(text: String) {
        synchronized(lock) {
            if (!mutableState.value.canEdit) return
            edited = true
            val parsed = parseMib(text)
            mutableState.update { it.copy(fileSizeLimitText = text, fileSizeProblem = parsed.problem) }
            parsed.mib?.let { work.trySend(Work.Limit(it * PreferencesState.BYTES_PER_MIB)) }
        }
    }

    private suspend fun read() {
        try {
            settings.observeForAppLock().collect { stored ->
                synchronized(lock) {
                    val previous = known
                    if (previous == null || !previous.sameAppLockAs(stored)) {
                        lockRevision++
                        known = previous?.withLockFrom(stored) ?: stored
                    }
                    mutableState.update { show(it.copy(loading = false), stored) }
                }
            }
        } catch (e: CancellationException) {
            // Rethrown only when this presenter's own scope is cancelled; an upstream one ends observing.
            currentCoroutineContext().ensureActive()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Unreadable: stay loading, so no change can overwrite settings never shown.
        }
        // Failed or finished: show the writes it never showed; from now on, writes show themselves.
        synchronized(lock) {
            observationEnded = true
            known?.let { stored -> mutableState.update { show(it, stored) } }
        }
    }

    private fun AppSettings.withLockFrom(stored: AppSettings) = copy(
        appLockEnabled = stored.appLockEnabled,
        appLockGraceSeconds = stored.appLockGraceSeconds,
        appLockGeneration = stored.appLockGeneration,
    )

    /** Under [lock]: [state] showing [stored]; the limit field follows it unless the user typed. */
    private fun show(state: PreferencesState, stored: AppSettings): PreferencesState =
        state.copy(
            language = stored.language,
            theme = stored.theme,
            appLockEnabled = stored.appLockEnabled,
            appLockGraceSeconds = stored.appLockGraceSeconds,
            fileSizeLimitBytes = stored.fileSizeLimitBytes,
            fileSizeLimitText = if (edited) state.fileSizeLimitText else mibText(stored.fileSizeLimitBytes),
        )

    private suspend fun run(item: Work) {
        when (item) {
            is Work.Language -> localeWrites.withLock {
                if (item.order < appliedOrder) return@withLock
                val stored = save({ settings.setLanguage(item.language) }) { it.copy(language = item.language) }
                if (stored) appliedOrder = item.order
                // Exactly what was written: see "Single writer" in the class comment.
                if (stored && failsWith { locales.apply(item.language) }) {
                    synchronized(lock) { mutableState.update { it.copy(error = PreferencesError.SaveFailed) } }
                }
            }
            is Work.Theme -> save({ settings.setTheme(item.theme) }) { it.copy(theme = item.theme) }
            is Work.AppLock -> updateLock(item)
            is Work.Limit -> save({ settings.setFileSizeLimit(item.bytes) }) { it.copy(fileSizeLimitBytes = item.bytes) }
            // Once started, a confirmed wipe must finish even if its screen leaves the stack.
            is Work.DeleteAll -> withContext(NonCancellable) { localeWrites.withLock { deleteAll(item.order) } }
        }
    }

    private suspend fun updateLock(item: Work.AppLock) {
        val target = item.target
        try {
            if (synchronized(lock) { item.revision != lockRevision }) return
            if (item.expected.appLockEnabled != target.appLockEnabled) {
                var available = false
                var authorized = false
                val failed = failsWith {
                    available = authentication?.canAuthenticate() == true
                    authorized = available && (target.appLockEnabled ||
                        authentication?.authenticateToDisable(item.expected) { saveLock(item) } == true)
                }
                if (failed || !authorized) {
                    val error = if (available) PreferencesError.AuthenticationFailed
                        else PreferencesError.AuthenticationUnavailable
                    synchronized(lock) {
                        if (item.revision == lockRevision) mutableState.update { it.copy(error = error) }
                    }
                    return
                }
            }
            // Disabling runs the save inside the authenticated request above.
            if (target.appLockEnabled) saveLock(item)
        } finally {
            synchronized(lock) { mutableState.update { it.copy(appLockBusy = false) } }
        }
    }

    private suspend fun saveLock(item: Work.AppLock): Boolean {
        currentCoroutineContext().ensureActive()
        if (synchronized(lock) { item.revision != lockRevision }) return false
        val target = item.target
        return save({
            check(settings.compareAndSetAppLock(item.expected, target.appLockEnabled, target.appLockGraceSeconds))
        }) {
            // A live observation may already have delivered a newer lock while saving.
            if (item.revision != lockRevision) it else it.withNewAppLock(target.appLockEnabled, target.appLockGraceSeconds)
        }
    }

    /**
     * Runs one write; if it was stored, records it in [known] with [change], shows it once observing
     * has ended, and returns true.
     */
    private suspend fun save(write: suspend () -> Unit, change: (AppSettings) -> AppSettings): Boolean {
        val failed = failsWith { write() }
        synchronized(lock) {
            if (failed) {
                mutableState.update { it.copy(error = PreferencesError.SaveFailed) }
            } else {
                val stored = known?.let(change)
                known = stored
                mutableState.update {
                    // While observing works, the stored settings come from it alone; see the class comment.
                    val shown = if (observationEnded && stored != null) show(it, stored) else it
                    shown.copy(error = null)
                }
            }
        }
        return !failed
    }

    private suspend fun deleteAll(order: Long) {
        val before = synchronized(lock) { checkNotNull(known) }
        var cleared = false
        var appLockCleared = false
        val failed = failsWith {
            disconnector.disconnect()
            try {
                settings.deleteAllData()
                cleared = true
                appLockCleared = true
            } catch (partial: SettingsClearedException) {
                // An observer's defaults could be a read failure. Only the write confirms erasure.
                cleared = true
                appLockCleared = partial.appLockCleared
                throw partial
            }
        }
        if (!cleared) {
            synchronized(lock) {
                mutableState.update { it.copy(deletion = DataDeletion.Idle, error = PreferencesError.DeleteFailed) }
            }
            return
        }
        appliedOrder = maxOf(order, appliedOrder)
        // A failed policy write leaves the old lock and generation valid for the next edit.
        val defaults = if (appLockCleared) before.cleared() else AppSettings().withLockFrom(before)
        synchronized(lock) {
            edited = false
            // The reset (or a subsequent lock change) may already have reached the collector.
            val latest = known
            val reset = if (latest != null && !latest.sameAppLockAs(before)) defaults.withLockFrom(latest) else defaults
            known = reset
            mutableState.update {
                // While observing works, the stored settings come from it alone; see the class comment.
                val shown = if (observationEnded) show(it, reset) else it
                shown.copy(
                    fileSizeLimitText = mibText(shown.fileSizeLimitBytes),
                    fileSizeProblem = null,
                    deletion = DataDeletion.Idle,
                    error = if (failed) PreferencesError.DeleteFailed else null,
                )
            }
        }
        // The data is gone either way; a locale that could not be reset does not undo that.
        failsWith { locales.apply(defaults.language) }
        if (!failed) eventChannel.trySend(PreferencesEvent.DataDeleted)
    }

    /**
     * Runs [block]; true if it threw. A cancellation that is not this coroutine's own, such as a
     * timeout inside a port, is a failure too; this coroutine's own cancellation is rethrown.
     */
    private suspend fun failsWith(block: suspend () -> Unit): Boolean =
        try {
            block()
            false
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            true
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            true
        }

    override fun toString(): String = "DefaultPreferencesPresenter"

    private sealed interface Work {
        class Language(val language: AppLanguage, val order: Long = submissions.incrementAndGet()) : Work

        data class Theme(val theme: ThemePreference) : Work

        class AppLock(val expected: AppSettings, val target: AppSettings, val revision: Long) : Work

        data class Limit(val bytes: Long) : Work

        class DeleteAll(val order: Long = submissions.incrementAndGet()) : Work
    }

    private class ParsedMib(val mib: Long?, val problem: FileSizeProblem?)

    private companion object {
        // The platform has one app locale, including while a previous destination is unwinding.
        val localeWrites = Mutex()
        // A language request queued behind other local saves may reach the mutex after a newer
        // presenter has already stored its choice. Never let that stale request replace it.
        val submissions = AtomicLong()
        var appliedOrder = 0L // guarded by localeWrites

        val WHOLE_NUMBER = Regex("[+-]?[0-9]+")

        fun mibText(bytes: Long): String = (bytes / PreferencesState.BYTES_PER_MIB).toString()

        fun parseMib(text: String): ParsedMib {
            val trimmed = text.trim()
            val problem = when {
                trimmed.isEmpty() -> FileSizeProblem.Blank
                !WHOLE_NUMBER.matches(trimmed) -> FileSizeProblem.NotANumber
                else -> {
                    val value = trimmed.toLongOrNull()
                    when {
                        value == null -> if (trimmed.startsWith('-')) FileSizeProblem.TooSmall else FileSizeProblem.TooLarge
                        value < PreferencesState.MIN_FILE_SIZE_LIMIT_MIB -> FileSizeProblem.TooSmall
                        value > PreferencesState.MAX_FILE_SIZE_LIMIT_MIB -> FileSizeProblem.TooLarge
                        else -> return ParsedMib(value, null)
                    }
                }
            }
            return ParsedMib(null, problem)
        }
    }
}
