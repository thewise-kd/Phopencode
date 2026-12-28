package io.github.thewisekd.phopencode.di

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import io.github.thewisekd.phopencode.StopKoinRule
import io.github.thewisekd.phopencode.ThemeSettingsFake
import io.github.thewisekd.phopencode.connection.DisconnectRecord
import io.github.thewisekd.phopencode.connection.FileDisconnectRecord
import io.github.thewisekd.phopencode.core.storage_api.SettingsRepository
import io.github.thewisekd.phopencode.core.storage_api.SettingsClearedException
import io.github.thewisekd.phopencode.keepalive.FileNotificationAsks
import io.github.thewisekd.phopencode.keepalive.NotificationAsks
import io.github.thewisekd.phopencode.navigation.GuideReset
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class DataWipeTest {
    @get:Rule val stopKoin = StopKoinRule()

    @Test
    fun `storage failure still runs cleanup and reports both failures without signalling success`() = runBlocking {
        val order = mutableListOf<String>()
        val failure = IOException("storage")
        val storage = object : SettingsRepository by ThemeSettingsFake() {
            override suspend fun deleteAllData() {
                order += "storage"
                throw failure
            }
        }
        val guide = GuideReset()
        val settings = WipingSettingsRepository(storage, guide) {
            order += "cleanup"
            throw IOException("cleanup")
        }
        val thrown = assertFailsWith<IOException> { settings.deleteAllData() }
        assertSame(failure, thrown)
        assertEquals("cleanup", thrown.suppressed.single().message)
        assertEquals(listOf("storage", "cleanup"), order)
        assertFalse(guide.pending.value)
    }

    @Test
    fun `app cleanup failure withholds guide reset and storage failure preserves restore guard`() = runBlocking {
        val koin = GlobalContext.get()
        val context = koin.get<Context>()
        val marker = koin.get<DisconnectRecord>()
        marker.record(true)
        val asks = koin.get<NotificationAsks>()
        asks.recordAsked()
        var storageFailure = true
        var webFailure = true
        val storage = object : SettingsRepository by ThemeSettingsFake() {
            override suspend fun deleteAllData() {
                if (storageFailure) throw IOException("profiles survived")
            }
        }
        val guide = GuideReset()
        val settings = WipingSettingsRepository(storage, guide) { storageCleared ->
            koin.clearAppData(context, storageCleared) { if (webFailure) throw IOException("web") }
        }
        assertFailsWith<IOException> { settings.deleteAllData() }
        assertFalse(asks.askedBefore())
        assertTrue(FileDisconnectRecord(context.noBackupFilesDir).disconnected())
        assertFalse(guide.pending.value)
        storageFailure = false
        assertFailsWith<SettingsClearedException> { settings.deleteAllData() }
        assertFalse(guide.pending.value)
        webFailure = false
        settings.deleteAllData()
        assertTrue(guide.pending.value)
        assertFalse(FileDisconnectRecord(context.noBackupFilesDir).disconnected())
    }

    @Test
    fun `web deletion waits for completion and rejects remaining origins or missing callbacks`() = runTest {
        lateinit var finish: (Boolean) -> Unit
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { awaitWebDeletion { finish = it } }
        assertFalse(waiting.isCompleted)
        finish(true)
        waiting.await()
        assertFailsWith<IOException> { awaitWebDeletion { it(false) } }
        assertFailsWith<IOException> { awaitWebDeletion { } }
        Unit
    }

    @Test
    fun `app cleanup erases both markers in memory and on disk and releases persisted grants`() = runBlocking {
        val koin = GlobalContext.get()
        val context = koin.get<Context>()
        val resolver = context.contentResolver
        val uri = Uri.parse("content://test/document")
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val asks = koin.get<NotificationAsks>()
        val record = koin.get<DisconnectRecord>()
        asks.recordAsked()
        record.record(true)
        val nested = File(context.cacheDir, "nested").apply { mkdirs() }
        File(nested, "private").writeText("local")
        val outside = File(context.filesDir, "outside").apply { mkdirs() }
        val target = File(outside, "keep").apply { createNewFile() }
        Files.createSymbolicLink(File(nested, "link").toPath(), outside.toPath())
        var cleared = false

        koin.clearAppData(context) { cleared = true }

        assertTrue(cleared)
        assertFalse(asks.askedBefore())
        assertFalse(FileNotificationAsks(context).askedBefore())
        assertFalse(record.disconnected())
        assertFalse(FileDisconnectRecord(context.noBackupFilesDir).disconnected())
        assertFalse(nested.exists())
        assertTrue(context.cacheDir.isDirectory)
        assertTrue(target.exists())
        assertTrue(resolver.persistedUriPermissions.isEmpty())
    }

    @Test
    fun `a failed marker unlink still clears cookies and cache and a retry clears the marker`() = runBlocking {
        val koin = GlobalContext.get()
        val context = koin.get<Context>()
        val marker = File(context.noBackupFilesDir, FileNotificationAsks.FILE_NAME).apply { mkdirs() }
        val obstacle = File(marker, "child").apply { createNewFile() }
        val asks = koin.get<NotificationAsks>()
        assertTrue(asks.askedBefore())
        val cached = File(context.cacheDir, "private").apply { createNewFile() }
        val cookies = CookieManager.getInstance()
        cookies.setCookie("https://example.invalid", "sample=test")
        assertTrue(cookies.hasCookies())

        assertFailsWith<IOException> { koin.clearAppData(context) {} }
        assertTrue(asks.askedBefore())
        assertFalse(cached.exists())
        assertFalse(cookies.hasCookies())
        obstacle.delete()
        koin.clearAppData(context) {}
        assertFalse(marker.exists())
    }
}
