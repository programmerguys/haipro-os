package io.github.colonelpanic8.freefall.skydive

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import io.github.colonelpanic8.freefall.control.ScreenPoint
import io.github.colonelpanic8.freefall.control.ScreenRect
import kotlin.math.roundToInt

/**
 * What the model sees on top of the screen: an enlarged area and short notes. They exist only in the
 * outgoing video. The protocol has no way to send a picture or the reason a command failed.
 */
internal class ModelView(
    private val display: SkydiveDisplay,
) {
    private val fill = Paint()
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = TEXT_SIZE }

    fun draw(
        canvas: Canvas,
        closeUp: Pair<ScreenPoint, Bitmap>?,
        note: String?,
    ) {
        closeUp?.let { (at, image) ->
            val height = inset(display).second
            // Never over the area being looked at.
            val top = if (at.y < display.height / 2) display.height - MARGIN - height else MARGIN
            val box = Rect(MARGIN, top, display.width - MARGIN, top + height)
            fill.color = Color.BLACK
            canvas.drawRect(box.left - EDGE, box.top - EDGE, box.right + EDGE, box.bottom + EDGE, fill)
            canvas.drawBitmap(image, null, box, Paint(Paint.FILTER_BITMAP_FLAG))
            panel(canvas, "HaiPro close-up of (${at.x}, ${at.y}), video only, do not tap here", box.top)
        }
        note?.let { panel(canvas, "HaiPro note: $it", if (closeUp != null && closeUp.first.y < display.height / 2) MARGIN else display.height / 2) }
    }

    private fun panel(
        canvas: Canvas,
        value: String,
        top: Int,
    ) {
        val width = display.width - 4 * MARGIN
        text.color = Color.WHITE
        val layout =
            StaticLayout.Builder
                .obtain(value, 0, value.length, text, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(MAX_LINES)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
        fill.color = Color.BLACK
        canvas.drawRect(MARGIN.toFloat(), top.toFloat(), (display.width - MARGIN).toFloat(), (top + layout.height + MARGIN).toFloat(), fill)
        canvas.save()
        canvas.translate(2f * MARGIN, top + MARGIN / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun Canvas.drawRect(left: Int, top: Int, right: Int, bottom: Int, paint: Paint) =
        drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)

    companion object {
        const val ZOOM = 2.5
        private const val MARGIN = 10
        private const val EDGE = 3
        private const val TEXT_SIZE = 20f
        private const val MAX_LINES = 6

        private fun inset(display: SkydiveDisplay) = display.width - 2 * MARGIN to (display.height * 0.4).roundToInt()

        /** The physical pixels behind a close-up of [at], which is in image pixels. */
        fun region(
            display: SkydiveDisplay,
            at: ScreenPoint,
        ): ScreenRect {
            val (w, h) = inset(display)
            val width = (w / ZOOM * display.screenWidth / display.width).roundToInt().coerceIn(1, display.screenWidth)
            val height = (h / ZOOM * display.screenHeight / display.height).roundToInt().coerceIn(1, display.screenHeight)
            val x = (at.x.toLong() * display.screenWidth / display.width).toInt()
            val y = (at.y.toLong() * display.screenHeight / display.height).toInt()
            return ScreenRect(
                (x - width / 2).coerceIn(0, display.screenWidth - width),
                (y - height / 2).coerceIn(0, display.screenHeight - height),
                width,
                height,
            )
        }
    }
}
