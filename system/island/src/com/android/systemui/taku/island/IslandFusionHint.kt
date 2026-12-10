/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The one-line Fusion hint (FM-C1, contract 2.4 / 2.6; payload `fusion.hint`): a #121212 bar that grows out of the
 * camera, 70 dp tall from cy − 18, max(184, text + 52) wide up to 320, radius 26. The upper 36 dp stay clear for the
 * camera; the text line sits at the top of the lower 34 dp (its centre at cy + 28), led by an 18 dp green check
 * unless the hint is `plain`. It shows for the payload's `ms` and leaves the way it came; the check and text are
 * clipped to the bar as it is at that frame. Dark mode adds the 1 dp `rimDark` edge (white 10 %).
 *
 * Its own window, because the bar reaches below the status bar's window: [IslandCardWindow.WINDOW_TYPE] like the
 * card, but not focusable and not touchable — a hint is never a target and never takes input from the app below.
 * One instance per shown hint; [show] once, then it removes itself (or [close] early).
 *
 * [cameraX] / [cameraY] are the camera centre in screen pixels.
 */
internal class IslandFusionHint(context: Context, private val spec: IslandFusionGeometry.Spec,
        private val text: String, private val plain: Boolean, private val showMs: Long,
        private val cameraX: Float, private val cameraY: Float, private val ended: (IslandFusionHint) -> Unit) {
    private val windowContext = context.createWindowContext(context.display, IslandCardWindow.WINDOW_TYPE, null)
    private val wm = windowContext.getSystemService(WindowManager::class.java)
    private val density = spec.density
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = IslandFusionTokens.text
        textSize = 15 * windowContext.resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
    }
    private val shown: String
    private val width: Float
    private val full: IslandFusionGeometry.Box
    private val seed: IslandFusionGeometry.Box
    private val reduced = !ValueAnimator.areAnimatorsEnabled()
    private var startedAt = 0L
    private var attached = false

    init {
        val room = IslandFusionGeometry.hintTextRoom(spec, !plain)
        shown = TextUtils.ellipsize(text, android.text.TextPaint(textPaint), room, TextUtils.TruncateAt.END).toString()
        width = IslandFusionGeometry.hintWidth(spec, textPaint.measureText(shown), !plain)
        // Window coordinates: the full bar's box is the window; the camera is at (width / 2, -hintOffsetY).
        val localCx = width / 2
        val localCy = -spec.hintOffsetY * density
        full = IslandFusionGeometry.hint(spec, localCx, localCy, width)
        seed = IslandFusionGeometry.hintSeed(spec, localCx, localCy)
    }

    private val view = object : View(windowContext) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = IslandFusionTokens.card }
        private val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = IslandFusionTokens.green
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val checkPath = Path()
        private val clip = Path()
        private val rect = RectF()
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rim = if ((windowContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES) IslandFusionTokens.rimDark else IslandFusionTokens.rimLight

        override fun onDraw(canvas: Canvas) {
            val frame = IslandFusionGeometry.hint(spec, SystemClock.uptimeMillis() - startedAt, showMs, reduced)
            if (frame.done) {
                post { close() }
                return
            }
            val box = IslandFusionGeometry.morph(seed, full, frame.morph)
            val radius = IslandFusionGeometry.morphRadius(spec, frame.morph)
            fill.alpha = if (reduced) (255 * frame.contentAlpha).toInt() else 255
            rect.set(box.left, box.top, box.right, box.bottom)
            canvas.drawRoundRect(rect, radius, radius, fill)
            drawRim(canvas, rect, radius, density, rim, rimPaint, if (reduced) frame.contentAlpha else 1f)
            if (frame.contentAlpha > 0f) {
                // The board's notch is overflow: hidden — while the bar shrinks back, the text is cut by it, never
                // left hanging outside the black.
                clip.rewind()
                clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(clip)
                val alpha = (255 * frame.contentAlpha).toInt()
                val centerY = IslandFusionGeometry.hintTextCenterY(spec, -spec.hintOffsetY * density)
                val checkSize = if (plain) 0f else (spec.hintCheck + spec.hintCheckGap) * density
                val textWidth = textPaint.measureText(shown)
                var x = (width - checkSize - textWidth) / 2
                if (!plain) {
                    drawCheck(canvas, x, centerY, spec.hintCheck * density, alpha)
                    x += checkSize
                }
                textPaint.alpha = alpha * (IslandFusionTokens.text ushr 24) / 255
                canvas.drawText(shown, x, centerY - (textPaint.ascent() + textPaint.descent()) / 2, textPaint)
                canvas.restore()
            }
            postInvalidateOnAnimation()
        }

        /** The 24-unit check glyph (polyline 20,6 9,17 4,12, stroke 2) scaled to [size], centred at [cy]. */
        private fun drawCheck(canvas: Canvas, left: Float, cy: Float, size: Float, alpha: Int) {
            val u = size / 24f
            val top = cy - size / 2
            check.strokeWidth = 2 * u
            check.alpha = alpha
            checkPath.rewind()
            checkPath.moveTo(left + 20 * u, top + 6 * u)
            checkPath.lineTo(left + 9 * u, top + 17 * u)
            checkPath.lineTo(left + 4 * u, top + 12 * u)
            canvas.drawPath(checkPath, check)
        }
    }

    fun show() {
        val params = WindowManager.LayoutParams(
            kotlin.math.ceil(width).toInt(), kotlin.math.ceil(spec.hintHeight * density).toInt(),
            IslandCardWindow.WINDOW_TYPE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "TakuFusionHint"
            gravity = Gravity.TOP or Gravity.LEFT
            x = Math.round(cameraX - width / 2)
            y = Math.round(cameraY + spec.hintOffsetY * density)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
        }
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        view.contentDescription = text
        wm.addView(view, params)
        attached = true
        startedAt = SystemClock.uptimeMillis()
        // Polite: spoken without moving focus (the hint never takes input).
        view.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        view.invalidate()
    }

    /** Removes the window now (idempotent). */
    fun close() {
        if (!attached) return
        attached = false
        try { wm.removeViewImmediate(view) } catch (gone: IllegalArgumentException) {}
        ended(this)
    }

    /** Stable fields only: the island snapshot is compared for changes before content observers are told. */
    fun state(): org.json.JSONObject = org.json.JSONObject().put("text", shown).put("plain", plain).put("ms", showMs)
        .put("widthDp", width / density)
}
