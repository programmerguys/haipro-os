package org.agentos.agent.home.vision

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Where camera and screen frames leave this process: the Live Talk session's own Audio Engine
 * connection. Engine sessions belong to the binder that opened them, so frames cannot go over a
 * second [org.agentos.audio.AudioClient]; the session that owns the connection attaches itself
 * here and frames ride the same `audio.live.frame` call path as `audio.live.mute` / `audio.live.text`.
 *
 * Frames never cross the React Native bridge: capture → JPEG → base64 happens off the main thread,
 * and only the final `AudioClient.call` hops to main (AudioClient is a main-thread client).
 *
 * Backpressure: one frame in flight. A frame that arrives while the previous one is still waiting
 * for the main thread replaces it, so a busy main thread drops stale frames instead of queueing.
 */
object LiveFrameChannel {
  const val METHOD = "audio.live.frame"
  const val MIME = "image/jpeg"
  val SOURCES = setOf("camera", "screen")

  /** The owning session's send, e.g. `{ method, params -> send(s, method, params) }` in LiveTalk. */
  fun interface Sender {
    fun send(method: String, params: JSONObject): String?
  }

  private class Target(val sessionId: String, val sender: Sender)

  @Volatile private var target: Target? = null
  private val main by lazy { Handler(Looper.getMainLooper()) }
  private val lock = Any()
  private var pending: JSONObject? = null
  private var scheduled = false

  /** Called by the Live Talk session once the engine accepted `audio.session.open` (main thread). */
  fun attach(engineSessionId: String, sender: Sender) {
    target = Target(engineSessionId, sender)
  }

  /** Called when that engine session is released; a newer session's attachment is kept. */
  fun detach(engineSessionId: String) {
    if (target?.sessionId == engineSessionId) target = null
    synchronized(lock) { pending = null }
  }

  val attached get() = target != null

  /** The `audio.live.frame` params; [sessionId] is the engine session, not the app snapshot id. */
  fun params(sessionId: String, source: String, jpeg: ByteArray): JSONObject {
    require(source in SOURCES) { "Unknown frame source $source" }
    return JSONObject().put("sessionId", sessionId).put("source", source).put("mimeType", MIME)
      .put("data", java.util.Base64.getEncoder().encodeToString(jpeg))
  }

  /** Any thread. False when no Live Talk session is attached (the frame is dropped). */
  fun publish(source: String, jpeg: ByteArray): Boolean {
    val current = target ?: return false
    val message = params(current.sessionId, source, jpeg)
    val schedule = synchronized(lock) {
      pending = message
      if (scheduled) false else { scheduled = true; true }
    }
    if (schedule) main.post(::flush)
    return true
  }

  private fun flush() {
    val message = synchronized(lock) { scheduled = false; pending.also { pending = null } } ?: return
    val current = target ?: return
    if (current.sessionId != message.optString("sessionId")) return
    runCatching { current.sender.send(METHOD, message) }
  }
}
