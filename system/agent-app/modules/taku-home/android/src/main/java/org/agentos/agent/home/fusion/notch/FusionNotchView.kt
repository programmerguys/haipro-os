// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.animation.PathInterpolator
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionTokens

/** How the line is drawn now (contract §2.4, §2.7.1). */
enum class LineMode { Hidden, Sweep, Progress, Solid, Lit }

/**
 * Pure timing of the line (contract §2.5), shared by [NotchLineView] and its JVM test: where the sweeping segment is,
 * which colour a flash shows at a moment, how opaque a fade is, how strong the halo is. Numbers follow FM-C1's
 * SystemUI line (`IslandFusionGeometry`), so the two lanes look the same when Fusion moves between them.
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
   * crossed to [base] on `ease` by the flash's end (contract: green 0–550 ms, to brand by 1000 ms). Reduced motion:
   * held, then straight back.
   */
  fun flashColor(color: Int, base: Int, sinceFlashMs: Long, reduced: Boolean): Int {
    val (hold, blend) = FusionMotion.flash(reduced)
    if (sinceFlashMs < hold) return color
    if (blend <= 0 || sinceFlashMs >= hold + blend) return base
    return mix(color, base, ease((sinceFlashMs - hold).toFloat() / blend))
  }

  /** Opacity of a fade that started [sinceMs] ago and lasts [durationMs]. */
  fun fade(sinceMs: Long, durationMs: Int, appearing: Boolean): Float {
    val t = if (durationMs <= 0) 1f else (sinceMs.toFloat() / durationMs).coerceIn(0f, 1f)
    return if (appearing) t else 1f - t
  }

  /** The halo's opacity for a mode (contract §2.2): 42 % lit, 26 % otherwise. Never follows a flash. */
  fun haloOpacity(mode: LineMode): Float =
    if (mode == LineMode.Lit) FusionTokens.Halo.opacityDone else FusionTokens.Halo.opacityRunning

  /** The halo between [from] and [to], [sinceMs] into a change: haloFade (300 ms) on `ease`, reduced 120 ms linear. */
  fun haloLevel(from: Float, to: Float, sinceMs: Long, reduced: Boolean): Float {
    val duration = if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.haloFade
    val t = if (duration <= 0) 1f else (sinceMs.toFloat() / duration).coerceIn(0f, 1f)
    return from + (to - from) * if (reduced) t else ease(t)
  }

  /**
   * The [android.graphics.BlurMaskFilter] radius for a Gaussian of [sigmaPx]: Skia turns a radius into
   * σ = 0.57735 · radius + 0.5, and the board's CSS `blur(7px)` is σ = 7 dp (same as FM-C1's `IslandFusionHalo`).
   */
  fun blurRadius(sigmaPx: Float): Float = if (sigmaPx <= 0.5f) 0f else (sigmaPx - 0.5f) / 0.57735f

  fun mix(from: Int, to: Int, t: Float): Int {
    fun channel(shift: Int) = (((from shr shift) and 0xFF) + (((to shr shift) and 0xFF) - ((from shr shift) and 0xFF)) * t).toInt().coerceIn(0, 255)
    return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
  }

  /** The `ease` curve at [t], computed (no Android: the JVM tests run it). */
  fun ease(t: Float): Float = bezier(ease, t)

  /** y on a CSS cubic-bezier(x1, y1, x2, y2) at x = [t] (the curve PathInterpolator draws). */
  fun bezier(p: FloatArray, t: Float): Float {
    if (t <= 0f) return 0f
    if (t >= 1f) return 1f
    var lo = 0f
    var hi = 1f
    var u = t
    repeat(32) {
      u = (lo + hi) / 2f
      val x = cubic(p[0], p[2], u)
      if (kotlin.math.abs(x - t) < 1e-5f) return cubic(p[1], p[3], u)
      if (x < t) lo = u else hi = u
    }
    return cubic(p[1], p[3], u)
  }

  private fun cubic(a: Float, b: Float, u: Float): Float {
    val v = 1f - u
    return 3f * v * v * u * a + 3f * v * u * u * b + u * u * u
  }

  /** The `ease` bezier as an Android interpolator. */
  fun easeInterpolator(): PathInterpolator = PathInterpolator(ease[0], ease[1], ease[2], ease[3])
}

/**
 * The one-line hint's motion (contract §2.5, FM-C1's `IslandFusionGeometry.hint`), pure: in, the bar grows from a
 * 32 dp circle on the camera on the `drawer` curve in notchMorph (320 ms) while its text fades in after 100 ms over
 * 240 ms; out, the text fades in 160 ms and the shape goes back in 320 × 0.7 ms. Reduced motion: no morph, a 120 ms
 * fade each way.
 */
object NotchHintMotion {
  /** [morph]: 0 = the camera seed, 1 = the full bar; [content]: text and check opacity; [done]: fully gone. */
  data class Frame(val morph: Float, val content: Float, val done: Boolean)

  private val drawer = FusionTokens.Motion.drawerPoints
  val exitMs: Long get() = (FusionTokens.Timing.notchMorph * FusionTokens.Timing.exitFactor).toLong()

  /** How long the way out takes ([leaving] the window must stay this long). */
  fun outMs(reduced: Boolean): Long =
    if (reduced) FusionTokens.Timing.reducedFade.toLong() else maxOf(exitMs, FusionTokens.Timing.cardContentOut.toLong())

  /** The frame [elapsed] ms after the hint appeared; [leaveAt]: when it started to leave (null: it stays). */
  fun frame(elapsed: Long, leaveAt: Long?, reduced: Boolean): Frame {
    val t = FusionTokens.Timing
    fun progress(e: Long, d: Int) = if (d <= 0) (if (e >= 0) 1f else 0f) else (e.toFloat() / d).coerceIn(0f, 1f)
    if (reduced) {
      val inA = progress(elapsed, t.reducedFade)
      val out = if (leaveAt == null) 1f else 1f - progress(elapsed - leaveAt, t.reducedFade)
      return Frame(1f, minOf(inA, out), leaveAt != null && elapsed - leaveAt >= t.reducedFade)
    }
    val morphIn = NotchLineMotion.bezier(drawer, progress(elapsed, t.notchMorph))
    val contentIn = progress(elapsed - t.cardContentInDelay, t.cardContentIn)
    if (leaveAt == null) return Frame(morphIn, contentIn, false)
    val e = elapsed - leaveAt
    val content = minOf(contentIn, 1f - progress(e, t.cardContentOut))
    val morph = minOf(morphIn, 1f - NotchLineMotion.bezier(drawer, progress(e, exitMs.toInt())))
    return Frame(morph, content, e >= outMs(false))
  }

  /** The box between [seed] and [full] at [morph]. */
  fun morph(seed: NotchGeometry.Box, full: NotchGeometry.Box, morph: Float): NotchGeometry.Box {
    fun lerp(a: Float, b: Float) = a + (b - a) * morph
    return NotchGeometry.Box(lerp(seed.left, full.left), lerp(seed.top, full.top), lerp(seed.right, full.right), lerp(seed.bottom, full.bottom))
  }

  /** The corner radius at [morph]: the capsule's half height (a circle) to the bar's 26 dp. */
  fun radius(density: Float, morph: Float): Float {
    val g = FusionTokens.NotchGeometry
    val from = g.capsuleHeight.value * density / 2f
    return from + (g.hintRadius.value * density - from) * morph
  }

  /** Room for the text at the bar's 320 dp ceiling: 320 − 52, minus the check and its gap. Longer text is ellipsized. */
  fun textRoom(density: Float, plain: Boolean): Float {
    val g = FusionTokens.NotchGeometry
    return (g.hintMaxWidth.value - g.hintTextPadding.value - if (plain) 0f else g.hintCheck.value + g.hintCheckGap.value) * density
  }

  /** The seed the bar grows from: a capsule-high circle on the camera ([cx], [cy] in the hint window's own px). */
  fun seed(cx: Float, cy: Float, density: Float): NotchGeometry.Box {
    val r = FusionTokens.NotchGeometry.capsuleHeight.value * density / 2f
    return NotchGeometry.Box(cx - r, cy - r, cx + r, cy + r)
  }
}

/**
 * The 2 dp line and its halo, drawn in the 104 × 24 dp line window (coordinates from [NotchGeometry.layout]). It
 * never shows text, numbers or more than one line, whatever runs (red line R2). It animates only while it sweeps,
 * fades, flashes or its halo changes; otherwise it draws once and sleeps. The halo is always brand: 26 % running,
 * 42 % lit, 300 ms between (FM-C1); only the line takes a flash's colour.
 */
@SuppressLint("ViewConstructor")
class NotchLineView(context: Context, private val layout: NotchGeometry.Layout) : View(context) {
  private val density = resources.displayMetrics.density
  private val interpolator = NotchLineMotion.easeInterpolator()
  private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FusionTokens.NotchColorArgb.track }
  private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = FusionTokens.NotchColorArgb.halo
    NotchLineMotion.blurRadius(FusionTokens.Halo.blur.value * density).takeIf { it > 0f }?.let {
      maskFilter = BlurMaskFilter(it, BlurMaskFilter.Blur.NORMAL)
    }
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
  private var haloFrom = 0f
  private var haloTo = 0f
  private var haloAt = 0L
  private val sweepStart = SystemClock.uptimeMillis()
  /** Reduced motion (animator scale 0): no sweep, flashes without the blend, progress jumps, fades of 120 ms. */
  var reduced = false

  /** Whether anything is (still) visible, counting a fade out in progress. */
  val drawing: Boolean get() = mode != LineMode.Hidden || fadeRemaining() > 0

  fun render(next: LineMode, nextProgress: Float?, nextFlash: Flash?, nowElapsed: Long) {
    val now = SystemClock.uptimeMillis()
    if (next != mode) {
      val wasHidden = mode == LineMode.Hidden
      if (wasHidden || next == LineMode.Hidden) { fadeAt = now; appearing = next != LineMode.Hidden }
      if (next != LineMode.Hidden) {
        val target = NotchLineMotion.haloOpacity(next)
        // Appearing: the fade carries the halo in; between two shown modes it moves in haloFade.
        haloFrom = if (wasHidden) target else haloNow(now)
        haloTo = target
        haloAt = now
        shownMode = next
      }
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
  private fun haloNow(now: Long): Float = NotchLineMotion.haloLevel(haloFrom, haloTo, now - haloAt, reduced)
  private fun haloMs(): Int = if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.haloFade

  private fun currentProgress(now: Long): Float {
    if (reduced) return progress // reduced motion: straight to the new width (FM-C1)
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
    val flashing = currentFlash != null && sinceFlash < FusionTokens.Timing.flash
    val color = if (flashing) {
      val flashArgb = if (currentFlash!!.color == FlashColor.Green) FusionTokens.LightArgb.green else FusionTokens.LightArgb.error
      NotchLineMotion.flashColor(flashArgb, base, sinceFlash, reduced)
    } else base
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
    haloPaint.alpha = (255 * opacity * haloNow(now)).toInt().coerceIn(0, 255)
    rect.set(halo.left, halo.top, halo.right, halo.bottom)
    canvas.drawOval(rect, haloPaint)
    linePaint.color = color
    linePaint.alpha = (255 * opacity * (color ushr 24) / 255f).toInt()
    rect.set(left, line.top, right, line.bottom)
    canvas.drawRoundRect(rect, line.height / 2f, line.height / 2f, linePaint)
    val animating = now - fadeAt < fadeMs() || flashing || now - haloAt < haloMs() ||
      (drawMode == LineMode.Sweep && FusionMotion.lineSweeps(reduced) && mode != LineMode.Hidden) ||
      (drawMode == LineMode.Progress && !reduced && now - progressAt < FusionTokens.Timing.lineProgress)
    if (animating) postInvalidateOnAnimation()
  }
}

/**
 * The one-line hint (contract §2.4, §2.5): a #121212 bar 70 dp high, radius 26, the camera in its upper 36 dp and the
 * text centred in the lower 34; a check mark (18 dp, 7 dp gap) unless [plain]. It grows out of the camera and leaves
 * the way it came ([NotchHintMotion]); text and check are clipped to the shape at each frame. [text] arrives already
 * fitted ([fit]): too long for 320 dp ends in "…", never cut mid-glyph by the window edge. Dark mode adds the 1 dp
 * `rimDark` edge (white 10 %), as FM-C1 does. Drawn in its own window sized by [NotchGeometry.hint].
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
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
  private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
  private val rim = if (dark) FusionTokens.NotchColorArgb.rimDark else FusionTokens.NotchColorArgb.rimLight
  private val shownAt = SystemClock.uptimeMillis()
  private var leaveAt: Long? = null
  private val rect = RectF()
  private val path = Path()
  private val clip = Path()
  /** The camera in this window's own px, and the full bar / the seed it grows from. */
  private val cx = camera.x - box.left
  private val cy = camera.y - box.top
  private val seed = NotchHintMotion.seed(cx, cy, density)
  var reduced = false
  /** Called once the way out has finished (the window removes itself then). */
  var onGone: (() -> Unit)? = null

  /** Starts the way out: text first, then the shape back into the camera. */
  fun leave() {
    if (leaveAt == null) leaveAt = SystemClock.uptimeMillis() - shownAt
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    val g = FusionTokens.NotchGeometry
    val frame = NotchHintMotion.frame(SystemClock.uptimeMillis() - shownAt, leaveAt, reduced)
    if (frame.done) {
      post { onGone?.invoke(); onGone = null }
      return
    }
    val full = NotchGeometry.Box(0f, 0f, width.toFloat(), height.toFloat())
    val shape = NotchHintMotion.morph(seed, full, frame.morph)
    val radius = NotchHintMotion.radius(density, frame.morph)
    val shapeAlpha = if (reduced) frame.content else 1f
    barPaint.alpha = (255 * shapeAlpha).toInt()
    rect.set(shape.left, shape.top, shape.right, shape.bottom)
    canvas.drawRoundRect(rect, radius, radius, barPaint)
    val rimAlpha = ((rim ushr 24) * shapeAlpha).toInt()
    if (rimAlpha > 0) {
      rimPaint.color = rim
      rimPaint.alpha = rimAlpha
      rect.inset(density / 2f, density / 2f)
      val r = (radius - density / 2f).coerceAtLeast(0f)
      canvas.drawRoundRect(rect, r, r, rimPaint)
      rect.inset(-density / 2f, -density / 2f)
    }
    if (frame.content > 0f) {
      clip.rewind()
      clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
      canvas.save()
      canvas.clipPath(clip)
      val textWidth = textPaint.measureText(text)
      val check = if (plain) 0f else (g.hintCheck.value + g.hintCheckGap.value) * density
      var x = (width - textWidth - check) / 2f
      val centerY = NotchGeometry.hintTextCenterY(camera, density) - box.top
      if (!plain) {
        drawCheck(canvas, x, centerY, g.hintCheck.value * density, (255 * frame.content).toInt())
        x += check
      }
      textPaint.alpha = (0xEB * frame.content).toInt()
      val metrics = textPaint.fontMetrics
      canvas.drawText(text, x, centerY - (metrics.ascent + metrics.descent) / 2f, textPaint)
      canvas.restore()
    }
    postInvalidateOnAnimation()
  }

  /** The 24-unit check glyph (polyline 20,6 9,17 4,12, stroke 2 → 1.5 dp at 18 dp), as FM-C1 draws it. */
  private fun drawCheck(canvas: Canvas, left: Float, cy: Float, size: Float, alpha: Int) {
    val u = size / 24f
    val top = cy - size / 2f
    checkPaint.strokeWidth = 2f * u
    checkPaint.alpha = alpha
    path.rewind()
    path.moveTo(left + 20 * u, top + 6 * u)
    path.lineTo(left + 9 * u, top + 17 * u)
    path.lineTo(left + 4 * u, top + 12 * u)
    canvas.drawPath(path, checkPaint)
  }

  companion object {
    /** The hint's text paint (15 sp, 500, white 92 %): also used to measure the bar before the window exists. */
    fun textPaint(context: Context): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = FusionTokens.NotchColorArgb.text
      textSize = FusionTokens.Type.notchHint.size.value * context.resources.displayMetrics.scaledDensity
      typeface = Typeface.create(Typeface.DEFAULT, FusionTokens.Type.notchHint.weight, false)
    }

    /** [text] as it fits the bar's 320 dp ceiling: ellipsized at the end, never cut mid-glyph (FM-C1 `hintTextRoom`). */
    fun fit(context: Context, text: String, plain: Boolean): String {
      val room = NotchHintMotion.textRoom(context.resources.displayMetrics.density, plain)
      return TextUtils.ellipsize(text, textPaint(context), room, TextUtils.TruncateAt.END).toString()
    }

    /** The text's width plus the check mark's room, in px. */
    fun contentWidth(context: Context, text: String, plain: Boolean): Float {
      val g = FusionTokens.NotchGeometry
      val density = context.resources.displayMetrics.density
      return textPaint(context).measureText(text) + if (plain) 0f else (g.hintCheck.value + g.hintCheckGap.value) * density
    }
  }
}
