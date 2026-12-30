package io.github.thewisekd.phopencode.feature.preview.ui.page

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.widget.FrameLayout
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class PreviewScreenshotTest {
    @Test fun `only the web viewport is drawn, scaled before allocation and encoded in memory`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            var drawn = false
            val web = object : PreviewWebView(activity) {
                override fun draw(canvas: Canvas) {
                    drawn = true
                    assertEquals(2048, canvas.width)
                    assertEquals(512, canvas.height)
                    canvas.drawColor(Color.BLUE)
                }
            }
            val parent = FrameLayout(activity)
            parent.addView(web)
            activity.setContentView(parent)
            web.size(4096, 1024)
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
