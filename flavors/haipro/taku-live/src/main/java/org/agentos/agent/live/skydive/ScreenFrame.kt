package org.agentos.agent.live.skydive

import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.scale
import org.agentos.agent.live.control.FrameFence
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenRect
import java.io.Closeable
import kotlin.math.sqrt

internal class ScreenFrame(
    val bitmap: Bitmap,
    screenWidth: Int,
    screenHeight: Int,
    /** Part of the same capture in physical pixels. */
    val closeUp: Bitmap? = null,
) : Closeable {
    val display = SkydiveDisplay(bitmap.width, bitmap.height, screenWidth, screenHeight)

    /** How long the screenshot took, without the wait that the system demands between two of them. */
    var tookMs = 0L

    /** The state of the screen when the capture began, see [FrameFence]. */
    var begun = 0L

    /** What the apps said about the screen at that moment, if they were asked and answered. */
    var outline: ScreenOutline? = null

    /** How long they took, side by side with the screenshot. Null when nobody asked. */
    var describedMs: Long? = null

    /** The average brightness of each cell of [FrameFence.CELL] pixels, row by row. */
    fun cells(): Pair<ByteArray, Int> {
        var small = bitmap
        // Halving it takes in every pixel. One large step would leave most of them out.
        var size = 1
        while (size < FrameFence.CELL) {
            val half = small.scale(small.width / 2, small.height / 2)
            if (small !== bitmap) small.recycle()
            small = half
            size *= 2
        }
        val pixels = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
        val columns = small.width
        small.recycle()
        return ByteArray(pixels.size) { i -> pixels[i].let { ((it shr 16 and 255) * 77 + (it shr 8 and 255) * 150 + (it and 255) * 29 shr 8).toByte() } } to columns
    }

    override fun close() {
        bitmap.recycle()
        closeUp?.recycle()
    }

    companion object {
        /** Fit H.264 baseline level 3.1 frame budget (including foldables). Takes ownership of [source]. */
        fun scaled(
            source: Bitmap,
            closeUp: ScreenRect? = null,
        ): ScreenFrame {
            val detail = closeUp?.let { software(Bitmap.createBitmap(source, it.left, it.top, it.width, it.height)) }
            val display = display(source.width, source.height)
            val resized = source.scale(display.width, display.height)
            if (resized !== source) source.recycle()
            return ScreenFrame(software(resized), display.screenWidth, display.screenHeight, detail)
        }

        /** The frame size for a screen of this size, known before the first picture. */
        fun display(
            w: Int,
            h: Int,
        ): SkydiveDisplay {
            val scale = minOf(1.0, 1280.0 / w, 1280.0 / h, sqrt(1280.0 * 720 / (w.toDouble() * h)))

            fun aligned(size: Int) = (size * scale / 16).toInt().coerceAtLeast(1) * 16
            return SkydiveDisplay(aligned(w), aligned(h), w, h)
        }

        private fun software(image: Bitmap): Bitmap {
            if (Build.VERSION.SDK_INT < 26 || image.config != Bitmap.Config.HARDWARE) return image
            return image.copy(Bitmap.Config.ARGB_8888, false).also { image.recycle() }
        }
    }
}
