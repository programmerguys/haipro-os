package org.agentos.agent.home.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/** The real selected Android assistant lives in Taku Agent, independent of the backend UI. */
class SystemAssistantService : VoiceInteractionService() {
  private var questionCardsBound = false
  private val questionCards = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
    override fun onServiceDisconnected(name: ComponentName) = Unit
    override fun onBindingDied(name: ComponentName) {
      unbindQuestionCards()
      if (active === this@SystemAssistantService) bindQuestionCards()
    }
  }

  override fun onReady() {
    super.onReady()
    active = this
    bindQuestionCards()
  }

  override fun onShutdown() {
    if (active === this) { SystemTakuLive.stop(); active = null }
    unbindQuestionCards()
    super.onShutdown()
  }

  override fun onDestroy() {
    if (active === this) { SystemTakuLive.stop(); active = null }
    unbindQuestionCards()
    super.onDestroy()
  }

  private fun bindQuestionCards() {
    if (questionCardsBound) return
    val intent = Intent().setClassName("org.agentos.assistant", "org.agentos.assistant.ConversationQuestionCardsService")
    questionCardsBound = try {
      bindService(intent, questionCards, Context.BIND_AUTO_CREATE)
    } catch (error: SecurityException) {
      android.util.Log.w("SystemAssistantService", "Question cards service is unavailable", error)
      false
    }
  }

  private fun unbindQuestionCards() {
    if (!questionCardsBound) return
    questionCardsBound = false
    unbindService(questionCards)
  }

  companion object {
    @Volatile private var active: SystemAssistantService? = null

    fun requestCapture(token: String, manual: Boolean) {
      if (!token.matches(Regex("[a-f0-9-]{36}"))) throw AssistantException("INVALID_ARGUMENT", "invalid capture token")
      val service = active ?: throw AssistantException("UNAVAILABLE", "system assistant is not ready")
      service.showSession(Bundle().apply {
        putString("jevTestToken", token)
        putBoolean("manualScreen", manual)
      }, VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
    }
  }
}

class SystemAssistantSessionService : VoiceInteractionSessionService() {
  override fun onNewSession(args: Bundle?): VoiceInteractionSession = SystemAssistantSession(this)
}

/** Android requires this metadata; actual microphone/ASR ownership stays in Audio Engine. */
class SystemRecognitionService : RecognitionService() {
  override fun onStartListening(intent: Intent?, callback: Callback) { runCatching { callback.error(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) } }
  override fun onStopListening(callback: Callback) {}
  override fun onCancel(callback: Callback) {}
}

/** Shared by Android system entry and the device-local Agent API. */
object SystemAssistantEntry {
  const val ACTION_VOICE_ASSIST = "android.intent.action.VOICE_ASSIST"
  const val EXTRA_OPEN = "org.agentos.agent.extra.OPEN_ASSISTANT"
  const val HOME = "org.agentos.agent.home.HomeActivity"
  const val SERVICE = "org.agentos.agent.home.assistant.SystemAssistantService"
  const val TRIGGER = "org.agentos.assistant.extra.TRIGGER" // Existing gesture protocol stays compatible.
  const val GESTURE_ID = "org.agentos.assistant.extra.GESTURE_ID"

  fun home(context: Context): Intent = Intent(Intent.ACTION_MAIN)
    .addCategory(Intent.CATEGORY_HOME).setClassName(context.packageName, HOME)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

  /**
   * Where a system invocation lands. Navigation-handle gestures carry [TRIGGER]; anything else
   * (long-press power, `invocation_type` 6, `cmd voiceinteraction show`) is a hardware entry that
   * opens the text overlay over the current app instead of sending the user to Home. Push-to-talk
   * flags are deliberately not mapped to a hold: nothing would ever release that hold.
   *
   * A hardware entry is a quick dispatch ([quickDispatch]): the text overlay opens with the
   * invocation screenshot attached, a message collapses it right away, and Live Talk never starts
   * on its own (it costs Live API quota); only the overlay's call button starts it, looking at
   * the screen ([org.agentos.agent.home.ui.assistant.ScreenLiveCall]).
   */
  enum class Route(val mode: String, val navGesture: Boolean, val quickDispatch: Boolean = false) {
    NavHold("voice", true), NavDoubleTap("text", true), Hardware("text", false, quickDispatch = true)
  }

  /** Intent extra: the overlay is a [Route.quickDispatch] entry. */
  const val EXTRA_QUICK_DISPATCH = "org.agentos.agent.extra.QUICK_DISPATCH"

  /** `AssistUtils.INVOCATION_TYPE_KEY`: the system's own record of what invoked the assistant. */
  const val INVOCATION_TYPE = "invocation_type"
  /** `AssistUtils.INVOCATION_TYPE_PHYSICAL_BUTTON` (a dedicated assistant key). */
  const val PHYSICAL_BUTTON = 5
  /** `AssistUtils.INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS`. */
  const val POWER_BUTTON_LONG_PRESS = 6
  /** How long before the invocation a side-key press may have started and still be its press (FM-2's window). */
  const val SIDE_KEY_WINDOW_MS = org.agentos.agent.home.fusion.ask.SideKeyHold.PRESS_WINDOW_MS

  /**
   * The first message after a long press of the side (power) key carries that moment's screenshot. A physical
   * press grants it: the system's power-button or assistant-key invocation type, or (when the system does not pass
   * one, as some builds do not) the side key's own press read by the broker (FM-2's `sidekey` feed) within
   * [SIDE_KEY_WINDOW_MS]. `cmd voiceinteraction show`, Agent and other launches also open the [Route.Hardware]
   * overlay but carry no screenshot by themselves: no key was pressed.
   */
  fun autoScreenshotFor(args: android.os.Bundle?, sideKeyDownAt: Long? = null, nowWall: Long = System.currentTimeMillis()): Boolean =
    autoScreenshot(args?.getString(TRIGGER), args?.getInt(INVOCATION_TYPE, -1) ?: -1, sideKeyDownAt, nowWall)

  fun autoScreenshot(trigger: String?, invocationType: Int, sideKeyDownAt: Long? = null, nowWall: Long = 0): Boolean =
    trigger.isNullOrEmpty() && (invocationType == POWER_BUTTON_LONG_PRESS || invocationType == PHYSICAL_BUTTON ||
      sideKeyPressed(sideKeyDownAt, nowWall))

  /** A side-key press that went down at [downAt] (wall clock) belongs to an invocation at [nowWall]. */
  fun sideKeyPressed(downAt: Long?, nowWall: Long): Boolean =
    downAt != null && downAt > 0 && nowWall - downAt in 0..SIDE_KEY_WINDOW_MS

  fun routeFor(trigger: String?): Route = when (trigger) {
    "nav_handle_long_press" -> Route.NavHold
    "nav_handle_double_tap" -> Route.NavDoubleTap
    else -> Route.Hardware
  }

  fun launch(context: Context, args: Bundle?): Intent {
    val route = routeFor(args?.getString(TRIGGER))
    return Intent(context, AssistantOverlayActivity::class.java)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      .putExtra("mode", route.mode)
      .putExtra(EXTRA_QUICK_DISPATCH, route.quickDispatch)
      .apply { if (route.navGesture) putExtra("gestureId", args?.getString(GESTURE_ID).orEmpty()) }
  }
}
