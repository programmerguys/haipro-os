package org.agentos.agent.home.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.agentos.agent.home.R
import org.agentos.agent.home.ScreenState
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.TakuLivePanelActivity
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.recording.RecordingState
import org.agentos.agent.live.service.LiveService
import org.agentos.agent.live.service.SessionNotice
import org.json.JSONObject
import java.util.UUID

/**
 * UI and Provider share the same state. Opening a panel cannot grant screen or microphone access. Besides the panel,
 * only the user's own long press of the power button starts a session ([longPress]), once they allowed that.
 */
internal object SystemTakuLive {
  private val running = MutableStateFlow(false)
  val active = running.asStateFlow()
  private var id: String? = null
  val sessionId get() = id
  private var sharing = false

  /** The shared app is in front: capture may begin, or go on after a pause. */
  fun share() {
    pauseSource = null
    pausedAt = 0L
    if (acceptingInput()) TakuLiveHost.current?.backgroundSince?.value = System.currentTimeMillis()
  }

  fun acceptingInput(): Boolean = sharing && running.value

  fun revokeScreen() { sharing = false }

  private var pauseSource: String? = null
  private var pausedAt = 0L

  fun pause(reason: String = "PANEL") {
    pauseSource = reason
    pausedAt = SystemClock.elapsedRealtime()

    TakuLiveHost.current?.let {
      it.backgroundSince.value = null
      it.controller.pauseAudio()
    }
  }

  /** Ends a pause that began for [reason]. Any other pause waits for the user. */
  fun resume(reason: String) { if (pauseSource == reason) share() }

  /** New requests require a session the user started, the main display and a hidden panel. */
  fun permit(): String? = id?.takeIf {
    sharing && TakuLiveHost.current?.backgroundSince?.value != null
  }


  internal fun blocked(context: Context): String? = when {
    !ScreenState.usable(context) -> "DEVICE_LOCKED"
    !running.value && AssistantSession.get(context).takuLiveVoiceBusy() -> "VOICE_BUSY"
    else -> null
  }

  fun open(context: Context, settings: Boolean = false): String? {
    check(Looper.myLooper() == Looper.getMainLooper())
    blocked(context)?.let { return it }
    return try {
      if (running.value) pause()
      context.startActivity(Intent(context, TakuLivePanelActivity::class.java)
        .putExtra(TakuLivePanelActivity.EXTRA_OPEN_SETTINGS, settings)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
      null
    } catch (_: RuntimeException) { "UNAVAILABLE" }
  }

  /** A read must not create the host: it owns the account store. */
  private fun settings(context: Context): LiveSettings = TakuLiveHost.current?.settings ?: LiveSettings(context)

  /**
   * After a boot or an update, when the screen service comes up: the first long press should not pay for loading. The
   * network is left alone until the user starts something, or the service would learn when this phone is in use.
   */
  fun ready(context: Context) {
    val app = context.applicationContext
    main.postDelayed({
      if (settings(app).current.longPressStart) TakuLiveHost.get(app).controller.warmUp(connect = false)
    }, SETTLE_MS)
  }

  /**
   * A long press of the power button with no session running. True when it was used up here and the assistant must
   * stay closed. Never call this for anything but the system's own invocation: it opens the microphone.
   */
  fun longPress(context: Context, physical: Boolean): Boolean {
    check(Looper.myLooper() == Looper.getMainLooper())
    var missing: TakuLiveLongPress.Missing? = null
    val action = TakuLiveLongPress.action(
      enabled = settings(context).current.longPressStart,
      physical = physical,
      usable = ScreenState.usable(context),
      voiceBusy = { blocked(context) == "VOICE_BUSY" },
      missing = { missing(context).also { missing = it } },
    )
    when (action) {
      TakuLiveLongPress.Action.ASSISTANT -> return false
      TakuLiveLongPress.Action.BUSY -> notice(context, R.string.assistant_taku_live_busy)
      TakuLiveLongPress.Action.PANEL -> {
        missing?.notice?.let { TakuLiveHost.get(context).controller.showProblem(it) }
        if (open(context) != null) notice(context, R.string.assistant_taku_live_unavailable)
      }
      TakuLiveLongPress.Action.START -> start(context)
    }
    return true
  }

  private fun missing(context: Context): TakuLiveLongPress.Missing? {
    val host = TakuLiveHost.get(context)
    return TakuLiveLongPress.missing(
      signedIn = host.controller.hasAccount,
      screenService = HaiProScreenService.available(),
      liveVoice = host.settings.current.liveMic,
      microphone = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
      notifications = LiveService.notificationsEnabled(context),
    )
  }

  private fun start(context: Context) {
    val host = TakuLiveHost.get(context)
    // In front of its own panel, the press is the panel's start button: the panel has to leave before sharing.
    host.panelStart?.let { return it() }
    AssistantSession.get(context).let { if (it.state.value.entry != EntryMode.None) it.closeEntry() }
    host.controller.startOrFollowUp(null) { shareWhenClear(context, id, SystemClock.elapsedRealtime() + CLEAR_WITHIN_MS) }
    if (running.value) notice(context, R.string.assistant_taku_live_starting, CONNECT_WITHIN_MS)
    else SessionNotice.show(context, host.controller.sessionState.value.errorBanner
      ?: context.getString(R.string.assistant_taku_live_unavailable), SessionNotice.LONG_MS)
  }

  /**
   * The panel flow begins sharing when the panel has left the screen. Without a panel, this waits for the user's app
   * to hold focus: the long press may still be closing the notification shade.
   */
  private fun shareWhenClear(context: Context, session: String?, until: Long, nudged: Boolean = false) {
    if (session != id || !acceptingInput() || TakuLiveHost.current?.panelVisible == true) return
    val front = HaiProScreenService.front()
    if (front == ScreenAccess.Front.CLEAR) return share()
    if (SystemClock.elapsedRealtime() < until) {
      val nudge = front == ScreenAccess.Front.UNKNOWN && !nudged
      if (nudge) nudgeFocus(context)
      main.postDelayed({ shareWhenClear(context, session, until, nudged || nudge) }, CLEAR_POLL_MS)
      return
    }
    stop()
    notice(context, R.string.assistant_taku_live_protected, SessionNotice.LONG_MS)
  }

  /**
   * The screen service only learns whose window is in front from that window's events, so an app that was there before
   * the service connected (after an update, say) stays unknown until focus moves. Borrow focus for a moment without
   * showing anything: the app announces itself when it gets focus back. The borrowed window must stay silent, or it
   * would itself count as the app in front.
   */
  private fun nudgeFocus(context: Context) {
    val windows = context.getSystemService(WindowManager::class.java) ?: return
    val view = object : View(context) {
      override fun sendAccessibilityEvent(eventType: Int) = Unit
      override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) = Unit
    }
    val params = WindowManager.LayoutParams(1, 1, SessionNotice.WINDOW_TYPE,
      WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSPARENT).apply { title = "TakuLiveFocus" }
    try { windows.addView(view, params) } catch (_: RuntimeException) { return }
    main.postDelayed({ runCatching { windows.removeViewImmediate(view) } }, NUDGE_MS)
  }

  private fun notice(context: Context, message: Int, forMs: Long = SessionNotice.SHORT_MS) =
    SessionNotice.show(context, context.getString(message), forMs)

  private val main = Handler(Looper.getMainLooper())
  /** Only how long "starting" may stay up. The live cue or the failure replaces it before that. */
  private const val CONNECT_WITHIN_MS = 15_000L
  private const val CLEAR_WITHIN_MS = 1_500L
  private const val CLEAR_POLL_MS = 80L
  private const val NUDGE_MS = 150L
  /** The rest of the phone starts first. */
  private const val SETTLE_MS = 5_000L

  /** Called on the UI thread by the same controller that owns the foreground service. */
  fun changed(value: Boolean) {
    check(Looper.myLooper() == Looper.getMainLooper())
    if (running.value == value) return
    id = if (value) UUID.randomUUID().toString() else null
    if (value) {
      pauseSource = null
      pausedAt = 0L
    }
    sharing = value
    running.value = value
  }

  fun stop() {
    revokeScreen()
    if (active.value) TakuLiveHost.current?.controller?.endSession()
  }

  private fun configure(context: Context, options: TakuLiveOptions) {
    val settings = TakuLiveHost.get(context).settings
    if (options.longPressStart != null && !settings.setLongPressStartByAgent(options.longPressStart))
      throw AssistantException("CONSENT_REQUIRED", "The user must turn this on once in the Taku Live panel on the phone")
    options.speech?.let(settings::setSpeech)
    options.speechVoice?.let(settings::setSpeechVoice)
  }

  private fun snapshot(context: Context): JSONObject {
    val host = TakuLiveHost.current
    val state = host?.controller?.sessionState?.value
    return JSONObject().apply {
      put("active", running.value)
      put("sessionId", id ?: JSONObject.NULL)
      put("panelVisible", host?.panelVisible == true)
      val paused = running.value && permit() == null
      put("paused", paused)
      if (paused) {
        put("pauseReason", pauseSource ?: if (sharing) "STARTING" else "STOPPING")
        if (pausedAt != 0L) put("pausedForMs", SystemClock.elapsedRealtime() - pausedAt)
      }
      put("screenReady", HaiProScreenService.available())
      put("frontWindow", HaiProScreenService.front().name)
      put("completedActions", state?.effects ?: 0)
      put("marks", host?.controller?.visibleMarkCount ?: 0)
      put("micSignal", host?.controller?.micSignal == true)
      put("phase", when {
        !running.value -> "IDLE"
        paused && pauseSource != null -> "PAUSED"
        else -> state?.phase?.name ?: "CONNECTING"
      })
      put("micMuted", permit() == null || state?.micMuted != false)
      val settings = settings(context).current
      // Read only: the user decides in the panel who receives the screen and the microphone.
      put("backend", settings.backend.name)
      put("qwenKeySaved", settings.qwenKeySavedAt != 0L)
      // The film stays on the phone, but it is the user who is in it.
      put("recordSession", settings.recordSession)
      put("recording", host?.controller?.recording?.value is RecordingState.Running)
      put("longPressStart", settings.longPressStart)
      put("longPressConsent", settings.longPressConsent)
      put("speech", settings.speech)
      put("speechVoice", settings.speechVoice.name)
      // Whether there is one, never the key. It can only be entered in the panel.
      put("fishKeySaved", settings.fishKeySavedAt != 0L)
      put("speechProblem", settings.fishProblem ?: JSONObject.NULL)
    }
  }

  /** Never accepts session credentials, screen data, prompts or input commands over IPC. */
  fun call(context: Context, method: String, args: JSONObject): JSONObject {
    when (method) {
      "assistant/taku-live-get" -> Unit
      "assistant/taku-live-configure" -> configure(context, TakuLiveOptions.parse(args))
      "assistant/taku-live-open" -> open(context)?.let { throw AssistantException(it, "Cannot open realtime controls") }
      "assistant/taku-live-stop", "assistant/taku-live-set-mic" -> {
        val controller = TakuLiveHost.current?.controller
        val expected = args.opt("sessionId") as? String
        if (expected.isNullOrBlank()) throw AssistantException("INVALID_ARGUMENT", "sessionId required")
        if (expected != id || controller == null || !controller.isSessionActive())
          throw AssistantException("SESSION_CHANGED", "Realtime operation no longer current")
        if (method == "assistant/taku-live-stop") stop() else {
          val muted = args.opt("muted") as? Boolean ?: throw AssistantException("INVALID_ARGUMENT", "muted required")
          if (!muted && !ScreenState.usable(context)) throw AssistantException("DEVICE_LOCKED", "Unlock the phone first")
          if (!muted && !controller.wantsMicrophone()) throw AssistantException("VOICE_UNAVAILABLE", "Mic unavailable in this session")
          if (controller.sessionState.value.micMuted != muted) controller.toggleMute()
        }
      }
      else -> throw AssistantException("UNKNOWN_METHOD", "Unknown realtime control")
    }
    return snapshot(context)
  }
}
