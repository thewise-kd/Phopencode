package io.github.thewisekd.phopencode.feature.chat.ui.composer

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.CancellationSignal
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

private const val MAX_EDGE = 2048
private val providerSlots = Semaphore(2)
private val providerIo = Dispatchers.IO.asExecutor()

private class ImageInput(val type: String) {
    val buffer = ByteArray(PendingImage.MAX_BYTES + 1)
    var length = 0
    fun wipe() = buffer.fill(0)
}

/** Converts a picker grant to pixels only. Neither the provider's name nor its metadata is sent. */
internal class ImageAttachmentReader(
    private val resolver: ContentResolver,
    private val readTimeoutMillis: Long = 30_000,
    private val openStream: (Uri, CancellationSignal) -> InputStream? = { uri, signal ->
        resolver.openAssetFileDescriptor(uri, "r", signal)?.let { descriptor ->
            try {
                descriptor.createInputStream() // The stream now owns the descriptor.
            } catch (failure: Throwable) {
                descriptor.close()
                throw failure
            }
        }
    },
) {
    suspend fun read(uri: Uri): PendingImage? {
        // withContext can discard a successful result on cancellation during the return dispatch.
        var pending: PendingImage? = null
        try {
            withContext(Dispatchers.IO) {
                if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext
                var input: ImageInput? = null
                try {
                    // Keep ownership even if timeout wins just after delivery. Only our
                    // deadline is a rejection; cancellation of the chat still propagates.
                    val source = withTimeoutOrNull(readTimeoutMillis) {
                        load(uri).also { input = it }
                    } ?: return@withContext
                    if (source.length !in 1..PendingImage.MAX_BYTES) return@withContext
                    pending = transcode(source.buffer, source.length, source.type)
                } finally {
                    input?.wipe()
                }
            }
            currentCoroutineContext().ensureActive()
            return pending.also { pending = null }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Providers can disappear, revoke access, or return malformed data.
            currentCoroutineContext().ensureActive()
            return null
        } finally {
            pending?.close()
        }
    }

    // A provider can ignore both cancellation and descriptor close. Slots belong to
    // workers, not waiters: never queue retries behind abandoned reads.
    private suspend fun load(uri: Uri): ImageInput? = suspendCancellableCoroutine { waiting ->
        if (!providerSlots.tryAcquire()) {
            waiting.resume(null)
            return@suspendCancellableCoroutine
        }
        val signal = CancellationSignal()
        val stream = AtomicReference<InputStream?>()
        val recipient = AtomicReference<CancellableContinuation<ImageInput?>?>(waiting)
        val cleanup = CompletableDeferred<Unit>()
        waiting.invokeOnCancellation {
            // Drop the chat continuation even if the worker never returns.
            if (recipient.getAndSet(null) == null) return@invokeOnCancellation
            providerIo.execute {
                runCatching { stream.getAndSet(null)?.close() ?: signal.cancel() }
                cleanup.complete(Unit)
            }
        }
        providerIo.execute {
            val result = runCatching {
                readProvider(uri, signal, stream) { recipient.get() != null }
            }
            val target = recipient.getAndSet(null)
            if (target == null) {
                result.getOrNull()?.wipe()
                // Close or cancellation IPC can itself block. Count both against
                // the same slot without making either worker wait for the other.
                cleanup.invokeOnCompletion { providerSlots.release() }
                return@execute
            }
            providerSlots.release()
            // Cancellation may still win between resume and dispatch to the caller.
            result.fold(
                onSuccess = { target.resume(it) { _, late, _ -> late?.wipe() } },
                onFailure = { target.resumeWithException(it) },
            )
        }
    }

    private fun readProvider(
        uri: Uri,
        signal: CancellationSignal,
        stream: AtomicReference<InputStream?>,
        active: () -> Boolean,
    ): ImageInput? {
        if (!active()) return null
        val type = resolver.getType(uri) ?: return null
        if (type != "image/jpeg" && type != "image/png" && type != "image/webp") return null
        if (!active()) return null
        val opened = openStream(uri, signal) ?: return null
        stream.set(opened)
        var input: ImageInput? = null
        try {
            try {
                if (!active()) return null
                input = ImageInput(type)
                input.length = opened.readBounded(input.buffer, active)
            } finally {
                stream.getAndSet(null)?.close()
            }
            return input
        } catch (failure: Throwable) {
            input?.wipe()
            throw failure
        }
    }
}

private fun InputStream.readBounded(buffer: ByteArray, active: () -> Boolean): Int {
    var count = 0
    while (count < buffer.size && active()) {
        val read = read(buffer, count, minOf(DEFAULT_BUFFER_SIZE, buffer.size - count))
        if (read == -1) break
        if (read <= 0) return 0
        count += read
    }
    return count
}

private suspend fun transcode(buffer: ByteArray, length: Int, type: String): PendingImage? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeStream(buffer.inputStream(0, length), null, options)
    if (options.outMimeType != type) return null
    val width = options.outWidth
    val height = options.outHeight
    // Limit the codec's own row buffers and working set even for tiny, highly compressed files.
    if (width !in 1..32768 || height !in 1..32768 || width.toLong() * height > 64_000_000) return null
    val orientation = try {
        // API 26 requires a full 5000-byte format probe, even on small JPEGs. The unused
        // tail of this fresh input buffer is zeroed; only the EXIF reader sees the padding.
        val exif = ExifInterface(buffer.inputStream(0, maxOf(length, 5000)))
        exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }
    currentCoroutineContext().ensureActive()
    options.inJustDecodeBounds = false
    options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    options.inSampleSize = 1
    while (maxOf(width, height) > MAX_EDGE * options.inSampleSize) options.inSampleSize *= 2
    val source = BitmapFactory.decodeStream(buffer.inputStream(0, length), null, options) ?: return null
    try {
        return source.encode(orientation, type, buffer)
    } finally {
        source.recycle()
    }
}

private suspend fun Bitmap.encode(orientation: Int, type: String, buffer: ByteArray): PendingImage? {
    @Suppress("DEPRECATION") // WEBP is also available on API 26-29.
    val format = when (type) {
        "image/png" -> Bitmap.CompressFormat.PNG
        "image/webp" -> Bitmap.CompressFormat.WEBP
        else -> Bitmap.CompressFormat.JPEG
    }
    // Reuse the input allocation as a capped output sink. If recompression expands the
    // image past the wire limit, try a smaller rendering rather than truncating the file.
    var edge = minOf(MAX_EDGE, maxOf(width, height))
    while (edge > 0) {
        currentCoroutineContext().ensureActive()
        val output = ImageOutput(buffer)
        val clean = render(orientation, edge)
        try {
            if (!clean.compress(format, 90, output)) return null
        } finally {
            clean.recycle()
        }
        if (output.size in 1 until PendingImage.MAX_BYTES) {
            currentCoroutineContext().ensureActive()
            val bytes = buffer.copyOf(output.size)
            try {
                return PendingImage(bytes, type, "image.${type.substringAfter('/')}")
            } finally {
                bytes.fill(0)
            }
        }
        edge /= 2
    }
    return null
}

/** Render onto a fresh sRGB bitmap, so even embedded color profiles and HDR gain maps stay behind. */
private fun Bitmap.render(orientation: Int, edge: Int): Bitmap {
    val scale = edge.toFloat() / maxOf(width, height)
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val swap = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
    val target = Bitmap.createBitmap(if (swap) h else w, if (swap) w else h, Bitmap.Config.ARGB_8888)
    try {
        val matrix = Matrix().apply {
            setTranslate(-width / 2f, -height / 2f)
            postScale(w.toFloat() / width, h.toFloat() / height)
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(90f); postScale(1f, -1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
            postTranslate(target.width / 2f, target.height / 2f)
        }
        Canvas(target).drawBitmap(this, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return target
    } catch (failure: Throwable) {
        target.recycle()
        throw failure
    }
}

/** Android's native encoder can swallow stream exceptions; record overflow explicitly instead. */
private class ImageOutput(private val buffer: ByteArray) : OutputStream() {
    var size = 0
        private set

    override fun write(value: Int) {
        if (size < buffer.size) buffer[size++] = value.toByte()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val count = minOf(length, buffer.size - size)
        bytes.copyInto(buffer, size, offset, offset + count)
        size += count
    }
}
