/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/**
 * The optional idle plate (FM-C1, contract 2.6; `systemui.island.fusion.params.idlePlate`, default off until the
 * designer decides): a 124 × 36 black plate with radius 18 centred on the camera, and two 5 × 12 eyes that blink
 * every 5.2 s, or glance left and right while a line runs. Painted by [IslandFusionLine] under the line; the numbers
 * and timelines are [IslandFusionGeometry]'s. In dark mode it carries the 1 dp `rimDark` edge (white 10 %).
 */
internal class IslandFusionPlate {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /**
     * Draws the plate at ([cx], [cy]) in the canvas's pixels. Returns how long until the eyes move next: 0 means
     * "redraw on the next frame", a positive value a delayed redraw (no per-frame loop between blinks).
     */
    fun draw(canvas: Canvas, spec: IslandFusionGeometry.Spec, cx: Float, cy: Float, elapsed: Long, thinking: Boolean,
            reduced: Boolean, rim: Int): Long {
        val plate = IslandFusionGeometry.plate(spec, cx, cy)
        val radius = spec.plateRadius * spec.density
        paint.color = IslandFusionTokens.plate
        rect.set(plate.left, plate.top, plate.right, plate.bottom)
        canvas.drawRoundRect(rect, radius, radius, paint)
        drawRim(canvas, rect, radius, spec.density, rim, rimPaint)
        val (squash, shift) = IslandFusionGeometry.eyes(spec, elapsed, thinking, reduced).let { it[0] to it[1] }
        paint.color = 0xFFFFFFFF.toInt()
        val eyeRadius = spec.eyeRadius * spec.density
        for (eye in IslandFusionGeometry.eyes(spec, cx, cy, squash, shift)) {
            rect.set(eye.left, eye.top, eye.right, eye.bottom)
            val r = minOf(eyeRadius, eye.height() / 2, eye.width() / 2)
            canvas.drawRoundRect(rect, r, r, paint)
        }
        return if (reduced) Long.MAX_VALUE else IslandFusionGeometry.eyesIdleFor(spec, elapsed, thinking)
    }
}

/**
 * The notch rim (tokens `rimLight` / `rimDark`): a 1 dp stroke on the inside of [box]'s rounded edge, at [rim]'s own
 * alpha scaled by [alpha]. Nothing is drawn for a transparent rim (light mode). [box] is left as it was.
 */
internal fun drawRim(canvas: Canvas, box: RectF, radius: Float, density: Float, rim: Int, paint: Paint, alpha: Float = 1f) {
    val a = ((rim ushr 24) * alpha).toInt()
    if (a <= 0) return
    val w = density
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = w
    paint.color = rim
    paint.alpha = a
    box.inset(w / 2, w / 2)
    val r = (radius - w / 2).coerceAtLeast(0f)
    canvas.drawRoundRect(box, r, r, paint)
    box.inset(-w / 2, -w / 2)
}
