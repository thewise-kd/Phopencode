package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_EDGE = 2048

/** A camera, so the button is distinguishable from the console's chat action without TalkBack. */
internal val ScreenshotIcon: ImageVector by lazy {
    ImageVector.Builder("Phopencode.PreviewScreenshot", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(androidx.compose.ui.graphics.Color.Black), strokeLineWidth = 2f, strokeLineJoin = StrokeJoin.Round) {
            moveTo(3f, 7f)
            horizontalLineTo(8f)
            lineTo(10f, 4f)
            horizontalLineTo(14f)
            lineTo(16f, 7f)
            horizontalLineTo(21f)
            verticalLineTo(20f)
            horizontalLineTo(3f)
            close()
            moveTo(16f, 13f)
            arcTo(4f, 4f, 0f, false, true, 8f, 13f)
            arcTo(4f, 4f, 0f, false, true, 16f, 13f)
            close()
        }
    }.build()
}

/** Draw only the scrolled WebView on the main thread. A window capture would include app UI,
 * including anything covering the page. Scale before allocation, never render the full document. */
internal suspend fun previewScreenshot(web: PreviewWebView): PendingImage? {
    var encoded: PendingImage? = null
    try {
        if (!web.isAttachedToWindow || !web.isShown || !web.isLaidOut || web.width <= 0 || web.height <= 0) return null
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(web.width, web.height))
        val bitmap = Bitmap.createBitmap(
            (web.width * scale).roundToInt().coerceAtLeast(1),
            (web.height * scale).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(scale, scale)
            canvas.translate(-web.scrollX.toFloat(), -web.scrollY.toFloat())
            web.draw(canvas)
            withContext(Dispatchers.Default) { encoded = bitmap.encodeScreenshot() }
        } finally {
            bitmap.recycle()
        }
        // Keep ownership in this frame until withContext returns: cancellation can discard its result.
        return encoded.also { encoded = null }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    } catch (_: OutOfMemoryError) {
        return null
    } finally {
        encoded?.close()
    }
}

private fun Bitmap.encodeScreenshot(): PendingImage? {
    val output = ScreenshotBuffer()
    try {
        if (!compress(Bitmap.CompressFormat.JPEG, 85, output) || output.overflow || output.size() == 0) return null
        val bytes = output.toByteArray()
        return try {
            PendingImage(bytes, "image/jpeg", "preview.jpg")
        } finally {
            bytes.fill(0)
        }
    } finally {
        output.wipe()
    }
}

/** Discard overflow rather than throw through the native compressor. Never grow past the cap. */
private class ScreenshotBuffer : ByteArrayOutputStream(PendingImage.MAX_BYTES) {
    var overflow = false
        private set

    override fun write(b: Int) {
        if (count == buf.size) overflow = true else super.write(b)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > buf.size - count) overflow = true else super.write(bytes, offset, length)
    }

    fun wipe() = buf.fill(0)
}
