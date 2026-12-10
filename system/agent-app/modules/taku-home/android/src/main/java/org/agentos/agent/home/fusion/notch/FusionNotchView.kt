// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.view.animation.PathInterpolator
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionTokens

/** How the line is drawn now (contract §2.4, §2.7.1). */
enum class LineMode { Hidden, Sweep, Progress, Solid, Lit }

/**
 * Pure timing of the line (contract §2.5), shared by [NotchLineView] and its JVM test: where the sweeping segment is,
 * which colour a flash shows at a moment, how opaque a fade is.
 */
object NotchLineMotion {
  private val ease = FusionTokens.Motion.easePoints

  /** Left edge of the sweeping segment as a fraction of the track (0 … 1 − segment), ping-pong over lineSweep ms. */
  fun sweepLeft(elapsedMs: Long, curve: (Float) -> Float): Float {
    val period = FusionTokens.Timing.lineSweep.toLong()
    val phase = (elapsedMs.mod(period * 2)).toFloat() / period
    val t = if (phase <= 1f) phase else 2f - phase
    return curve(t) * (1f - FusionTokens.NotchGeometry.sweepFraction)
  }

  /**
   * The line's ARGB at [sinceFlashMs] into a flash of [color] over [base]: the flash colour held flashHold ms, then
   * blended to [base] by the flash's end (contract: green 0–550 ms, to brand by 1000 ms). Reduced motion: held, then
   * straight back.
   */
  fun flashColor(color: Int, base: Int, sinceFlashMs: Long, reduced: Boolean): Int {
    val (hold, blend) = FusionMotion.flash(reduced)
    if (sinceFlashMs < hold) return color
    if (blend <= 0 || sinceFlashMs >= hold + blend) return base
    return mix(color, base, (sinceFlashMs - hold).toFloat() / blend)
  }

  /** Opacity of a fade that started [sinceMs] ago and lasts [durationMs]. */
  fun fade(sinceMs: Long, durationMs: Int, appearing: Boolean): Float {
    val t = if (durationMs <= 0) 1f else (sinceMs.toFloat() / durationMs).coerceIn(0f, 1f)
    return if (appearing) t else 1f - t
  }

  fun mix(from: Int, to: Int, t: Float): Int {
    fun channel(shift: Int) = (((from shr shift) and 0xFF) + (((to shr shift) and 0xFF) - ((from shr shift) and 0xFF)) * t).toInt().coerceIn(0, 255)
    return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
  }

  /** The `ease` bezier as an Android interpolator. */
  fun easeInterpolator(): PathInterpolator = PathInterpolator(ease[0], ease[1], ease[2], ease[3])
}

/**
 * The 2 dp line and its halo, drawn in the 104 × 24 dp line window (coordinates from [NotchGeometry.layout]). It
 * never shows text, numbers or more than one line, whatever runs (red line R2). It animates only while it sweeps,
 * fades or flashes; otherwise it draws once and sleeps.
 */
@SuppressLint("ViewConstructor")
class NotchLineView(context: Context, private val layout: NotchGeometry.Layout) : View(context) {
  private val density = resources.displayMetrics.density
  private val interpolator = NotchLineMotion.easeInterpolator()
  private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FusionTokens.NotchColorArgb.track }
  private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    maskFilter = BlurMaskFilter(FusionTokens.Halo.blur.value * density, BlurMaskFilter.Blur.NORMAL)
  }
  private val rect = RectF()

  private var mode = LineMode.Hidden
  private var shownMode = LineMode.Hidden
  private var progress = 1f
  private var progressFrom = 1f
  private var progressAt = 0L
  private var flash: Flash? = null
  private var flashStarted = 0L
  private var fadeAt = 0L
  private var appearing = false
  private val sweepStart = SystemClock.uptimeMillis()
  /** Reduced motion (animator scale 0): no sweep, flashes without the blend, fades of 120 ms. */
  var reduced = false

  /** Whether anything is (still) visible, counting a fade out in progress. */
  val drawing: Boolean get() = mode != LineMode.Hidden || fadeRemaining() > 0

  fun render(next: LineMode, nextProgress: Float?, nextFlash: Flash?, nowElapsed: Long) {
    val now = SystemClock.uptimeMillis()
    if (next != mode) {
      val wasHidden = mode == LineMode.Hidden
      if (wasHidden || next == LineMode.Hidden) { fadeAt = now; appearing = next != LineMode.Hidden }
      if (next != LineMode.Hidden) shownMode = next
      mode = next
    }
    val target = nextProgress ?: 1f
    if (target != progress) { progressFrom = currentProgress(now); progress = target; progressAt = now }
    if (nextFlash != flash) {
      // A flash is defined in elapsed time; map its start onto this view's uptime clock.
      flashStarted = if (nextFlash == null) 0 else now - ((nowElapsed - (nextFlash.untilElapsed - FusionTokens.Timing.flash)).coerceAtLeast(0))
      flash = nextFlash
    }
    invalidate()
  }

  private fun fadeMs(): Int = if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.lineFade
  private fun fadeRemaining(): Long = (fadeAt + fadeMs() - SystemClock.uptimeMillis()).coerceAtLeast(0)

  private fun currentProgress(now: Long): Float {
    val duration = FusionTokens.Timing.lineProgress
    val t = ((now - progressAt).toFloat() / duration).coerceIn(0f, 1f)
    return progressFrom + (progress - progressFrom) * interpolator.getInterpolation(t)
  }

  override fun onDraw(canvas: Canvas) {
    val now = SystemClock.uptimeMillis()
    val drawMode = if (mode == LineMode.Hidden) shownMode else mode
    if (drawMode == LineMode.Hidden) return
    val opacity = if (now - fadeAt < fadeMs()) NotchLineMotion.fade(now - fadeAt, fadeMs(), appearing) else if (mode == LineMode.Hidden) 0f else 1f
    if (opacity <= 0f && mode == LineMode.Hidden) return
    val line = layout.line
    val base = FusionTokens.NotchColorArgb.line
    val currentFlash = flash
    val sinceFlash = now - flashStarted
    val color = if (currentFlash != null && sinceFlash < FusionTokens.Timing.flash) {
      val flashArgb = if (currentFlash.color == FlashColor.Green) FusionTokens.LightArgb.green else FusionTokens.LightArgb.error
      NotchLineMotion.flashColor(flashArgb, base, sinceFlash, reduced)
    } else base
    val flashing = currentFlash != null && sinceFlash < FusionTokens.Timing.flash
    // A lit line sits on the capsule's black (the island's own capsule is under it): its track shows there.
    if (drawMode == LineMode.Lit) {
      trackPaint.alpha = (0x29 * opacity).toInt()
      rect.set(line.left, line.top, line.right, line.bottom)
      canvas.drawRoundRect(rect, line.height / 2f, line.height / 2f, trackPaint)
    }
    val (left, right) = when {
      flashing || drawMode == LineMode.Solid || drawMode == LineMode.Lit -> line.left to line.right
      drawMode == LineMode.Progress -> line.left to line.left + line.width * currentProgress(now)
      drawMode == LineMode.Sweep && FusionMotion.lineSweeps(reduced) -> {
        val start = line.left + line.width * NotchLineMotion.sweepLeft(now - sweepStart, interpolator::getInterpolation)
        start to start + line.width * FusionTokens.NotchGeometry.sweepFraction
      }
      else -> line.left to line.right
    }
    val halo = layout.halo
    haloPaint.color = color
    haloPaint.alpha = (255 * opacity * if (drawMode == LineMode.Lit || flashing) FusionTokens.Halo.opacityDone else FusionTokens.Halo.opacityRunning).toInt()
    rect.set(halo.left, halo.top, halo.right, halo.bottom)
    canvas.drawOval(rect, haloPaint)
    linePaint.color = color
    linePaint.alpha = (255 * opacity * (color ushr 24) / 255f).toInt()
    rect.set(left, line.top, right, line.bottom)
    canvas.drawRoundRect(rect, line.height / 2f, line.height / 2f, linePaint)
    val animating = now - fadeAt < fadeMs() || flashing || (drawMode == LineMode.Sweep && FusionMotion.lineSweeps(reduced) && mode != LineMode.Hidden) ||
      (drawMode == LineMode.Progress && now - progressAt < FusionTokens.Timing.lineProgress)
    if (animating) postInvalidateOnAnimation()
  }
}

/**
 * The one-line hint (contract §2.4): a #121212 bar 70 dp high, radius 26, the camera in its upper 36 dp and the text
 * centred in the lower 34; a check mark (18 dp, 7 dp gap) unless [plain]. Drawn in its own window sized by
 * [NotchGeometry.hint].
 */
@SuppressLint("ViewConstructor")
class NotchHintView(context: Context, private val text: String, private val plain: Boolean, private val camera: NotchGeometry.Camera,
  private val box: NotchGeometry.Box) : View(context) {
  private val density = resources.displayMetrics.density
  private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FusionTokens.NotchColorArgb.card }
  private val textPaint = textPaint(context)
  private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = FusionTokens.LightArgb.green
    style = Paint.Style.STROKE
    strokeWidth = 2f * density
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val shownAt = SystemClock.uptimeMillis()
  private val rect = RectF()
  private val path = Path()
  var reduced = false

  override fun onDraw(canvas: Canvas) {
    val g = FusionTokens.NotchGeometry
    val fade = if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.notchMorph
    val opacity = NotchLineMotion.fade(SystemClock.uptimeMillis() - shownAt, fade, true)
    barPaint.alpha = (255 * opacity).toInt()
    rect.set(0f, 0f, width.toFloat(), height.toFloat())
    canvas.drawRoundRect(rect, g.hintRadius.value * density, g.hintRadius.value * density, barPaint)
    val textWidth = textPaint.measureText(text)
    val check = if (plain) 0f else (g.hintCheck.value + g.hintCheckGap.value) * density
    var x = (width - textWidth - check) / 2f
    val centerY = NotchGeometry.hintTextCenterY(camera, density) - box.top
    if (!plain) {
      val size = g.hintCheck.value * density
      val top = centerY - size / 2f
      checkPaint.alpha = (255 * opacity).toInt()
      path.reset()
      path.moveTo(x + size * 0.2f, top + size * 0.52f)
      path.lineTo(x + size * 0.42f, top + size * 0.74f)
      path.lineTo(x + size * 0.82f, top + size * 0.3f)
      canvas.drawPath(path, checkPaint)
      x += check
    }
    textPaint.alpha = (0xEB * opacity).toInt()
    val metrics = textPaint.fontMetrics
    canvas.drawText(text, x, centerY - (metrics.ascent + metrics.descent) / 2f, textPaint)
    if (opacity < 1f) postInvalidateOnAnimation()
  }

  companion object {
    /** The hint's text paint (15 sp, 500, white 92 %): also used to measure the bar before the window exists. */
    fun textPaint(context: Context): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = FusionTokens.NotchColorArgb.text
      textSize = FusionTokens.Type.notchHint.size.value * context.resources.displayMetrics.scaledDensity
      typeface = Typeface.create(Typeface.DEFAULT, FusionTokens.Type.notchHint.weight, false)
    }

    /** The text's width plus the check mark's room, in px. */
    fun contentWidth(context: Context, text: String, plain: Boolean): Float {
      val g = FusionTokens.NotchGeometry
      val density = context.resources.displayMetrics.density
      return textPaint(context).measureText(text) + if (plain) 0f else (g.hintCheck.value + g.hintCheckGap.value) * density
    }
  }
}
