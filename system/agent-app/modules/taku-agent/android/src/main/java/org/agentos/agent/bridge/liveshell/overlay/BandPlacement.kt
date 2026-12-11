package org.agentos.agent.bridge.liveshell.overlay

import android.view.MotionEvent
import android.view.WindowManager

/**
 * Where a band window ([OverlayWindowHost] with a height, the live island) sits, and which window types it tries.
 * Pure Kotlin so the rules are unit tested.
 *
 * Why the band starts below the status bar: SystemUI's `StatusBar` window is layered above every type this app may
 * add without side effects (`TYPE_SYSTEM_ALERT`, `TYPE_APPLICATION_OVERLAY`) and is touchable over its whole frame.
 * A capsule drawn inside that frame is covered by the status bar icons and every tap on it goes to SystemUI (Pixel 9:
 * capsule `y = 15..111 px` inside the status bar's `0..173 px`). The types above the status bar are worse trades:
 * `TYPE_SYSTEM_ERROR` (allowed by INTERNAL_SYSTEM_WINDOW) also draws over the notification shade, the keyguard and the
 * volume dialog; `TYPE_STATUS_BAR_SUB_PANEL` / `_ADDITIONAL` need STATUS_BAR_SERVICE, which this app does not hold.
 * So the band moves instead of the layer: its top edge is the lowest edge the status bar can reach, whatever the
 * window type, and nothing the island claims can overlap the status bar's input area.
 */
internal object BandPlacement {
  /**
   * The band's top edge (px): the largest of the status bar inset (ignoring visibility, so an app hiding the status
   * bar does not move the island), the cutout's top inset and the `status_bar_height` dimen. Unknown values are 0.
   */
  fun topPx(statusBarInsetPx: Int, cutoutTopPx: Int, statusBarDimenPx: Int): Int =
    maxOf(0, statusBarInsetPx, cutoutTopPx, statusBarDimenPx)

  /** The band's height (px) once moved down by [topPx]: never past the screen's bottom edge, never below 1. */
  fun heightPx(bandPx: Int, topPx: Int, screenHeightPx: Int): Int =
    bandPx.coerceAtMost(screenHeightPx - topPx).coerceAtLeast(1)

  /** Window types in the order tried; none of them is layered above the status bar (see the class comment). */
  @Suppress("DEPRECATION")
  val WINDOW_TYPES: List<Int> = listOf(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)

  /**
   * Adds with the first type [add] accepts; a refusal (`BadTokenException` / `SecurityException`) moves on to the
   * next. Null when every type was refused.
   */
  inline fun firstAccepted(types: List<Int>, add: (Int) -> Unit): Int? {
    for (type in types) {
      try {
        add(type)
        return type
      } catch (_: RuntimeException) {
        // Refused: try the next type.
      }
    }
    return null
  }
}

/**
 * Layer 3 of [OverlayWindowHost]'s touch rules as plain logic ([OverlayWindowHost.GuardFrame] feeds it): a gesture
 * reaches React only when its `ACTION_DOWN` lands inside a live claim, and a touch outside the window releases every
 * claim when [releaseOnOutside].
 *
 * Coordinates are window-local (`MotionEvent.getX/getY` on the window's root view), the same space as the claimed
 * rectangles and the window's touchable region. Screen coordinates (`rawX/rawY`) are wrong as soon as the window does
 * not start at the screen's top-left: the island band starts below the status bar.
 */
internal class TouchGate(private val controller: TouchableRegionController, private val releaseOnOutside: Boolean) {
  private var tracking = false

  /** True when the event goes on to React. */
  fun admit(action: Int, x: Float, y: Float): Boolean {
    if (action == MotionEvent.ACTION_OUTSIDE) {
      if (releaseOnOutside) controller.clear(OverlayWindowHost.REASON_OUTSIDE)
      return false
    }
    if (action == MotionEvent.ACTION_DOWN) tracking = controller.accepts(x, y)
    if (!tracking) return false
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) tracking = false
    return true
  }

  /** Dispatching threw: drop the rest of the gesture. */
  fun abort() { tracking = false }
}
