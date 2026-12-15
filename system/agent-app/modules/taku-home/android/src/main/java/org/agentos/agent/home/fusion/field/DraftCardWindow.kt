// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * Where the card sits (contract §2.4 草稿气泡): its bottom edge 12 dp above the other app's field, or above the
 * keyboard when that is higher. Pure, in px, so `DraftControllerTest` covers it.
 */
internal object DraftGeometry {
  /** Shadow room inside the window around the card: small enough never to cover the field 12 dp below. */
  val shadowTop: Dp = 6.dp
  val shadowBottom: Dp = 10.dp
  val shadowSide: Dp = 4.dp

  /**
   * The card's bottom edge in screen px: the higher of the field's top and the keyboard's top, minus 12 dp. With no
   * probe (or nothing usable in it) half the screen height, which stays clear of an open keyboard.
   */
  fun cardBottom(anchor: DraftController.Anchor?, displayHeight: Int, density: Float): Int {
    val gap = (FusionTokens.Size.Draft.aboveField.value * density).toInt()
    val edges = listOfNotNull(anchor?.fieldTop?.takeIf { it > 0 }, anchor?.imeTop?.takeIf { it > 0 })
    val edge = edges.minOrNull() ?: return displayHeight / 2
    return (edge - gap).coerceIn(displayHeight / 5, displayHeight)
  }

  /** The window's distance from the screen bottom (gravity BOTTOM) so the card's bottom lands on [cardBottom]. */
  fun windowY(cardBottom: Int, displayHeight: Int, density: Float): Int =
    (displayHeight - cardBottom - (shadowBottom.value * density).toInt()).coerceAtLeast(0)
}

/**
 * The draft card's own window (contract §3.4 "气泡的窗口"): `TYPE_SYSTEM_ALERT` (Home holds INTERNAL_SYSTEM_WINDOW),
 * `NOT_FOCUSABLE`, touchable, sized to the card, so the other app keeps its focus, keyboard and cursor and nothing
 * else on screen is covered [V3]. If the platform refuses that type it tries `TYPE_APPLICATION_OVERLAY`; if that is
 * refused too, [show] answers false and the draft parks (re-invoking shows it again). [fidelity] reports which one held.
 *
 * Every add goes through [FusionSurfaces.addOverlayView] as `DraftCard` × `UserActionResult` (red line R1).
 * Main thread only.
 */
internal class DraftCardWindow(private val context: Context, private val actions: Actions) {
  interface Actions {
    fun insert(); fun rewrite(); fun touch()
    /** True when the card is leaving (the draft parked); false when it stays (inserting). */
    fun swipe(): Boolean
    /** The keyboard's height as this window's IME insets report it, px (0 when hidden). */
    fun ime(height: Int)
  }

  private val windows = context.getSystemService(WindowManager::class.java)
  private var view: ComposeView? = null
  private var owner: WindowOwner? = null
  private var card by mutableStateOf<DraftController.Card?>(null)
  private var visible by mutableStateOf(false)
  private var dark by mutableStateOf(false)
  private var reduced by mutableStateOf(false)
  private var maxBody by mutableStateOf(240.dp)

  /** `systemAlert`, `applicationOverlay`, `unavailable`, or `none` before the first card. */
  var fidelity: String = "none"
    private set

  val showing: Boolean get() = view != null && visible

  /** Shows (or moves to) [next]; false when no window type is allowed. */
  fun show(next: DraftController.Card, dark: Boolean, reduced: Boolean): Boolean {
    this.dark = dark
    this.reduced = reduced
    val metrics = displaySize()
    val density = context.resources.displayMetrics.density
    val bottom = DraftGeometry.cardBottom(next.draft.anchor, metrics.second, density)
    // Body may scroll: the card never grows past the status bar.
    maxBody = ((bottom / density) - 48f - 113f).coerceAtLeast(FusionTokens.Size.Draft.bodyMinHeight.value).dp
    card = next
    val attached = view
    if (attached != null) {
      val params = attached.layoutParams as WindowManager.LayoutParams
      val y = DraftGeometry.windowY(bottom, metrics.second, density)
      if (params.y != y) { params.y = y; windows.updateViewLayout(attached, params) }
      visible = true
      return true
    }
    val compose = ComposeView(context)
    val lifecycle = WindowOwner().also { it.start() }
    compose.setViewTreeLifecycleOwner(lifecycle)
    compose.setViewTreeSavedStateRegistryOwner(lifecycle)
    compose.setContent { Content() }
    // Follow the keyboard while the card is up: a height change re-probes the field and the card moves (QA ② #2).
    compose.setOnApplyWindowInsetsListener { v, insets ->
      if (Build.VERSION.SDK_INT >= 30) actions.ime(insets.getInsets(WindowInsets.Type.ime()).bottom)
      v.onApplyWindowInsets(insets)
    }
    for (type in listOf(TYPE_SYSTEM_ALERT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)) {
      try {
        FusionSurfaces.addOverlayView(windows, compose, params(type, metrics, bottom, density),
          FusionSurfaces.Surface.DraftCard, FusionSurfaces.Cause.UserActionResult)
        fidelity = if (type == TYPE_SYSTEM_ALERT) "systemAlert" else "applicationOverlay"
        view = compose
        owner = lifecycle
        visible = true
        return true
      } catch (refused: RuntimeException) {
        // WindowManager.BadTokenException / InvalidDisplayException / SecurityException: try the next type.
      }
    }
    lifecycle.stop()
    fidelity = "unavailable"
    return false
  }

  /** Leaves with the exit motion (0.7 × the entrance), then removes the window. */
  fun hide() {
    if (view == null) return
    visible = false
  }

  /** Removes the window at once (process going away, part reinstalled). */
  fun dispose() {
    view?.let { FusionSurfaces.removeOverlayView(windows, it) }
    owner?.stop()
    view = null
    owner = null
    card = null
  }

  private fun params(type: Int, size: Pair<Int, Int>, bottom: Int, density: Float) = WindowManager.LayoutParams(
    size.first - 2 * (DraftGeometry.shadowSide.value * density).toInt(),
    WindowManager.LayoutParams.WRAP_CONTENT,
    type,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
      WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
    PixelFormat.TRANSLUCENT,
  ).apply {
    gravity = Gravity.BOTTOM or Gravity.START
    x = (DraftGeometry.shadowSide.value * density).toInt()
    y = DraftGeometry.windowY(bottom, size.second, density)
    title = "TakuFusionDraft"
    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
  }

  private fun displaySize(): Pair<Int, Int> {
    val bounds = windows.maximumWindowMetrics.bounds
    return bounds.width() to bounds.height()
  }

  @androidx.compose.runtime.Composable
  private fun Content() {
    val current = card ?: return
    val density = LocalDensity.current
    val enter = remember { FusionMotion.sheetRise(reduced) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(visible) {
      if (visible) {
        progress.animateTo(1f, if (enter.easing == null) tween(enter.durationMs) else tween(enter.durationMs, enter.delayMs, enter.easing))
      } else {
        val exit = FusionMotion.exit(enter, reduced)
        progress.animateTo(0f, if (exit.easing == null) tween(exit.durationMs) else tween(exit.durationMs, easing = exit.easing))
        dispose()
      }
    }
    val side = FusionTokens.Size.Draft.sideInset - DraftGeometry.shadowSide
    Box(
      Modifier
        .fillMaxWidth()
        .padding(start = side, end = side, top = DraftGeometry.shadowTop, bottom = DraftGeometry.shadowBottom)
        .graphicsLayer {
          alpha = progress.value
          // No offscreen buffer while fading in: it would clip the shadow and Dark's rim until the rise ends.
          compositingStrategy = CompositingStrategy.ModulateAlpha
          translationY = (1f - progress.value) * with(density) { enter.distanceDp.dp.toPx() }
        },
    ) {
      DraftCard(
        card = current,
        colors = if (dark) DraftColors.Dark else DraftColors.Light,
        reducedMotion = reduced,
        maxBodyHeight = maxBody,
        onInsert = actions::insert,
        onRewrite = actions::rewrite,
        onSwipe = actions::swipe,
        onTouch = actions::touch,
      )
    }
  }

  /** The lifecycle and saved-state owners a ComposeView needs outside an Activity. */
  private class WindowOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

    fun start() {
      saved.performRestore(null)
      registry.currentState = Lifecycle.State.RESUMED
    }

    fun stop() {
      registry.currentState = Lifecycle.State.DESTROYED
    }
  }

  private companion object {
    /** Deprecated for ordinary apps; Home holds INTERNAL_SYSTEM_WINDOW, which still allows it. */
    @Suppress("DEPRECATION") const val TYPE_SYSTEM_ALERT = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
  }
}
