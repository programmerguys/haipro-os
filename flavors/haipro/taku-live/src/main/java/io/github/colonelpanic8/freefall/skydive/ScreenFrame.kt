package io.github.colonelpanic8.freefall.skydive

import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.scale
import io.github.colonelpanic8.freefall.control.ScreenRect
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
