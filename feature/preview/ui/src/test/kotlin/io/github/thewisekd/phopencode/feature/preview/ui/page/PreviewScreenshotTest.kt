package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.widget.FrameLayout
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLegacyCanvas
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class PreviewScreenshotTest {
    // Legacy graphics records drawing commands but does not maintain the canvas matrix.
    @Implements(Canvas::class)
    class TransformCanvas : ShadowLegacyCanvas() {
        val transform = Matrix()

        @Implementation
        override fun scale(sx: Float, sy: Float) {
            transform.preScale(sx, sy)
        }

        @Implementation
        override fun translate(dx: Float, dy: Float) {
            transform.preTranslate(dx, dy)
        }
    }

    @Config(shadows = [TransformCanvas::class])
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun `only the web viewport is drawn, scaled before allocation and encoded in memory`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            var drawn = false
            val web = object : PreviewWebView(activity) {
                override fun draw(canvas: Canvas) {
                    drawn = true
                    assertEquals(2048, canvas.width)
                    assertEquals(512, canvas.height)
                    val corners = floatArrayOf(120f, 340f, 120f + width, 340f + height)
                    Shadow.extract<TransformCanvas>(canvas).transform.mapPoints(corners)
                    assertContentEquals(floatArrayOf(0f, 0f, 2048f, 512f), corners)
                    canvas.drawColor(Color.BLUE)
                }
            }
            val parent = FrameLayout(activity)
            parent.addView(web)
            activity.setContentView(parent)
            web.size(4096, 1024)
            web.scrollTo(120, 340)
            assertEquals(4096, web.width)
            assertEquals(1024, web.height)
            val image = runBlocking { previewScreenshot(web) }
            assertTrue(drawn)
            requireNotNull(image).use {
                val bytes = it.bytes
                assertTrue(bytes.size in 1..PendingImage.MAX_BYTES)
                assertEquals("image/jpeg", it.mimeType)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertEquals(2048, bitmap.width)
                assertEquals(512, bitmap.height)
                bitmap.recycle()
                bytes.fill(0)
            }
        }
    }

    @Test fun `detached, empty and failed draws never hand off an image`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val web = object : PreviewWebView(activity) {
                override fun draw(canvas: Canvas) = error("draw failed")
            }
            web.size(64, 64)
            assertNull(runBlocking { previewScreenshot(web) })
            activity.setContentView(web)
            web.size(0, 0)
            assertNull(runBlocking { previewScreenshot(web) })
            web.size(64, 64)
            assertNull(runBlocking { previewScreenshot(web) })
        }
    }

    private fun PreviewWebView.size(width: Int, height: Int) {
        layout(0, 0, width, height)
        right = width
        bottom = height
    }
}
