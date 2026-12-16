package org.agentos.agent.home.assistant

import io.github.colonelpanic8.freefall.data.SpeechVoice
import io.github.colonelpanic8.freefall.service.FreefallService
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.json.JSONObject

/** What a long press of the power button does while the user lets it start Taku Live. Pure: every fact is passed in. */
internal object TakuLiveLongPress {
  enum class Action {
    /** Not this feature's press: the assistant opens as it always did. */
    ASSISTANT,
    START,
    PANEL,
    BUSY,
  }

  /** The first thing a session still needs, with what the panel says when its own cards do not cover it. */
  enum class Missing(val notice: String? = null) {
    SIGN_IN,
    SCREEN_SERVICE,
    LIVE_VOICE("长按电源键直接开始需要麦克风。请先在设置里打开「麦克风」。"),
    MICROPHONE("尚未允许使用麦克风。点一下圆形按钮，然后允许录音。"),
    NOTIFICATIONS(FreefallService.NOTIFICATION_REQUIRED),
  }

  fun missing(signedIn: Boolean, screenService: Boolean, liveVoice: Boolean, microphone: Boolean, notifications: Boolean): Missing? = when {
    !signedIn -> Missing.SIGN_IN
    !screenService -> Missing.SCREEN_SERVICE
    !liveVoice -> Missing.LIVE_VOICE
    !microphone -> Missing.MICROPHONE
    !notifications -> Missing.NOTIFICATIONS
    else -> null
  }

  /** [voiceBusy] and [missing] are asked only for a press that may start, so the switch costs nothing while off. */
  fun action(enabled: Boolean, physical: Boolean, usable: Boolean, voiceBusy: () -> Boolean, missing: () -> Missing?): Action = when {
    !enabled || !physical || !usable -> Action.ASSISTANT
    voiceBusy() -> Action.BUSY
    missing() != null -> Action.PANEL
    else -> Action.START
  }

  /**
   * Whether a hand held the power button for this invocation. This opens the microphone, so it is stricter than
   * [SystemAssistantEntry.autoScreenshot]. Type 5 does not count: Android reports the on-screen Home button with it.
   * Without a type, a press in the side key's feed has to be a long one that is still down or just ended. A tap that
   * woke the phone must not vouch for a `cmd voiceinteraction show` a moment later.
   */
  fun physical(trigger: String?, invocationType: Int, key: FusionSnapshot.SideKey?, nowWall: Long): Boolean {
    if (!trigger.isNullOrEmpty()) return false
    if (invocationType > 0) return invocationType == SystemAssistantEntry.POWER_BUTTON_LONG_PRESS
    if (key == null || !SystemAssistantEntry.sideKeyPressed(key.downAt, nowWall)) return false
    val until = if (key.down) nowWall else key.upAt
    return until - key.downAt >= SHORTEST_HOLD_MS && nowWall - until in 0..RELEASED_MS
  }

  private const val SHORTEST_HOLD_MS = 250L
  /** Covers starting this service after the key was let go. */
  private const val RELEASED_MS = 1_000L
}

/** `assistant/taku-live-configure`. All of it is checked before any of it is written. */
internal data class TakuLiveOptions(val longPressStart: Boolean?, val speech: Boolean?, val speechVoice: SpeechVoice? = null) {
  companion object {
    private const val LONG_PRESS_START = "longPressStart"
    private const val SPEECH = "speech"
    private const val SPEECH_VOICE = "speechVoice"
    private val KNOWN = setOf(LONG_PRESS_START, SPEECH, SPEECH_VOICE, "content")

    fun parse(args: JSONObject): TakuLiveOptions {
      val unknown = args.keys().asSequence().filter { it !in KNOWN }.toList()
      if (unknown.isNotEmpty()) throw AssistantException("INVALID_ARGUMENT", "Unknown setting ${unknown.first()}")
      val options = TakuLiveOptions(args.flag(LONG_PRESS_START), args.flag(SPEECH), args.voice())
      if (options == TakuLiveOptions(null, null))
        throw AssistantException("INVALID_ARGUMENT", "longPressStart, speech or speechVoice required")
      return options
    }

    private fun JSONObject.flag(key: String): Boolean? = if (!has(key)) null else opt(key) as? Boolean
      ?: throw AssistantException("INVALID_ARGUMENT", "$key must be a boolean")

    private fun JSONObject.voice(): SpeechVoice? = if (!has(SPEECH_VOICE)) null else SpeechVoice.named(opt(SPEECH_VOICE) as? String)
      ?: throw AssistantException("INVALID_ARGUMENT", "$SPEECH_VOICE must be one of ${SpeechVoice.entries.joinToString()}")
  }
}
