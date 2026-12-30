package io.github.thewisekd.phopencode.feature.chat.ui.composer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ImageAttachmentReaderTest {
    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private lateinit var openStream: () -> InputStream
    private val reader = ImageAttachmentReader(resolver) { _, _ -> openStream() }
    private val uri = Uri.parse("content://picker/private-location.png")

    private fun provide(type: String?, open: () -> InputStream) {
        registerPicker(type) { error("unexpected descriptor") }
        openStream = {
            assertFalse(Looper.myLooper() == Looper.getMainLooper())
            open()
        }
    }

    private fun registerPicker(type: String?, open: (CancellationSignal?) -> AssetFileDescriptor?) {
        val provider = object : ContentProvider() {
            override fun getType(uri: Uri): String? {
                assertFalse(Looper.myLooper() == Looper.getMainLooper())
                return type
            }

            override fun openTypedAssetFile(
                uri: Uri,
                mimeTypeFilter: String,
                opts: Bundle?,
                signal: CancellationSignal?,
            ) = open(signal)

            override fun onCreate() = true
            override fun insert(uri: Uri, values: ContentValues?) = error("unexpected insert")
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = error("unexpected delete")
            override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) =
                error("unexpected update")
            override fun query(
                uri: Uri,
                columns: Array<out String>?,
                where: String?,
                args: Array<out String>?,
                order: String?,
            ) = error("unexpected query")
        }
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply { authority = "picker" })
        ShadowContentResolver.registerProviderInternal("picker", provider)
    }

    @Test
    fun `missing and unsupported types are rejected before opening the stream`() = runBlocking {
        for (type in listOf(null, "text/plain", "image/gif", "image/svg+xml")) {
            provide(type) { throw AssertionError("opened $type") }
            assertNull(reader.read(uri))
        }
    }

    @Test
    fun `an allowed type still has to match the decoded format`() = runBlocking {
        provide("image/jpeg") { picture().inputStream() }
        assertNull(reader.read(uri))
        provide("image/png") { "not a picture".byteInputStream() }
        assertNull(reader.read(uri))
        provide("image/webp") { throw SecurityException() }
        assertNull(reader.read(uri))
    }

    @Test
    fun `rejects a valid image with excess trailing bytes after reading at most one extra byte`() = runBlocking {
        val data = picture().copyOf(PendingImage.MAX_BYTES + 100)
        var closed = false
        val stream = object : ByteArrayInputStream(data) {
            override fun close() { closed = true }
        }
        provide("image/png") { stream }
        assertNull(reader.read(uri))
        assertTrue(closed)
        assertEquals(99, stream.available())
    }

    @Test
    fun `read failures close the stream and wipe partial input`() = runBlocking {
        lateinit var buffer: ByteArray
        var closed = false
        provide("image/png") {
            object : InputStream() {
                override fun read(): Int = error("expected a bulk read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    buffer = b
                    b[off] = 42
                    throw IOException()
                }
                override fun close() { closed = true }
            }
        }
        assertNull(reader.read(uri))
        assertTrue(closed)
        assertTrue(buffer.all { it == 0.toByte() })
    }

    @Test
    fun `cancellation signals the provider while opening a descriptor`() = runBlocking {
        val opening = CompletableDeferred<Unit>()
        val cancelled = CountDownLatch(1)
        registerPicker("image/png") { signal ->
            assertNotNull(signal).setOnCancelListener { cancelled.countDown() }
            opening.complete(Unit)
            cancelled.await(10, TimeUnit.SECONDS)
            null
        }
        val task = async { ImageAttachmentReader(resolver).read(uri) }
        withTimeout(5_000) { opening.await() }
        task.cancel()
        withTimeout(5_000) { task.join() }
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `deadline and cancellation abandon even reads surviving close and bound late workers`() = runBlocking {
        val timedOut = ProxyStream()
        val cancelled = ProxyStream()
        val opens = AtomicInteger()
        provide("image/png") {
            when (opens.incrementAndGet()) {
                1 -> timedOut
                2 -> cancelled
                else -> throw AssertionError("provider opened while both workers were stalled")
            }
        }
        val timed = ImageAttachmentReader(resolver, readTimeoutMillis = 1_000) { _, _ -> openStream() }
        try {
            val first = async { timed.read(uri) }
            withTimeout(5_000) {
                timedOut.reading.await()
                timedOut.closed.await()
                assertNull(first.await())
            }

            val second = async { reader.read(uri) }
            withTimeout(5_000) {
                cancelled.reading.await()
                second.cancel()
                cancelled.closed.await()
                second.join()
                assertTrue(second.isCancelled)
                // A retry cannot queue behind or add to abandoned workers.
                assertNull(reader.read(uri))
            }
            assertEquals(2, opens.get())
            assertEquals(42, timedOut.buffer[0].toInt())
            assertEquals(42, cancelled.buffer[0].toInt())
        } finally {
            timedOut.release.complete(Unit)
            cancelled.release.complete(Unit)
        }
        for (stream in listOf(timedOut, cancelled)) {
            withTimeout(5_000) { stream.returning.await() }
            awaitWipe(stream.buffer)
        }
        provide("image/png") { picture().inputStream() }
        assertNotNull(reader.read(uri)).close()
    }

    // Like an in-flight proxy FD read, closing the descriptor does not stop the provider
    // from writing into the supplied buffer much later.
    private class ProxyStream : InputStream() {
        val reading = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val release = CompletableFuture<Unit>()
        val returning = CompletableDeferred<Unit>()
        lateinit var buffer: ByteArray

        override fun read(): Int = error("expected a bulk read")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            buffer = b
            b[off] = 42
            reading.complete(Unit)
            release.join()
            b[off + 1] = 43
            returning.complete(Unit)
            return 2
        }

        override fun close() { closed.complete(Unit) }
    }

    private suspend fun awaitWipe(buffer: ByteArray) {
        withTimeout(5_000) {
            while (buffer.any { it != 0.toByte() }) delay(10)
        }
    }

    @Test
    fun `cancellation closes the stalled pipe while its writer stays open`() = runBlocking {
        withStalledPipe { pipe ->
            val task = async { reader.read(uri) }
            withTimeout(5_000) { pipe.reading.await() }
            task.cancel()
            withTimeout(5_000) { task.join() }
            assertFailsWith<CancellationException> { task.await() }
        }
    }

    @Test
    fun `read deadline closes a stalled pipe and rejects the image without cancelling the caller`() = runBlocking {
        withStalledPipe { pipe ->
            val timed = ImageAttachmentReader(resolver, readTimeoutMillis = 1_000) { _, _ -> openStream() }
            val task = async { timed.read(uri) }
            try {
                withTimeout(5_000) {
                    pipe.reading.await()
                    assertNull(task.await())
                }
            } finally {
                task.cancel()
            }
        }
    }

    private suspend fun withStalledPipe(checkRead: suspend (StalledPipe) -> Unit) {
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { writer ->
            writer.write(42)
            val descriptor = readEnd.fileDescriptor
            StalledPipe(readEnd).use { pipe ->
                provide("image/png") { pipe }
                checkRead(pipe)
                pipe.closed.get(5, TimeUnit.SECONDS)
                assertFalse(descriptor.valid())
                awaitWipe(pipe.buffer)
            }
        }
    }

    private class StalledPipe(readEnd: ParcelFileDescriptor) :
        FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(readEnd)) {
        val reading = CompletableDeferred<Unit>()
        lateinit var buffer: ByteArray
        val closed = CompletableFuture<Unit>()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count != -1) return count
            // Robolectric backs createPipe with a file. Model an open writer at EOF:
            // only closing the read end releases the read, even after Thread.interrupt().
            assertEquals(42, b[0].toInt())
            buffer = b
            reading.complete(Unit)
            closed.join()
            throw IOException("pipe closed")
        }

        override fun close() {
            super.close()
            closed.complete(Unit)
        }
    }

    @Test
    fun `a single bounded read yields a small PNG without source name or trailing metadata`() = runBlocking {
        val source = (picture(width = 8192, height = 128) + "private-location".encodeToByteArray())
            .copyOf(PendingImage.MAX_BYTES)
        var opens = 0
        provide("image/png") { opens++; source.inputStream() }
        assertNotNull(reader.read(uri)).use { image ->
            assertEquals(1, opens)
            assertEquals("image/png", image.mimeType)
            assertFalse("private-location" in image.fileName)
            val bytes = image.bytes
            assertTrue(bytes.size in 1 until PendingImage.MAX_BYTES)
            assertFalse("private-location" in bytes.decodeToString())
            val decoded = assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertTrue(decoded.width in 1..2048)
            assertEquals(decoded.width, decoded.height * 64)
        }
    }

    @Test
    fun `JPEG orientation is applied to the pixels and the entire EXIF including GPS is discarded`() = runBlocking {
        val jpeg = picture(format = Bitmap.CompressFormat.JPEG)
        // APP1: big-endian TIFF, orientation 6 (90 clockwise), GPS IFD with latitude reference N.
        val exif = ByteBuffer.allocate(66).apply {
            putShort(0xffe1.toShort()).putShort(64).put("Exif\u0000\u0000".encodeToByteArray())
            putShort(0x4d4d).putShort(42).putInt(8).putShort(2)
            putShort(0x112).putShort(3).putInt(1).putShort(6).putShort(0)
            putShort(0x8825.toShort()).putShort(4).putInt(1).putInt(38).putInt(0)
            putShort(1).putShort(1).putShort(2).putInt(2).putInt(0x4e000000).putInt(0)
        }.array()
        // Keep the JFIF marker first, as required by the JVM JPEG decoder.
        val offset = if (jpeg[3] == 0xe0.toByte()) 4 + ByteBuffer.wrap(jpeg).getShort(4) else 2
        val source = jpeg.copyOf(offset) + exif + jpeg.copyOfRange(offset, jpeg.size)
        provide("image/jpeg") { source.inputStream() }
        assertNotNull(reader.read(uri)).use { image ->
            val bytes = image.bytes
            assertFalse("Exif" in bytes.decodeToString())
            val decoded = assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertEquals(12, decoded.width)
            assertEquals(24, decoded.height)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `native decoder accepts WebP and preserves pixel color`() = runBlocking {
        // Robolectric ships no Linux arm64 native runtime; the legacy JVM decoder lacks WebP.
        assumeFalse(System.getProperty("os.name") == "Linux" && System.getProperty("os.arch") in listOf("aarch64", "arm64"))
        @Suppress("DEPRECATION")
        val webp = picture(format = Bitmap.CompressFormat.WEBP)
        provide("image/webp") { webp.inputStream() }
        assertNotNull(reader.read(uri)).use { image ->
            val bytes = image.bytes
            val decoded = assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertTrue(Color.red(decoded.getPixel(2, 2)) > 230)
        }
    }

    private fun picture(
        width: Int = 24,
        height: Int = 12,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        val output = ByteArrayOutputStream()
        check(bitmap.compress(format, 90, output))
        bitmap.recycle()
        return output.toByteArray()
    }
}
