package org.agentos.agent.bridge.livehosts.lock

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import org.agentos.agent.bridge.livehosts.LiveSurfaceActivity
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate

/**
 * Shows `LiveLockCanvasRoot` (clock, date, a redacted agent status) over the lock screen. Information only.
 *
 * SAFETY RED LINES (src/liveapps/LockCanvasBridge.ts; LockCanvasSafetyTest pins them):
 *  1. Never the unlock. There is no credential, PIN, pattern, biometric or keyguard-dismiss path from JS: the only way
 *     out is [handBackToUnlock], which asks the *system* for its own bouncer (`requestDismissKeyguard`) and finishes.
 *     `showWhenLocked` draws over the keyguard without disabling it; the device stays locked underneath.
 *  2. Never over a call or the emergency dialer. It does not open while a call is ringing or active ([refusal]), and
 *     the moment anything else comes on top (incoming-call UI, emergency dialer, camera, the screen turning off) the
 *     Activity stops and finishes ([onStop]), so it never comes back over them.
 *  3. Never stuck. Back finishes it; no first frame within 1.5 s, a JS error or `requestNativeFallback` finish it at
 *     once (LiveSurfaceActivity), and the stock lock screen is what was underneath all along.
 *
 * Entries: `am start -a org.agentos.agent.action.SHOW_LIVE_LOCK_CANVAS -p <package>` (adb / DUMP holders only), the
 * same action as a DUMP-guarded broadcast, or [LiveLockCanvas.show] in-process. Off unless `files/live_home_surface`
 * exists; `files/live_lock_canvas_off` keeps just this surface native.
 */
class LiveLockCanvasActivity : LiveSurfaceActivity() {
  override val component = COMPONENT
  override val surfaceName = LiveSurfaceGate.LOCK_CANVAS
  private var handingBack = false

  override fun onCreate(savedInstanceState: Bundle?) {
    // Before the window exists: draw over the keyguard (it stays locked) and wake the screen for an explicit show.
    setShowWhenLocked(true)
    setTurnScreenOn(true)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    super.onCreate(savedInstanceState)
  }

  override fun refusal(): String? {
    val audio = getSystemService(AudioManager::class.java)
    return LockCanvasSafety.refusal(audioMode = audio?.mode ?: AudioManager.MODE_NORMAL)
  }

  override fun initialProps(): Bundle {
    val (top, bottom) = barInsetsDp()
    return Bundle().apply {
      putDouble("topInset", top + 24.0)
      putDouble("bottomInset", bottom + 16.0)
      putBoolean("hour12", !android.text.format.DateFormat.is24HourFormat(this@LiveLockCanvasActivity))
      putString("theme", LiveLockCanvas.store(this@LiveLockCanvasActivity).theme())
    }
  }

  /** The stock lock screen is directly underneath: going native is just leaving. */
  override fun onNative(reason: String) {
    Log.i(TAG, "back to the stock lock screen: $reason")
    finish()
  }

  /** Red line 2: anything on top (a call, the emergency dialer, screen off) ends the canvas for good. */
  override fun onStop() {
    super.onStop()
    if (!isChangingConfigurations) finish()
  }

  /**
   * The user swiped up: ask the system for its own bouncer and leave. The canvas never unlocks anything; whatever
   * the bouncer's outcome (unlocked, cancelled, error) the Activity finishes, so it is never left on top of an
   * unlocked phone or between the user and the stock lock screen.
   */
  fun handBackToUnlock(reason: String) {
    if (handingBack || isFinishing) return
    handingBack = true
    Log.i(TAG, "hand back to the system unlock: $reason")
    val keyguard = getSystemService(KeyguardManager::class.java)
    if (keyguard == null || !keyguard.isKeyguardLocked) { finish(); return }
    try {
      keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
        override fun onDismissSucceeded() { finish() }
        override fun onDismissCancelled() { finish() }
        override fun onDismissError() { finish() }
      })
    } catch (e: RuntimeException) {
      Log.w(TAG, "requestDismissKeyguard refused; leaving the stock lock screen", e)
      finish()
      return
    }
    // The callback normally finishes us as the bouncer resolves; never hang around longer than this regardless.
    main.postDelayed({ if (!isFinishing && !isDestroyed && !(keyguard.isKeyguardLocked)) finish() }, HAND_BACK_CHECK_MS)
  }

  companion object {
    const val COMPONENT = "LiveLockCanvasRoot"
    const val ACTION_SHOW = "org.agentos.agent.action.SHOW_LIVE_LOCK_CANVAS"
    private const val TAG = "TakuLockCanvas"
    private const val HAND_BACK_CHECK_MS = 1_500L
  }
}

/** Pure safety rules for when the canvas may open. */
object LockCanvasSafety {
  /** A reason to refuse, or null. Any non-normal audio mode means a call is ringing or live (no permission needed). */
  fun refusal(audioMode: Int): String? = when (audioMode) {
    AudioManager.MODE_RINGTONE -> "ringing"
    AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, MODE_CALL_SCREENING, MODE_CALL_REDIRECT, MODE_COMMUNICATION_REDIRECT -> "in-call"
    else -> null
  }

  /** AudioManager.MODE_CALL_SCREENING (API 30), MODE_CALL_REDIRECT / MODE_COMMUNICATION_REDIRECT (API 33). */
  private const val MODE_CALL_SCREENING = 4
  private const val MODE_CALL_REDIRECT = 5
  private const val MODE_COMMUNICATION_REDIRECT = 6

  /**
   * The JS-callable surface of `TakuLockCanvas`. Pinned by LockCanvasSafetyTest: nothing in it may unlock, dismiss,
   * read credentials, answer calls or dial.
   */
  val JS_FUNCTIONS = listOf("getTheme", "setTheme", "getStatus", "handBackToUnlock", "requestNativeFallback", "reportReady")
}

/** Process-wide lock canvas state shared by the module, the receiver and the Activity. */
object LiveLockCanvas {
  @Volatile private var store: LockCanvasStore? = null

  fun store(context: Context): LockCanvasStore = store ?: synchronized(this) {
    store ?: LockCanvasStore(context.applicationContext.filesDir).also { store = it }
  }

  /** Opens the canvas (it decides itself whether it may). From an Activity it stays in that task's flow. */
  fun show(context: Context): Boolean = try {
    val intent = Intent(context, LiveLockCanvasActivity::class.java)
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
  } catch (e: RuntimeException) {
    Log.w("TakuLockCanvas", "cannot start the lock canvas", e)
    false
  }
}
