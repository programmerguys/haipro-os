package org.agentos.agent.bridge.hotbundle

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.Window

/**
 * Feeds this app's volume keys to [EscapeHatchController] by wrapping each resumed Activity's
 * [Window.Callback] (no Activity code changes). The key is always passed on unchanged, so volume still
 * works; focus loss resets the hold. Methods Java declares `default` are forwarded explicitly: Kotlin's
 * `by` delegation does not forward them, and AppCompat's own wrapper relies on them.
 */
internal class EscapeKeyWindowCallback(
  private val base: Window.Callback,
  private val controller: EscapeHatchController,
) : Window.Callback by base {
  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    when (event.action) {
      KeyEvent.ACTION_DOWN -> controller.onKey(event.keyCode, pressed = !event.isCanceled)
      KeyEvent.ACTION_UP -> controller.onKey(event.keyCode, pressed = false)
    }
    return base.dispatchKeyEvent(event)
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    if (!hasFocus) controller.reset()
    base.onWindowFocusChanged(hasFocus)
  }

  override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>?, menu: Menu?, deviceId: Int) =
    base.onProvideKeyboardShortcuts(data, menu, deviceId)

  override fun onPointerCaptureChanged(hasCapture: Boolean) = base.onPointerCaptureChanged(hasCapture)

  companion object {
    /** Idempotent: an Activity whose window already carries the wrapper is left alone. */
    fun attach(activity: Activity, controller: EscapeHatchController) {
      val window = activity.window ?: return
      val current = window.callback ?: return
      if (current is EscapeKeyWindowCallback) return
      window.callback = EscapeKeyWindowCallback(current, controller)
    }
  }
}

/**
 * Debug / adb trigger, declared in the module manifest behind `android.permission.DUMP` (held by the adb
 * shell and root, never by ordinary apps). Manifest-declared, so it also reaches a process that is not
 * running; Android only delivers it when the broadcast names the package:
 * `adb shell am broadcast -a org.agentos.agent.ACTION_ESCAPE_TO_GOLDEN_SHELL -p <package>`
 * (`…ACTION_UNLOCK_GOLDEN_SHELL` lifts the lock).
 */
class EscapeHatchReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    // Finished from the control thread once the outcome is on disk: a process started only for this
    // broadcast stays alive until then.
    val pending = goAsync()
    HotBundleRuntime.onEscapeBroadcast(context, intent.action) { pending.finish() }
  }
}
