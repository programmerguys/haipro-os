package org.agentos.agent.live.skydive.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.agentos.agent.live.skydive.InkPoint
import org.agentos.agent.live.skydive.InputVisual
import org.agentos.agent.live.skydive.ScreenDetail
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.agentos.agent.live.skydive.SkydiveInk
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fullscreen click-through ink, labels, and live input feedback, drawn in the system's own manner:
 * labels are cards of the island's material, and every guide and touch is made of dots.
 * Only renders feedback. The service never handles touch on this window.
 * All calls must run on the main thread.
 */
@RequiresApi(26)
internal class SkydiveInkOverlay(
    context: Context,
    private val display: SkydiveDisplay,
    private val detail: () -> ScreenDetail? = { null },
) {
    private val windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private val windowContext = requireNotNull(context as? AccessibilityService) { "Taku Live 需要已连接的屏幕辅助服务。" }

    @Suppress("DEPRECATION")
    private val manager =
        checkNotNull(windowContext.getSystemService(WindowManager::class.java)).also {
            check(it.defaultDisplay.displayId == Display.DEFAULT_DISPLAY) { "Taku Live 仅支持主屏。" }
        }
    private var view: InkView? = null
    private var marksVisible = true

    val hasMarks: Boolean get() = view?.hasMarks == true

    fun setMarksVisible(visible: Boolean) {
        marksVisible = visible
        view?.setMarksVisible(visible)
    }

    fun apply(command: SkydiveInk): Boolean {
        if (command == SkydiveInk.Clear) {
            view?.clearMarks()
            return true
        }
        val layer = view ?: open() ?: return false
        layer.apply(command as SkydiveInk.Mark)
        return true
    }

    fun showInput(visual: InputVisual): Boolean {
        val layer = view ?: open() ?: return false
        layer.showInput(visual)
        return true
    }

    fun clearMarks() {
        view?.clearMarks()
    }

    fun fadeAndClearMarks() {
        view?.fadeAndClearMarks()
    }

    private fun open(): InkView? {
        val layer = InkView(windowContext)
        val params =
            WindowManager
                .LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    windowType,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    title = "Taku Live 标注"
                    if (Build.VERSION.SDK_INT >= 30) {
                        fitInsetsTypes = 0
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
        try {
            manager.addView(layer, params)
        } catch (_: WindowManager.BadTokenException) {
            return null
        } catch (_: WindowManager.InvalidDisplayException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        view = layer
        layer.setMarksVisible(marksVisible)
        return layer
    }

    fun close() {
        val layer = view ?: return
        view = null
        runCatching { manager.removeViewImmediate(layer) }
        layer.dispose()
    }

    private class Label(
        val anchor: InkPoint,
        val color: Int,
        val view: TextView,
    ) {
        val box = Rect()
    }

    /** In screen pixels. */
    private class Stroke(
        val path: Path,
        val width: Float,
        val color: Int,
        val erase: Boolean,
    )

    /** The island's card, with a dot that tells which mark the label belongs to. */
    private class LabelCard(
        private val label: TextView,
        private val ink: Int,
        private val fill: Int,
    ) : Drawable() {
        private val density = label.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val area = RectF()
        private var opacity = 255

        private fun radius() = minOf(CARD_RADIUS * density, bounds.height() / 2f)

        override fun draw(canvas: Canvas) {
            area.set(bounds)
            paint.style = Paint.Style.FILL
            paint.color = withOpacity(fill)
            canvas.drawRoundRect(area, radius(), radius(), paint)
            // A hairline keeps the dark card apart from a dark app.
            val line = density / 2
            area.inset(line / 2, line / 2)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = line
            paint.color = withOpacity(OverlayPalette.CARD_RIM)
            canvas.drawRoundRect(area, radius(), radius(), paint)
            val lines = label.layout ?: return
            paint.style = Paint.Style.FILL
            paint.color = withOpacity(ink)
            val y = bounds.top + label.paddingTop + (lines.getLineTop(0) + lines.getLineBaseline(0) + label.paint.fontMetrics.descent) / 2
            canvas.drawCircle(bounds.left + (CARD_SIDE + CARD_DOT / 2f) * density, y, CARD_DOT / 2f * density, paint)
        }

        override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius())

        private fun withOpacity(color: Int) = ColorUtils.setAlphaComponent(color, Color.alpha(color) * opacity / 255)

        override fun setAlpha(alpha: Int) {
            opacity = alpha
        }

        override fun setColorFilter(filter: ColorFilter?) {
            paint.colorFilter = filter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private class ActiveFeedback(
        val visual: InputVisual,
        val startedMs: Long,
        val staticMode: Boolean,
    )

    private inner class InkView(
        context: Context,
    ) : FrameLayout(context) {
        private val mapping = this@SkydiveInkOverlay.display
        private val scaleXpx = mapping.screenWidth.toFloat() / mapping.width
        private val scaleYpx = mapping.screenHeight.toFloat() / mapping.height
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                pathEffect = CornerPathEffect(dpF(CORNER))
            }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokes = mutableListOf<Stroke>()
        private val typefaces = mutableMapOf<Boolean, Typeface>()
        private val position = IntArray(2)
        private val labels = mutableListOf<Label>()
        private val feedbacks = mutableListOf<ActiveFeedback>()
        private val room = Rect()
        private var safe = Insets.NONE
        private val margin = dp(8)
        private var showMarks = true
        private var fadeStartMs: Long? = null

        val hasMarks: Boolean get() = strokes.any { !it.erase } || labels.isNotEmpty()

        fun setMarksVisible(visible: Boolean) {
            showMarks = visible
            val viewVisibility = if (visible) VISIBLE else GONE
            labels.forEach { it.view.visibility = viewVisibility }
            invalidate()
        }

        init {
            setWillNotDraw(false)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                requestLayout()
                insets
            }
        }

        fun showInput(visual: InputVisual) {
            feedbacks += ActiveFeedback(visual, SystemClock.uptimeMillis(), staticMode = !ValueAnimator.areAnimatorsEnabled())
            invalidate()
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val available = (MeasureSpec.getSize(widthMeasureSpec) - safe.left - safe.right - 2 * margin).coerceAtLeast(1)
            val textWidth = minOf(dp(296), available, (available * 3) / 4).coerceAtLeast(minOf(dp(220), available))
            for (label in labels) if (label.view.maxWidth != textWidth) label.view.maxWidth = textWidth
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onLayout(
            changed: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
        ) {
            getLocationOnScreen(position)
            val leftEdge = safe.left + margin
            val rightEdge = width - safe.right - margin
            val topEdge = safe.top + margin
            val bottomEdge = height - safe.bottom - margin
            room.set(leftEdge, topEdge, rightEdge, bottomEdge)
            for (i in labels.indices) {
                val label = labels[i]
                val w = label.view.measuredWidth
                val h = label.view.measuredHeight
                val box = label.box
                if (changed || box.width() != w || box.height() != h || !room.contains(box)) {
                    val x = ((label.anchor.x * scaleXpx).roundToInt() - position[0]).coerceIn(leftEdge, maxOf(leftEdge, rightEdge - w))
                    val y = ((label.anchor.y * scaleYpx).roundToInt() - position[1]).coerceIn(topEdge, maxOf(topEdge, bottomEdge - h))
                    box.set(x, y, x + w, y + h)
                    findClearSpace(box)
                }
                avoidOverlap(box, i, topEdge, bottomEdge)
                label.view.layout(box.left, box.top, box.right, box.bottom)
            }
            invalidate()
        }

        private fun findClearSpace(box: Rect) {
            val frame = detail() ?: return
            val w = box.width()
            val h = box.height()
            val x = box.left
            val y = box.top

            fun edges(
                left: Int,
                top: Int,
            ): Int {
                val screenX = left + position[0]
                val screenY = top + position[1]
                return frame.count(screenX, screenY, screenX + w, screenY + h)
            }
            val initial = edges(x, y)
            if (initial == 0) return
            val distance = dp(80)
            val step = dp(4).coerceAtLeast(1)
            var best = initial.toFloat()

            fun consider(
                left: Int,
                top: Int,
                penalty: Float,
            ) {
                if (!room.contains(left, top, left + w, top + h)) return
                val score = edges(left, top) + penalty
                if (score < best) {
                    best = score
                    box.offsetTo(left, top)
                }
            }
            for (d in step..distance step step) {
                val penalty = initial * 0.5f * d / distance
                if (best <= penalty) break
                consider(maxOf(room.left, x - d), y, penalty)
                consider(minOf(room.right - w, x + d), y, penalty)
                consider(x, y - d, penalty)
                consider(x, y + d, penalty)
            }
        }

        private fun avoidOverlap(
            box: Rect,
            placed: Int,
            top: Int,
            bottom: Int,
        ) {
            fun overlaps() = (0 until placed).any { Rect.intersects(labels[it].box, box) }
            if (!overlaps()) return
            val preferred = box.top
            var nearest = preferred
            var distance = Int.MAX_VALUE
            for (i in 0 until placed) {
                val other = labels[i].box
                for (side in 0..1) {
                    val y = if (side == 0) other.bottom + margin else other.top - margin - box.height()
                    if (y < top || y + box.height() > bottom || abs(y - preferred) >= distance) continue
                    box.offsetTo(box.left, y)
                    if (!overlaps()) {
                        nearest = y
                        distance = abs(y - preferred)
                    }
                }
            }
            box.offsetTo(box.left, nearest)
        }

        override fun onDraw(canvas: Canvas) {
            var needsFrame = false
            val fadeAlpha =
                fadeStartMs?.let { started ->
                    val elapsed = SystemClock.uptimeMillis() - started
                    if (elapsed >= FADE_CLEAR_MILLIS) {
                        clearMarks()
                        0f
                    } else {
                        needsFrame = true
                        val remaining = (1f - elapsed.toFloat() / FADE_CLEAR_MILLIS).coerceIn(0f, 1f)
                        labels.forEach { it.view.alpha = remaining }
                        remaining
                    }
                } ?: 1f
            if (showMarks && fadeAlpha > 0f) {
                drawStrokes(canvas, fadeAlpha)
                drawLeaders(canvas, fadeAlpha)
            }
            if (drawFeedbacks(canvas) || needsFrame) {
                postInvalidateOnAnimation()
            }
        }

        private fun drawStrokes(
            canvas: Canvas,
            alpha: Float,
        ) {
            if (strokes.isEmpty()) return
            // Erasing and fading act on the finished drawing, not on the app behind it.
            val layered = alpha < 1f || strokes.any { it.erase }
            val saved = if (layered) canvas.saveLayerAlpha(null, (alpha * 255f).roundToInt()) else canvas.save()
            canvas.translate(-position[0].toFloat(), -position[1].toFloat())
            var from = 0
            while (from < strokes.size) {
                // Up to the next eraser all edges lie under all lines, so that strokes join where they cross.
                val to = (from until strokes.size).firstOrNull { strokes[it].erase } ?: strokes.size
                for (i in from until to) drawStroke(canvas, strokes[i], OverlayPalette.edge(strokes[i].color), 2 * dpF(EDGE))
                for (i in from until to) drawStroke(canvas, strokes[i], strokes[i].color, 0f)
                if (to < strokes.size) {
                    paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                    drawStroke(canvas, strokes[to], Color.BLACK, 2 * dpF(EDGE))
                    paint.xfermode = null
                }
                from = to + 1
            }
            canvas.restoreToCount(saved)
        }

        private fun drawStroke(
            canvas: Canvas,
            stroke: Stroke,
            color: Int,
            extra: Float,
        ) {
            paint.color = color
            paint.strokeWidth = stroke.width + extra
            canvas.drawPath(stroke.path, paint)
        }

        /** One dot of the system's dot matrix, with an edge that keeps it visible on any app. */
        private fun drawDot(
            canvas: Canvas,
            x: Float,
            y: Float,
            radius: Float,
            color: Int = OverlayPalette.BRAND,
            alpha: Float = 1f,
        ) {
            if (alpha <= 0f || radius <= 0f) return
            val edge = OverlayPalette.edge(color)
            dotPaint.color = ColorUtils.setAlphaComponent(edge, (Color.alpha(edge) * alpha).roundToInt().coerceIn(0, 255))
            canvas.drawCircle(x, y, radius + minOf(dpF(EDGE), radius * 0.3f), dotPaint)
            dotPaint.color = ColorUtils.setAlphaComponent(color, (255 * alpha).roundToInt().coerceIn(0, 255))
            canvas.drawCircle(x, y, radius, dotPaint)
        }

        private fun drawRing(
            canvas: Canvas,
            x: Float,
            y: Float,
            ring: Float,
            dot: Float,
            alpha: Float = 1f,
            count: Int = RING_DOTS,
        ) {
            for (i in 0 until count) {
                val angle = 2 * PI * i / RING_DOTS - PI / 2
                drawDot(canvas, x + ring * cos(angle).toFloat(), y + ring * sin(angle).toFloat(), dot, alpha = alpha)
            }
        }

        private fun drawLeaders(
            canvas: Canvas,
            alpha: Float,
        ) {
            for (label in labels) {
                val ax = label.anchor.x * scaleXpx - position[0]
                val ay = label.anchor.y * scaleYpx - position[1]
                val box = label.box
                if (box.isEmpty) continue
                val nx = ax.coerceIn(box.left.toFloat(), box.right.toFloat())
                val ny = ay.coerceIn(box.top.toFloat(), box.bottom.toFloat())
                val distance = hypot(ax - nx, ay - ny)
                if (distance <= dpF(LEADER_MIN)) continue
                drawDot(canvas, ax, ay, dpF(LEADER_END), label.color, alpha)
                var at = dpF(LEADER_END + LEADER_STEP)
                while (at < distance - dpF(LEADER_STEP) / 2) {
                    drawDot(canvas, ax + (nx - ax) * at / distance, ay + (ny - ay) * at / distance, dpF(LEADER_DOT), label.color, alpha)
                    at += dpF(LEADER_STEP)
                }
            }
        }

        private fun drawFeedbacks(canvas: Canvas): Boolean {
            if (feedbacks.isEmpty()) return false
            val now = SystemClock.uptimeMillis()
            val iterator = feedbacks.iterator()
            var anyAlive = false
            while (iterator.hasNext()) {
                val item = iterator.next()
                val elapsed = now - item.startedMs
                val alive =
                    if (item.staticMode) {
                        drawStaticFeedback(canvas, item.visual, elapsed)
                    } else {
                        when (val visual = item.visual) {
                            is InputVisual.Tap -> {
                                if (visual.longPress) {
                                    drawLongPress(canvas, visual, elapsed)
                                } else {
                                    drawTap(canvas, visual.at.x.toFloat(), visual.at.y.toFloat(), elapsed)
                                }
                            }

                            is InputVisual.Swipe -> {
                                drawSwipe(canvas, visual, elapsed)
                            }

                            is InputVisual.Pinch -> {
                                drawPinch(canvas, visual, elapsed)
                            }
                        }
                    }
                if (alive) anyAlive = true else iterator.remove()
            }
            return anyAlive
        }

        private fun drawStaticFeedback(
            canvas: Canvas,
            visual: InputVisual,
            elapsed: Long,
        ): Boolean {
            if (elapsed >= 300L) return false
            val points =
                when (visual) {
                    is InputVisual.Tap -> {
                        listOf(visual.at.x.toFloat() to visual.at.y.toFloat())
                    }

                    is InputVisual.Swipe -> {
                        listOf(visual.end.x.toFloat() to visual.end.y.toFloat())
                    }

                    is InputVisual.Pinch -> {
                        listOf(
                            visual.endA.x.toFloat() to visual.endA.y.toFloat(),
                            visual.endB.x.toFloat() to visual.endB.y.toFloat(),
                        )
                    }
                }
            for ((sx, sy) in points) {
                val x = sx - position[0]
                val y = sy - position[1]
                drawRing(canvas, x, y, dpF(RING), dpF(RING_DOT))
                drawDot(canvas, x, y, dpF(CORE))
            }
            return true
        }

        private fun drawTap(
            canvas: Canvas,
            screenX: Float,
            screenY: Float,
            elapsed: Long,
            from: Float = RING_START,
        ): Boolean {
            if (elapsed >= 520L) return false
            val x = screenX - position[0]
            val y = screenY - position[1]
            if (elapsed < 420L) {
                val t = elapsed / 420f
                val eased = 1f - (1f - t) * (1f - t)
                drawRing(canvas, x, y, dpF(from + (RING_END - from) * eased), dpF(RING_DOT) * (1f - 0.5f * t), 1f - t)
            }
            drawDot(canvas, x, y, dpF(CORE), alpha = if (elapsed < 340L) 1f else 1f - (elapsed - 340f) / 180f)
            return true
        }

        /** The ring fills dot by dot while the finger is held, then opens like a tap. */
        private fun drawLongPress(
            canvas: Canvas,
            tap: InputVisual.Tap,
            elapsed: Long,
        ): Boolean {
            val pressMs = 1_000L
            if (elapsed >= pressMs) return drawTap(canvas, tap.at.x.toFloat(), tap.at.y.toFloat(), elapsed - pressMs, from = RING)
            val x = tap.at.x.toFloat() - position[0]
            val y = tap.at.y.toFloat() - position[1]
            drawRing(canvas, x, y, dpF(RING), dpF(RING_DOT), count = (RING_DOTS * elapsed / pressMs).toInt() + 1)
            drawDot(canvas, x, y, dpF(CORE))
            return true
        }

        private fun drawPinch(
            canvas: Canvas,
            pinch: InputVisual.Pinch,
            elapsed: Long,
        ): Boolean {
            val a = drawSwipe(canvas, InputVisual.Swipe(pinch.startA, pinch.endA, pinch.durationMs), elapsed)
            val b = drawSwipe(canvas, InputVisual.Swipe(pinch.startB, pinch.endB, pinch.durationMs), elapsed)
            return a || b
        }

        private fun drawSwipe(
            canvas: Canvas,
            swipe: InputVisual.Swipe,
            elapsed: Long,
        ): Boolean {
            val moveMs = swipe.durationMs.toLong().coerceAtLeast(180L)
            val fadeMs = 360L
            if (elapsed >= moveMs + fadeMs) return false
            val x0 = swipe.start.x.toFloat() - position[0]
            val y0 = swipe.start.y.toFloat() - position[1]
            val x1 = swipe.end.x.toFloat() - position[0]
            val y1 = swipe.end.y.toFloat() - position[1]
            val moveT = (elapsed.toFloat() / moveMs).coerceIn(0f, 1f)
            val cx = x0 + (x1 - x0) * moveT
            val cy = y0 + (y1 - y0) * moveT
            val fade = if (elapsed <= moveMs) 1f else (1f - (elapsed - moveMs).toFloat() / fadeMs).coerceIn(0f, 1f)
            val length = hypot(cx - x0, cy - y0)
            var back = dpF(TRAIL_STEP)
            while (back < length) {
                // The trail gets smaller and fainter with the way the finger has gone since.
                val age = back / length
                drawDot(canvas, cx + (x0 - cx) * age, cy + (y0 - cy) * age, dpF(TRAIL_DOT) * (1f - 0.6f * age), alpha = fade * (1f - 0.8f * age))
                back += dpF(TRAIL_STEP)
            }
            if (elapsed > moveMs) {
                drawTap(canvas, swipe.end.x.toFloat(), swipe.end.y.toFloat(), elapsed - moveMs)
            } else {
                drawDot(canvas, cx, cy, dpF(CORE))
            }
            return true
        }

        fun apply(mark: SkydiveInk.Mark) {
            if (fadeStartMs != null) {
                clearMarks()
            }
            val first = mark.points.first()
            val color = color(mark.color)
            if (mark.label != null) {
                renderLabel(checkNotNull(mark.label), first, color)
                return
            }
            val path = Path()
            val points = mark.points.map { it.x * scaleXpx to it.y * scaleYpx }
            path.moveTo(points[0].first, points[0].second)
            // A single point is a line without length, which the round ends turn into a dot.
            if (points.size == 1) path.lineTo(points[0].first, points[0].second)
            for ((x, y) in points.drop(1)) path.lineTo(x, y)
            val width = mark.size * (scaleXpx + scaleYpx) / 2
            // A shape that ends where it began is closed, so that its last corner is as round as the others.
            val closing = hypot(points.last().first - points[0].first, points.last().second - points[0].second)
            if (points.size > 3 && closing <= maxOf(width, dpF(4f))) path.close()
            strokes += Stroke(path, if (mark.erase) width else width.coerceIn(dpF(MIN_STROKE), dpF(MAX_STROKE)), color, mark.erase)
            if (mark.erase && labels.isNotEmpty()) eraseLabels(strokes.last())
            invalidate()
        }

        private fun eraseLabels(eraser: Stroke) {
            val swept = Path()
            paint.strokeWidth = eraser.width
            paint.getFillPath(eraser.path, swept)
            swept.offset(-position[0].toFloat(), -position[1].toFloat())
            val overlap = Region()
            labels.removeAll { label ->
                val hit = overlap.setPath(swept, Region(label.box))
                if (hit) removeView(label.view)
                hit
            }
            invalidate()
        }

        private fun renderLabel(
            text: String,
            at: InkPoint,
            color: Int,
        ) {
            val existing = labels.firstOrNull { it.anchor == at }
            val labelView =
                existing?.view ?: TextView(context).also {
                    it.includeFontPadding = false
                    it.setPadding(dp(CARD_SIDE + CARD_DOT + CARD_GAP), dp(CARD_TOP), dp(CARD_SIDE), dp(CARD_TOP))
                    it.elevation = dpF(CARD_ELEVATION)
                    it.visibility = if (showMarks) VISIBLE else GONE
                    labels.add(Label(at, color, it))
                    addView(it, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                }
            val long = text.length > 42 || '\n' in text
            labelView.text = text
            labelView.typeface = typeface(text)
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (long) 14f else 16f)
            val dark = ColorUtils.calculateLuminance(color) < 0.02
            labelView.setTextColor(if (dark) OverlayPalette.LIGHT_CARD_TEXT else OverlayPalette.CARD_TEXT)
            labelView.background = LabelCard(labelView, color, if (dark) OverlayPalette.LIGHT_CARD else OverlayPalette.CARD)
            requestLayout()
            invalidate()
        }

        fun fadeAndClearMarks() {
            if (!hasMarks || fadeStartMs != null) return
            fadeStartMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }

        fun clearMarks() {
            fadeStartMs = null
            labels.forEach { removeView(it.view) }
            labels.clear()
            strokes.clear()
            invalidate()
        }

        fun dispose() {
            feedbacks.clear()
        }

        /** The system's faces: Noto Sans SC as soon as there is a Chinese character, otherwise Hanken Grotesk. */
        @SuppressLint("DiscouragedApi")
        private fun typeface(text: String): Typeface {
            val chinese = text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
            return typefaces.getOrPut(chinese) {
                val id = resources.getIdentifier(if (chinese) "noto_sans_sc_medium" else "hanken_grotesk_medium", "font", context.packageName)
                runCatching { resources.getFont(id) }.getOrElse { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            }
        }

        private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

        private fun dpF(value: Float) = value * resources.displayMetrics.density

        private fun color(name: String): Int {
            val value = name.trim().lowercase()
            return OverlayPalette.INK[value]
                ?: if (value.matches(HEX_COLOR)) value.take(7).toColorInt() else OverlayPalette.BRAND
        }
    }

    private companion object {
        const val FADE_CLEAR_MILLIS = 180L

        // All sizes in dp.
        const val EDGE = 0.75f
        const val MIN_STROKE = 3f
        const val MAX_STROKE = 24f
        const val CORNER = 12f
        const val CORE = 6f
        const val RING_DOTS = 12
        const val RING_DOT = 2f
        const val RING_START = 12f
        const val RING = 22f
        const val RING_END = 30f
        const val TRAIL_DOT = 4f
        const val TRAIL_STEP = 13f
        const val LEADER_MIN = 10f
        const val LEADER_END = 4f
        const val LEADER_DOT = 1.25f
        const val LEADER_STEP = 7f
        const val CARD_RADIUS = 24f
        const val CARD_SIDE = 16
        const val CARD_TOP = 10
        const val CARD_DOT = 8
        const val CARD_GAP = 8
        const val CARD_ELEVATION = 8f
        val HEX_COLOR = Regex("#[0-9a-f]{6}([0-9a-f]{2})?")
    }
}
