// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * The notch's two windows in Home's process (contract §2.6): the line window (104 × 24 dp under the camera) and the
 * hint window. Both are `TYPE_SYSTEM_OVERLAY`, not focusable, not touchable, laid out into the cutout, titled
 * `TakuFusionNotch` / `TakuFusionHint`; both exist only while they draw something, and both go through
 * [FusionSurfaces] (the R1 single entry point). Main thread only.
 *
 * Opacity: the window is first marked a trusted overlay (`LayoutParams.setTrustedOverlay`, needs
 * INTERNAL_SYSTEM_WINDOW, which Home holds) and drawn at opacity 1 ([fidelity] `trusted`). When that is refused, or
 * the policy says `trustedOverlay: off`, it is drawn at 0.8 like `WorkingGlowOverlay`, so it never trips the touch
 * occlusion rule for the status bar beneath ([fidelity] `alpha80`; the controller then shows hints on the island's
 * smallest card instead). Which one the Pixel 9 grants is V1, measured on the device.
 */
internal class FusionNotchWindow(private val context: Context) {
  private val wm = context.getSystemService(WindowManager::class.java)
  private val main = Handler(Looper.getMainLooper())
  private var line: NotchLineView? = null
  private var lineLayout: NotchGeometry.Layout? = null
  private var hint: View? = null
  private var removeLine: Runnable? = null
  /** `trusted`, `alpha80` or `unknown` (no window yet). */
  var fidelity = "unknown"
    private set
  /** Status bar hidden as the line window last saw it (immersive full screen). */
  var immersive = false
    private set
  /** Called on the main thread when [immersive] changes. */
  var onImmersive: (() -> Unit)? = null
  var reduced = false

  val lineAttached: Boolean get() = line?.isAttachedToWindow == true
  val hintAttached: Boolean get() = hint?.isAttachedToWindow == true

  /** The camera now, from the display cutout of the current window metrics. */
  fun camera(): NotchGeometry.Camera {
    val metrics = wm.currentWindowMetrics
    val insets = metrics.windowInsets
    val density = context.resources.displayMetrics.density
    val statusBar = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top.toFloat()
    val cutout = insets.displayCutout
    val top = cutout?.boundingRectTop
    val exclusion = top?.takeUnless { it.isEmpty }?.let { NotchGeometry.Box(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) }
    val hole = if (top == null || top.isEmpty) null else cutout.cutoutPath?.let { path ->
      val clip = Path().apply { addRect(RectF(top), Path.Direction.CW) }
      val camera = Path(path)
      if (!camera.op(clip, Path.Op.INTERSECT)) null else RectF().also { camera.computeBounds(it, true) }
        .let { NotchGeometry.Box(it.left, it.top, it.right, it.bottom) }
    }
    return NotchGeometry.camera(metrics.bounds.width().toFloat(), statusBar, exclusion, hole,
      FusionTokens.NotchGeometry.capsuleHeight.value * density * 1.5f)
  }

  /**
   * Draws the line in [mode]. [LineMode.Hidden] fades it out and removes the window, unless [keepAttached] (the
   * line is held back only by immersive full screen: the window stays, empty, to learn when the status bar returns).
   */
  fun line(mode: LineMode, progress: Float?, flash: Flash?, nowElapsed: Long, trustedPolicy: String, keepAttached: Boolean) {
    if (mode == LineMode.Hidden && flash == null && line == null) {
      if (keepAttached) attachLine(trustedPolicy) else return
    }
    if (mode != LineMode.Hidden || flash != null || keepAttached) {
      removeLine?.let { main.removeCallbacks(it) }
      removeLine = null
      attachLine(trustedPolicy)
    }
    val view = line ?: return
    view.reduced = reduced
    view.render(if (flash != null && mode == LineMode.Hidden) LineMode.Solid else mode, progress, flash, nowElapsed)
    if (mode == LineMode.Hidden && flash == null && !keepAttached && removeLine == null) {
      // After the 200 ms fade (120 ms reduced), the window goes: no empty window is left behind.
      val remove = Runnable { removeLine = null; detachLine() }
      removeLine = remove
      main.postDelayed(remove, (if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.lineFade).toLong() + 16)
    }
  }

  private fun attachLine(trustedPolicy: String) {
    if (line != null) return
    val camera = camera()
    val density = context.resources.displayMetrics.density
    val layout = NotchGeometry.layout(camera, density)
    val view = NotchLineView(context, layout)
    view.setOnApplyWindowInsetsListener { v, insets ->
      val hidden = !insets.isVisible(WindowInsets.Type.statusBars())
      if (hidden != immersive) { immersive = hidden; onImmersive?.invoke() }
      v.onApplyWindowInsets(insets)
    }
    val params = params(layout.window, "TakuFusionNotch", trustedPolicy)
    try {
      FusionSurfaces.addLineView(wm, view, params)
      line = view
      lineLayout = layout
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion notch line window unavailable", failed)
    }
  }

  private fun detachLine() {
    val view = line ?: return
    line = null
    lineLayout = null
    runCatching { FusionSurfaces.removeOverlayView(wm, view) }
    if (immersive) { immersive = false; onImmersive?.invoke() }
  }

  /** Shows the hint bar (replacing one already up) for a legal [cause]; the controller removes it at its deadline. */
  fun hint(text: String, plain: Boolean, cause: FusionSurfaces.Cause, trustedPolicy: String) {
    removeHint()
    val camera = camera()
    val density = context.resources.displayMetrics.density
    val box = NotchGeometry.hint(camera, density, NotchHintView.contentWidth(context, text, plain))
    val view = NotchHintView(context, text, plain, camera, box).also { it.reduced = reduced }
    try {
      FusionSurfaces.addOverlayView(wm, view, params(box, "TakuFusionHint", trustedPolicy), FusionSurfaces.Surface.Hint, cause)
      hint = view
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion hint window unavailable", failed)
    }
  }

  fun removeHint() {
    val view = hint ?: return
    hint = null
    runCatching { FusionSurfaces.removeOverlayView(wm, view) }
  }

  /** Everything away at once (part stopped, screen off). */
  fun clear() {
    removeLine?.let { main.removeCallbacks(it) }
    removeLine = null
    detachLine()
    removeHint()
  }

  private fun params(box: NotchGeometry.Box, title: String, trustedPolicy: String): WindowManager.LayoutParams {
    val params = WindowManager.LayoutParams(
      Math.round(box.width), Math.round(box.height),
      @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = Math.round(box.left)
      y = Math.round(box.top)
      this.title = title
      layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      fitInsetsTypes = 0
    }
    val trusted = trustedPolicy != "off" && trust(params)
    params.alpha = if (trusted) 1f else MAX_OBSCURING_ALPHA
    fidelity = if (trusted) "trusted" else "alpha80"
    return params
  }

  /** `LayoutParams.setTrustedOverlay()` is hidden API: by reflection, false when it is not there or refused. */
  private fun trust(params: WindowManager.LayoutParams): Boolean = try {
    WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(params)
    true
  } catch (_: ReflectiveOperationException) {
    false
  } catch (_: RuntimeException) {
    false
  }

  private companion object {
    const val TAG = "FusionNotch"
    /** Android's touch occlusion limit for an untrusted overlay (InputManager.getMaximumObscuringOpacityForTouch). */
    const val MAX_OBSCURING_ALPHA = 0.8f
  }
}
