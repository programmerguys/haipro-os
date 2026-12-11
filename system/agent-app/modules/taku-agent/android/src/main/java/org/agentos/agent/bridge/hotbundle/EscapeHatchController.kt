package org.agentos.agent.bridge.hotbundle

/**
 * The anti-brick escape hatch, as a pure state machine (no Android types, so it is unit-tested on the JVM).
 *
 * Triggers:
 * - Volume up + volume down both held for [holdMs] (3 s). Key repeats are ignored; releasing either key,
 *   a cancelled key or the window losing focus ([reset]) aborts the hold. One hold fires at most once.
 * - [ACTION_ESCAPE_TO_GOLDEN_SHELL] (adb / root debug broadcast, see [EscapeHatchReceiver]).
 *
 * [onEscape] runs outside this object's lock with the trigger name (`keys` / `broadcast`); the runtime
 * then sets the golden lock, clears the hot slots and reloads React onto the APK's own bundle.
 * [onUnlock] handles [ACTION_UNLOCK_GOLDEN_SHELL].
 */
class EscapeHatchController(
  private val scheduler: HotBundleScheduler,
  private val onEscape: (String) -> Unit,
  private val onUnlock: (String) -> Unit = {},
  private val holdMs: Long = HOLD_MS,
) {
  private val down = HashSet<Int>()
  private var timer: Cancellable? = null
  /** Bumped by every press/release/reset: a timer from an older hold must not fire. */
  private var generation = 0L
  private var firedThisHold = false

  /** True while both keys are down and the hold timer runs. */
  val armed: Boolean @Synchronized get() = timer != null

  /** A volume key went down ([pressed]) or up / was cancelled. Other keys are ignored. Never consumes the key. */
  fun onKey(keyCode: Int, pressed: Boolean) {
    if (keyCode != KEYCODE_VOLUME_UP && keyCode != KEYCODE_VOLUME_DOWN) return
    synchronized(this) {
      if (pressed) {
        if (!down.add(keyCode)) return // auto-repeat of a key already held
      } else {
        if (!down.remove(keyCode)) return
        cancelLocked()
        if (down.isEmpty()) firedThisHold = false
        return
      }
      if (down.size == 2 && timer == null && !firedThisHold) {
        val mine = ++generation
        timer = scheduler.schedule(holdMs) { fire(mine) }
      }
    }
  }

  /** Focus lost / Activity paused: a key-up may never arrive, so forget every held key. */
  @Synchronized
  fun reset() {
    down.clear()
    firedThisHold = false
    cancelLocked()
  }

  /** Handles the debug broadcasts; false for any other action. */
  fun onBroadcast(action: String?): Boolean = when (action) {
    ACTION_ESCAPE_TO_GOLDEN_SHELL -> { onEscape(TRIGGER_BROADCAST); true }
    ACTION_UNLOCK_GOLDEN_SHELL -> { onUnlock(TRIGGER_BROADCAST); true }
    else -> false
  }

  private fun fire(mine: Long) {
    synchronized(this) {
      if (mine != generation || timer == null || down.size != 2) return
      timer = null
      firedThisHold = true
    }
    onEscape(TRIGGER_KEYS)
  }

  private fun cancelLocked() {
    generation++
    timer?.cancel()
    timer = null
  }

  companion object {
    const val HOLD_MS = 3_000L
    /** android.view.KeyEvent values, repeated so this class stays free of Android types. */
    const val KEYCODE_VOLUME_UP = 24
    const val KEYCODE_VOLUME_DOWN = 25
    const val ACTION_ESCAPE_TO_GOLDEN_SHELL = "org.agentos.agent.ACTION_ESCAPE_TO_GOLDEN_SHELL"
    const val ACTION_UNLOCK_GOLDEN_SHELL = "org.agentos.agent.ACTION_UNLOCK_GOLDEN_SHELL"
    const val TRIGGER_KEYS = "keys"
    const val TRIGGER_BROADCAST = "broadcast"
  }
}
