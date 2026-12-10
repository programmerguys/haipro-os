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
 * smallest card instead). Which one the Pixel 9 grants is V1, measured on the device. A policy flip while windows are
 * up ([adoptPolicy]) takes them down at once, so the next render adds them again under the new rule.
 *
 * Immersive full screen is read from a third window, [probe]: a 1 × 1 invisible `TYPE_APPLICATION_OVERLAY` layered
 * below the status bar, attached and removed with the line. The line window itself cannot tell: it sits above the
 * status bar, and WindowManager gives a window only the insets sources above it (see [NotchImmersive]).
 *
 * Geometry follows the display: a rotation (or any display change that moves the camera) takes both windows down
 * and tells [onGeometry], and the controller draws them again at the new camera (a sweep can hang there for minutes,
 * a solid line for hours).
 */
internal class FusionNotchWindow(private val context: Context) {
  private val wm = context.getSystemService(WindowManager::class.java)
  private val main = Handler(Looper.getMainLooper())
  private var line: NotchLineView? = null
  /** The immersive probe, up while the line window is. */
  private var probe: View? = null
  private var lineLayout: NotchGeometry.Layout? = null
  private var hint: NotchHintView? = null
  /** Hints on their way out (their windows go when the exit animation ends). */
  private val leaving = ArrayList<NotchHintView>()
  private var removeLine: Runnable? = null
  /** The trustedOverlay policy each attached window was added under. */
  private var linePolicy: String? = null
  private var hintPolicy: String? = null
  /** The camera the attached windows were placed at. */
  private var placedAt: NotchGeometry.Camera? = null
  private var placedRotation = 0
  private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
  /** Called on the main thread after a display change moved the camera and the windows were taken down. */
  var onGeometry: (() -> Unit)? = null
  /** `trusted`, `alpha80` or `unknown` (no window yet). */
  var fidelity = "unknown"
    private set
  /** Status bar hidden as the probe window last saw it (immersive full screen); false while there is no probe. */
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
    // Added under another trustedOverlay rule: away now (no fade), and added again below under the new one.
    if (line != null && linePolicy != trustedPolicy) {
      removeLine?.let { main.removeCallbacks(it) }
      removeLine = null
      detachLine()
    }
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
    val params = params(layout.window, "TakuFusionNotch", trustedPolicy)
    try {
      FusionSurfaces.addLineView(wm, view, params)
      line = view
      lineLayout = layout
      linePolicy = trustedPolicy
      placed(camera)
      attachProbe()
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion notch line window unavailable", failed)
    }
  }

  /** The immersive probe (see the class comment). Without it (refused) the line never counts the screen immersive. */
  private fun attachProbe() {
    if (probe != null) return
    val view = View(context)
    view.setOnApplyWindowInsetsListener { v, insets ->
      val type = WindowInsets.Type.statusBars()
      val hidden = NotchImmersive.hidden(insets.getInsetsIgnoringVisibility(type).top, insets.isVisible(type))
      if (hidden != immersive) { immersive = hidden; onImmersive?.invoke() }
      v.onApplyWindowInsets(insets)
    }
    val params = WindowManager.LayoutParams(
      1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
      PixelFormat.TRANSLUCENT,
    ).apply {
      // Top-left corner, inside the status bar's band (into the cutout too), so the bar's inset reaches it.
      gravity = Gravity.TOP or Gravity.START
      title = "TakuFusionNotchProbe"
      layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      fitInsetsTypes = 0
      // Draws nothing and is never counted against touches beneath it.
      alpha = 0f
    }
    try {
      FusionSurfaces.addProbeView(wm, view, params)
      probe = view
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion notch immersive probe unavailable", failed)
    }
  }

  private fun detachLine() {
    val view = line ?: return
    line = null
    lineLayout = null
    linePolicy = null
    runCatching { FusionSurfaces.removeOverlayView(wm, view) }
    probe?.let { runCatching { FusionSurfaces.removeOverlayView(wm, it) } }
    probe = null
    if (immersive) { immersive = false; onImmersive?.invoke() }
  }

  /**
   * Shows the hint bar (replacing one already up, at once) for a legal [cause]; the controller ends it at its
   * deadline with [removeHint], which plays the way out. [text] is fitted to the bar first ([NotchHintView.fit]).
   */
  fun hint(text: String, plain: Boolean, cause: FusionSurfaces.Cause, trustedPolicy: String) {
    removeHint(animate = false)
    val camera = camera()
    val density = context.resources.displayMetrics.density
    val shown = NotchHintView.fit(context, text, plain)
    val box = NotchGeometry.hint(camera, density, NotchHintView.contentWidth(context, shown, plain))
    val view = NotchHintView(context, shown, plain, camera, box).also { it.reduced = reduced }
    view.contentDescription = text
    view.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    try {
      FusionSurfaces.addOverlayView(wm, view, params(box, "TakuFusionHint", trustedPolicy), FusionSurfaces.Surface.Hint, cause)
      hint = view
      hintPolicy = trustedPolicy
      placed(camera)
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion hint window unavailable", failed)
    }
  }

  /** Ends the hint: [animate] plays the way out (text, then the shape back into the camera) before the window goes. */
  fun removeHint(animate: Boolean = true) {
    val view = hint ?: return
    hint = null
    hintPolicy = null
    if (!animate || !view.isAttachedToWindow) { detachHint(view); return }
    leaving += view
    view.onGone = { detachHint(view) }
    view.leave()
    // Fail-safe: a view that stops drawing (screen off mid-exit) still goes.
    main.postDelayed({ detachHint(view) }, NotchHintMotion.outMs(reduced) + 100)
  }

  private fun detachHint(view: NotchHintView) {
    leaving -= view
    if (view.isAttachedToWindow || view.parent != null) runCatching { FusionSurfaces.removeOverlayView(wm, view) }
  }

  /** Everything away at once (part stopped, screen off, display moved, policy flipped). */
  fun clear() {
    removeLine?.let { main.removeCallbacks(it) }
    removeLine = null
    detachLine()
    removeHint(animate = false)
    leaving.toList().forEach(::detachHint)
  }

  /**
   * True (after taking every window down) when a window is up under a trustedOverlay rule other than [trustedPolicy]:
   * the caller then draws again, and the windows come back under the new rule.
   */
  fun adoptPolicy(trustedPolicy: String): Boolean {
    val stale = (line != null && linePolicy != trustedPolicy) || (hint != null && hintPolicy != trustedPolicy)
    if (stale) clear()
    return stale
  }

  private fun rotation(): Int = runCatching {
    context.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
  }.getOrNull() ?: 0

  private fun placed(camera: NotchGeometry.Camera) {
    placedAt = camera
    placedRotation = rotation()
    if (displayListener != null) return
    val displays = context.getSystemService(android.hardware.display.DisplayManager::class.java) ?: return
    val listener = object : android.hardware.display.DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) = Unit
      override fun onDisplayRemoved(displayId: Int) = Unit
      override fun onDisplayChanged(displayId: Int) {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) return
        val before = placedAt ?: return
        if (line == null && hint == null) return
        val moved = rotation() != placedRotation || runCatching { camera() }.getOrNull().let { it != null && it != before }
        if (!moved) return
        clear()
        placedAt = null
        // Next loop: the window metrics the new camera is read from have caught up with the display by then.
        main.post { onGeometry?.invoke() }
      }
    }
    displays.registerDisplayListener(listener, main)
    displayListener = listener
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
