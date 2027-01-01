package io.github.thewisekd.phopencode.di

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import io.github.thewisekd.phopencode.connection.RestoreConnection
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SettingsClearedException
import io.github.thewisekd.phopencode.feature.catalog.logic.contract.RegistryCatalog
import io.github.thewisekd.phopencode.feature.catalog.logic.contract.SkillCatalog
import io.github.thewisekd.phopencode.feature.catalog.logic.registry.DefaultRegistryCatalog
import io.github.thewisekd.phopencode.feature.catalog.logic.skills.DefaultSkillCatalog
import io.github.thewisekd.phopencode.feature.catalog.ui.catalogModule
import io.github.thewisekd.phopencode.feature.chat.ui.chatModule
import io.github.thewisekd.phopencode.feature.connect.ui.connectModule
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferQueue
import io.github.thewisekd.phopencode.feature.files.logic.transfer.DefaultTransferQueue
import io.github.thewisekd.phopencode.feature.files.ui.filesModule
import io.github.thewisekd.phopencode.feature.git.ui.gitModule
import io.github.thewisekd.phopencode.feature.notify.ui.notifyModule
import io.github.thewisekd.phopencode.feature.preview.ui.previewModule
import io.github.thewisekd.phopencode.feature.sessions.ui.sessionsModule
import io.github.thewisekd.phopencode.feature.settings.ui.settingsModule
import io.github.thewisekd.phopencode.keepalive.FileNotificationAsks
import io.github.thewisekd.phopencode.keepalive.NotificationAsks
import io.github.thewisekd.phopencode.navigation.GuideReset
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.module.Module

/** One Koin module per feature. */
val featureModules: List<Module> = listOf(
    connectModule,
    sessionsModule,
    chatModule,
    catalogModule,
    filesModule,
    gitModule,
    notifyModule,
    previewModule,
    org.koin.dsl.module { includes(settingsModule, appLockModule) },
)

/** The Koin modules the app starts with: the core objects, then the features that use them. */
val appModules: List<Module> = coreModules + featureModules

/** Storage (secrets first), then app-owned data, even if one store failed. Only success resets navigation. */
internal class WipingSettingsRepository(
    val storage: SettingsRepository,
    private val guide: GuideReset,
    private val cleanup: suspend (storageCleared: Boolean) -> Unit,
) : SettingsRepository by storage {
    private val mutex = Mutex()

    override suspend fun deleteAllData() = mutex.withLock {
        val failures = WipeFailures()
        var storageCleared = false
        failures.attempt {
            storage.deleteAllData()
            storageCleared = true
        }
        failures.attempt { cleanup(storageCleared) }
        failures.report(settingsCleared = storageCleared)
        guide.pending.value = true
    }
}

/** Gather errors without exposing paths or URIs to the UI, which offers a retry on any failure. */
private class WipeFailures {
    private var first: IOException? = null

    inline fun attempt(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            record(e)
        }
    }

    fun record(e: Exception) {
        val failure = e as? IOException ?: IOException("Could not clear app data", e)
        first?.addSuppressed(failure) ?: run { first = failure }
    }

    fun report(settingsCleared: Boolean = false) {
        first?.let { throw if (settingsCleared) SettingsClearedException(it) else it }
    }
}

/** All of these are the instances used by the screens and services, not new stores or queues. */
internal suspend fun Koin.clearAppData(
    context: Context,
    storageCleared: Boolean = true,
    clearStorage: suspend () -> Unit = ::clearWebStorage,
) {
    val failures = WipeFailures()
    failures.attempt { (get<SkillCatalog>() as DefaultSkillCatalog).clear() }
    failures.attempt { (get<RegistryCatalog>() as DefaultRegistryCatalog).clear() }
    withContext(Dispatchers.IO) {
        failures.attempt { (get<NotificationAsks>() as FileNotificationAsks).clear() }
        // A saved activity may still point at a surviving profile. Keep the disconnect guard
        // until a successful storage wipe proves there is nothing left to reconnect to.
        if (storageCleared) failures.attempt { get<RestoreConnection>().clearDisconnectRecord() }
    }
    withContext(Dispatchers.Main.immediate) {
        // Picker callbacks and the service also run on main. Do not release a grant while an
        // invisible runner or a cancelled download's asynchronous removal still needs it.
        failures.attempt {
            val queue = get<TransferQueue>() as DefaultTransferQueue
            withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { queue.clearAll() }
                ?: throw IOException("Transfer cleanup still pending")
            failures.releaseGrants(context.contentResolver)
        }
    }
    failures.clearWebData(context, clearStorage)
    withContext(Dispatchers.IO) { failures.attempt { failures.clearCache(context.cacheDir.toPath()) } }
    failures.report()
}

private const val CLEANUP_TIMEOUT_MS = 15_000L

private fun WipeFailures.releaseGrants(resolver: ContentResolver) {
    for (grant in resolver.persistedUriPermissions.toList()) attempt {
        val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        try {
            resolver.releasePersistableUriPermission(grant.uri, flags)
        } catch (e: SecurityException) {
            // The idle transfer service may already have released it.
            if (resolver.persistedUriPermissions.any { it.uri == grant.uri }) throw e
        }
    }
}

internal suspend fun awaitWebDeletion(start: ((Boolean) -> Unit) -> Unit) {
    val done = CompletableDeferred<Boolean>()
    start { done.complete(it) }
    if (withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { done.await() } != true) {
        throw IOException("Web storage deletion incomplete")
    }
}

private suspend fun clearWebStorage() = awaitWebDeletion { completed ->
    val storage = WebStorage.getInstance()
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
        WebStorageCompat.deleteBrowsingData(storage) { completed(true) }
    } else {
        // Older providers have no completion callback. Check the origins they expose; the
        // platform cannot attest that every DOM storage file has been flushed to disk.
        storage.deleteAllData()
        storage.getOrigins { completed(it != null && it.isEmpty()) }
    }
}

/** No preview need be open: cookies, WebStorage and the HTTP cache outlive their view. */
private suspend fun WipeFailures.clearWebData(context: Context, clearStorage: suspend () -> Unit) {
    attempt {
        val cookies = withContext(Dispatchers.Main.immediate) {
            val manager = CookieManager.getInstance()
            awaitWebDeletion { completed -> manager.removeAllCookies { completed(true) } }
            manager
        }
        withContext(Dispatchers.IO) { cookies.flush() }
    }
    withContext(Dispatchers.Main.immediate) {
        attempt { clearStorage() }
        clearWebCache(context)
    }
}

@Suppress("DEPRECATION")
private fun WipeFailures.clearWebCache(context: Context) {
    attempt {
        val view = WebView(context)
        try {
            attempt { view.clearCache(true) }
            attempt { view.clearSslPreferences() }
        } finally {
            view.destroy()
        }
    }
    attempt { WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword() }
    attempt { WebViewDatabase.getInstance(context).clearFormData() }
}

/** walkFileTree does not follow symbolic links. Leave Android's cache directory in place. */
private fun WipeFailures.clearCache(root: Path) {
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            attempt { Files.deleteIfExists(file) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            if (exc !is NoSuchFileException) record(exc)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null && exc !is NoSuchFileException) record(exc)
            if (dir != root) attempt { Files.deleteIfExists(dir) }
            return FileVisitResult.CONTINUE
        }
    })
}
