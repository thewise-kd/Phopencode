package io.github.thewisekd.phopencode.feature.chat.ui.composer

import android.content.ContentProvider
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    private val reader = ImageAttachmentReader(resolver)
    private val uri = Uri.parse("content://picker/private-location.png")

    private fun provide(type: String?, open: () -> InputStream) {
        ShadowContentResolver.registerProviderInternal("picker", object : ContentProvider() {
            override fun getType(uri: Uri): String? {
                assertFalse(Looper.myLooper() == Looper.getMainLooper())
                return type
            }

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
        })
        shadowOf(resolver).registerInputStreamSupplier(uri) {
            assertFalse(Looper.myLooper() == Looper.getMainLooper())
            open()
        }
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
    fun `cancellation interrupts a blocked read and closes the stream`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        var closed = false
        provide("image/png") {
            object : InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    if (!CountDownLatch(1).await(10, TimeUnit.SECONDS)) throw AssertionError("not interrupted")
                    return -1
                }
                override fun close() { closed = true }
            }
        }
        val task = async { reader.read(uri) }
        withTimeout(5_000) { reading.await() }
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        assertTrue(closed)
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
