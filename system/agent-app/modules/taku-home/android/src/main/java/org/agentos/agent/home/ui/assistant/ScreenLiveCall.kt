package org.agentos.agent.home.ui.assistant

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.util.Locale

/**
 * The quick-dispatch overlay's call button: starts Live Talk and points its vision at the screen,
 * through the same Agent methods any caller uses (`assistant/live-start`, then
 * `assistant/live-set-vision` with `mode: "screen"`). Nothing else in the overlay starts a call.
 *
 * A call that cannot see the screen is not what the button promises, so when the vision step is
 * refused the call it just opened is stopped again instead of running voice-only.
 */
internal class ScreenLiveCall(private val call: (method: String, params: JSONObject) -> JSONObject) {
  sealed interface Outcome {
    data class Started(val sessionId: String?) : Outcome
    data class Failed(val code: String) : Outcome
  }

  class Refused(val code: String, message: String?) : Exception(message ?: code)

  fun start(threadId: String?): Outcome {
    val started = try {
      call("assistant/live-start", JSONObject().put("host", HOST_OVERLAY).apply { threadId?.takeIf(String::isNotBlank)?.let { put("threadId", it) } })
    } catch (refused: Refused) { return Outcome.Failed(refused.code) }
    val sessionId = started.optJSONObject("liveTalk")?.optString("sessionId")?.takeIf(String::isNotEmpty)
    return try {
      call("assistant/live-set-vision", JSONObject().put("mode", VISION_SCREEN).apply { sessionId?.let { put("sessionId", it) } })
      Outcome.Started(sessionId)
    } catch (refused: Refused) {
      try { call("assistant/live-stop", JSONObject().apply { sessionId?.let { put("sessionId", it) } }) } catch (_: Refused) {}
      Outcome.Failed(refused.code)
    }
  }

  companion object {
    const val HOST_OVERLAY = "overlay"
    const val VISION_SCREEN = "screen"
    private const val AUTHORITY = "content://org.agentos.agent.home-assistant"

    /** Calls the home assistant provider in this process. Blocking: never on the main thread. */
    fun forContext(context: Context) = ScreenLiveCall { method, params ->
      val response = context.applicationContext.contentResolver.call(Uri.parse(AUTHORITY), method, params.toString(), null)
      val envelope = JSONObject(response?.getString("result") ?: "{}")
      if (!envelope.optBoolean("ok")) throw Refused(envelope.optString("code", "UNAVAILABLE"), envelope.optString("message").ifEmpty { null })
      envelope.optJSONObject("result") ?: JSONObject()
    }

    /** A short line for the overlay when the call could not start. */
    fun failureText(code: String, zh: Boolean = Locale.getDefault().language.equals("zh", ignoreCase = true)): String = if (zh) {
      when (code) {
        "UNKNOWN_METHOD" -> "当前版本暂不支持屏幕实时通话"
        "VOICE_UNAVAILABLE" -> "尚未安装 Taku Audio 语音引擎"
        "DEVICE_LOCKED" -> "请先解锁设备再发起通话"
        "PERMISSION_DENIED" -> "应用权限中心已拒绝通话权限"
        else -> "无法发起通话（$code）"
      }
    } else {
      when (code) {
        "UNKNOWN_METHOD" -> "Screen calls aren't available on this build yet"
        "VOICE_UNAVAILABLE" -> "The Taku Audio Engine is not installed"
        "DEVICE_LOCKED" -> "Unlock the device to start a call"
        "PERMISSION_DENIED" -> "Call access denied by App Permission Center"
        else -> "Couldn't start the call ($code)"
      }
    }
  }
}
