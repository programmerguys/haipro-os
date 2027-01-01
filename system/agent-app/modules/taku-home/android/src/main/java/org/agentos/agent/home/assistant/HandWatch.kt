package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import org.agentos.agent.live.control.ScreenPoint

/**
 * Notices the user's own finger on the screen. A window of one pixel in the corner asks Android to be told whenever a
 * touch begins anywhere else. It sees neither where, nor what follows, and it stands in nobody's way: were this to fail,
 * the screen would go on working. Main thread.
 *
 * The pixel itself is where a gesture can go that is meant for nobody, see [AT].
 */
internal class HandWatch(private val service: AccessibilityService, private val touched: (MotionEvent) -> Unit) {
  private var view: View? = null

  fun start() {
    if (view != null) return
    val watcher = @SuppressLint("ViewConstructor") object : View(service) {
      @SuppressLint("ClickableViewAccessibility")
      override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && !injected(event)) touched(event)
        return false
      }
    }
    val params = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSPARENT).apply {
      gravity = Gravity.TOP or Gravity.LEFT
      if (Build.VERSION.SDK_INT >= 30) {
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      }
      title = "TakuLiveHands"
    }
    try {
      service.getSystemService(WindowManager::class.java).addView(watcher, params)
      view = watcher
    } catch (_: RuntimeException) {
      // The session works without it. A finger still cancels the gesture that is under way.
    }
  }

  fun stop() {
    val watcher = view ?: return
    view = null
    runCatching { service.getSystemService(WindowManager::class.java).removeViewImmediate(watcher) }
  }

  companion object {
    /** The place of the window. */
    val AT = ScreenPoint(0, 0)

    /** MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT, which Android sets on the gestures of every accessibility service. */
    private const val FROM_A_SERVICE = 0x800

    /** Our own taps and swipes. */
    fun injected(event: MotionEvent) = event.flags and FROM_A_SERVICE != 0
  }
}
