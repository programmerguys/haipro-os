package org.agentos.agent.home.assistant

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.audio.AudioClient
import org.agentos.agent.home.vision.LiveFrameChannel
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LiveCaption(val id: String, val text: String, val final: Boolean) {
  fun json(idKey: String) = JSONObject().put(idKey, id).put("text", text).put("final", final)
}

internal data class LiveTaskView(val requestId: String?, val taskId: String?, val turnId: String?, val state: String, val version: Long, val error: String? = null) {
  fun json() = JSONObject().put("requestId", requestId ?: JSONObject.NULL).put("taskId", taskId ?: JSONObject.NULL)
    .put("turnId", turnId ?: JSONObject.NULL).put("state", state).put("version", version).put("error", error ?: JSONObject.NULL)
}

internal data class LiveTalkSnapshot(
  val sessionId: String,
  val threadId: String?,
  val provider: String? = null,
  val sequence: Long = 0,
  val generation: Long = 0,
  val lifecycle: String = "connecting",
  val muted: Boolean = false,
  val capturing: Boolean = false,
  val speech: Boolean = false,
  val playback: String = "stopped",
  val responseId: String? = null,
  val input: LiveCaption? = null,
  val output: LiveCaption? = null,
  val levels: List<Float> = emptyList(),
  val task: LiveTaskView? = null,
  val error: String? = null,
  /** The provider's own words for [error] (WebSocket close code and reason, HTTP status, network cause); never a key. */
  val errorDetail: String? = null,
  /** The setup target whose page fixes [error] (`fal` for fal key, `gemini` for Gemini Live key in Taku Audio), else null. */
  val setup: String? = null,
  /** What the owner shares with the provider: `off`, `camera` or `screen` (Gemini Live only). */
  val vision: String = "off",
  /** Camera side while [vision] is `camera`: `front` or `back`. */
  val facing: String? = null,
  /** Background tasks handed off during this call (dispatch tools), newest last. */
  val dispatched: List<LiveDispatchView> = emptyList(),
) {
  val open get() = lifecycle != "closed"
  val disclosure get() = when (provider.takeIf { lifecycle == "connecting" || lifecycle == "active" }) {
    "fal-grok" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to Grok Voice via fal."
    "gemini-live" -> "Live Talk sends microphone audio, camera or screen frames you share, conversation context, your Taku memory and projects, and task details for spoken replies to Google Gemini Live."
    else -> LiveTalk.DISCLOSURE
  }

  fun json() = JSONObject().put("sessionId", sessionId).put("threadId", threadId ?: JSONObject.NULL)
    .put("sequence", sequence).put("generation", generation).put("lifecycle", lifecycle)
    .put("provider", provider ?: JSONObject.NULL).put("muted", muted).put("capturing", capturing).put("speech", speech)
    .put("playback", JSONObject().put("state", playback).put("responseId", responseId ?: JSONObject.NULL))
    .put("input", input?.json("itemId") ?: JSONObject.NULL)
    .put("output", output?.json("responseId")?.put("source", "generated") ?: JSONObject.NULL)
    .put("levels", JSONArray(levels)).put("task", task?.json() ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)
    .put("errorDetail", errorDetail ?: JSONObject.NULL)
    .put("setup", setup ?: JSONObject.NULL)
    .put("vision", JSONObject().put("mode", vision).put("facing", facing ?: JSONObject.NULL))
    .put("dispatched", JSONArray(dispatched.map(LiveDispatchView::json)))
}

internal data class LiveDispatchView(val callId: String, val tool: String, val label: String, val state: String, val taskId: String?, val code: String?) {
  fun json() = JSONObject().put("callId", callId).put("tool", tool).put("label", label).put("state", state)
    .put("taskId", taskId ?: JSONObject.NULL).put("code", code ?: JSONObject.NULL)
}

internal class LiveTalk(
  private val context: Context,
  private val scope: CoroutineScope,
  private val delivery: LiveTalkDelivery,
  private val publish: (LiveTalkSnapshot) -> Unit,
  private val recoverHandoff: (String) -> Unit,
) {
  private class Permit {
    @Volatile var valid = true
  }

  private data class Command(val callId: String, val action: String, val inputs: List<LiveInput>, val version: Long, val permit: Permit)
  private class Task(val request: LiveRequest) {
    var receipt: LiveReceipt? = null
    var turnId: String? = null
    var state = "submitting"
    var terminal = false
    var replacementRequested = false
    var cancellationVersion: Long? = null
    var result: String? = null
    var announcedState: String? = null
  }
  private data class Announcement(val offerId: String, val ipcId: String, val task: Task, val outcome: String)

  private class Session(threadId: String?, var handoff: Boolean) {
    var view = LiveTalkSnapshot(UUID.randomUUID().toString(), threadId)
    val startedAt = System.currentTimeMillis()
    /** Personal context from [LiveMemoryBridge.prepare], read once per session and reused on reconnects. */
    var preparing: Deferred<LiveMemoryBridge.Prepared?>? = null
    var prepared: LiveMemoryBridge.Prepared? = null
    /** The call's own words for the write-back (bounded), separate from the provider history. */
    val transcript = ArrayList<Pair<String, String>>()
    val dispatched = ArrayList<LiveMemoryBridge.Dispatch>()
    val dispatching = ArrayList<Job>()
    var lastFrameAt = 0L
    var client: AudioClient? = null
    var engineId: String? = null
    var openId: String? = null
    var openMuted = false
    var muteId: String? = null
    var engineSequence = 0L
    var connected = false
    var permit = Permit()
    var version = 0L
    var handoffText: String? = null
    var handoffTextId: String? = null
    var task: Task? = null
    var command: Command? = null
    var work: Job? = null
    var connecting: Job? = null
    var input: LiveInput? = null
    var afterInput = ""
    var announcement: Announcement? = null
    var awaitingResponse = false
    /** Bumped on every provider event; a quiet gap after speech means no reply is coming. */
    var activity = 0L
    var responseWatch: Job? = null
    val seenInputs = HashSet<String>()
    val calls = HashSet<String>()
    val history = ArrayDeque<Pair<String, String>>()
  }

  private var session: Session? = null
  private var sequence = 0L
  private val bridge = LiveMemoryBridge(context, delivery.gateway)

  init { current = this }
  val snapshot get() = session?.view
  val handingOff get() = session?.handoff == true

  fun begin(threadId: String?, handoff: Boolean = false) {
    val prior = session
    if (!handoff && prior != null && prior.view.open && prior.view.threadId == threadId) {
      if (prior.view.lifecycle !in setOf("disconnected", "failed")) return
      if (prior.handoff) return
      update(prior) { it.copy(lifecycle = "connecting", provider = null, error = null, errorDetail = null, setup = null) }
      return
    }
    close()
    val next = Session(threadId, handoff)
    session = next
    next.preparing = scope.async(Dispatchers.IO) { cachedContext() }
    update(next) { it }
  }

  /** The personal context, shared across calls for a minute so a quick redial does not reread it. */
  private fun cachedContext(): LiveMemoryBridge.Prepared? {
    val now = System.currentTimeMillis()
    cache?.takeIf { now - it.at in 0..CONTEXT_TTL_MS }?.let { return it }
    return runCatching { bridge.prepare() }.getOrNull()?.also { cache = it }
  }

  fun bindHandoff(threadId: String) {
    val s = session?.takeIf { it.view.lifecycle == "connecting" && it.view.generation == 0L } ?: return
    check(s.view.threadId == null || s.view.threadId == threadId)
    update(s) { it.copy(threadId = threadId) }
  }

  fun finishHandoff(text: String?) {
    val s = session?.takeIf { it.handoff } ?: return
    s.handoff = false
    s.handoffText = text?.takeIf(String::isNotBlank)
  }

  fun connect(sessionId: String) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.lifecycle == "connecting" && !it.handoff && it.client == null } ?: return
    val generation = s.view.generation + 1
    update(s) { it.copy(generation = generation, error = null, errorDetail = null, setup = null) }
    s.engineSequence = 0
    lateinit var client: AudioClient
    client = AudioClient(context, object : AudioClient.Listener {
      override fun connected() {
        if (s.client !== client) return
        scope.launch {
          // The personal context is worth a short wait, never a stuck call: open without it after the budget.
          if (s.prepared == null) s.prepared = withTimeoutOrNull(PREPARE_WAIT_MS) { s.preparing?.await() }
          if (s.client !== client) return@launch
          val history = JSONArray(s.history.map { (role, text) -> JSONObject().put("role", role).put("text", text) })
          s.openMuted = s.view.muted
          val open = JSONObject().put("purpose", "LIVE_TALK")
            .put("requestKey", UUID.randomUUID().toString()).put("muted", s.view.muted).put("history", history)
          s.prepared?.instructions?.takeIf(String::isNotBlank)?.let { open.put("instructions", it.take(LiveMemoryBridge.MAX_INSTRUCTIONS)) }
          s.openId = send(s, "audio.session.open", open)
        }
      }

      override fun event(event: String) {
        if (s.client !== client) return
        try {
          receive(s, JSONObject(event))
        } catch (_: Exception) {
          disconnect(s, "PROVIDER_PROTOCOL_ERROR")
        }
      }

      override fun failed(message: String) {
        if (s.client === client) disconnect(s, "ENGINE_UNAVAILABLE", message)
      }
    })
    s.client = client
    s.connecting = scope.launch {
      delay(30_000)
      if (s.client === client && !s.connected) disconnect(s, "CONNECT_TIMEOUT")
    }
    try {
      client.connect()
    } catch (_: Exception) {
      disconnect(s, "ENGINE_UNAVAILABLE")
    }
    s.view.threadId?.let { thread ->
      if (s.task == null) scope.launch {
        val pending = try { delivery.reconcileArchived(thread, s.view.sessionId) } catch (_: GatewayException) { null }
        if (pending != null && session === s && s.view.open && s.task == null && s.command == null) {
          val task = LiveTaskView(pending.requestId, null, null, "deliveryUnknown", s.version)
          update(s) { it.copy(task = task) }
        }
      }
    }
    ensureWork(s)
  }

  fun close() {
    val s = session?.takeIf { it.view.open } ?: return
    release(s)
    s.handoff = false
    s.handoffText = null
    update(s) { it.copy(lifecycle = "closed", capturing = false, speech = false, playback = "stopped", input = null,
      output = null, responseId = null, levels = emptyList(), error = null, errorDetail = null, setup = null, vision = "off", facing = null) }
    writeBack(s)
  }

  /**
   * After the call, Single Chat (the Personal Agent) receives the transcript and every dispatched task ID, once
   * the in-flight hand-offs have their receipts. A call in which the owner said nothing leaves no message.
   */
  private fun writeBack(s: Session) {
    if (s.transcript.none { it.first == "user" }) return
    val endedAt = System.currentTimeMillis()
    val provider = s.view.provider
    val jobs = s.dispatching.toList()
    scope.launch {
      jobs.forEach { job -> withTimeoutOrNull(DISPATCH_WAIT_MS) { job.join() } }
      val notes = LiveMemoryBridge.callNotes(provider, s.startedAt, endedAt, s.transcript.toList(), s.dispatched.toList())
      withContext(Dispatchers.IO) { runCatching { bridge.writeBack(notes, s.prepared?.mainThreadId) } }
    }
  }

  /**
   * What the owner shares with the provider. The UI that owns the camera or the screen capture reads this from the
   * snapshot and sends frames through [sendFrame]; switching it off stops accepting frames at once.
   */
  fun setVision(sessionId: String, mode: String, facing: String?) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.open }
      ?: throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
    if (mode !in VISION_MODES) throw AssistantException("INVALID_ARGUMENT", "mode must be off, camera or screen")
    if (facing != null && (mode != "camera" || facing !in FACINGS)) throw AssistantException("INVALID_ARGUMENT", "facing must be front or back, for the camera only")
    if (mode != "off" && s.view.provider != null && s.view.provider != GEMINI_LIVE)
      throw AssistantException("VISION_UNSUPPORTED", "Camera and screen sharing need Gemini Live")
    s.lastFrameAt = 0L
    update(s) { it.copy(vision = mode, facing = if (mode == "camera") facing ?: it.facing ?: "back" else null) }
  }

  /**
   * Forwards one base64 JPEG to the engine (`audio.live.frame`). Frames are dropped, not queued, while vision is off,
   * for another source, before the provider is connected, while muted, or faster than about one per second.
   */
  fun sendFrame(sessionId: String, source: String, data: String): Boolean {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.open }
      ?: throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
    if (source !in FRAME_SOURCES) throw AssistantException("INVALID_ARGUMENT", "source must be camera or screen")
    if (data.isEmpty() || data.length > MAX_FRAME_BASE64) throw AssistantException("INVALID_ARGUMENT", "data must be a base64 JPEG of at most 256 KB")
    val engine = s.engineId ?: return false
    return forwardFrame(s, engine, JSONObject().put("sessionId", engine).put("source", source)
      .put("mimeType", "image/jpeg").put("data", data))
  }

  /**
   * Native camera/screen capture (vision/LiveVision) publishes frames on [LiveFrameChannel]; they ride this
   * session's own engine connection, because engine sessions belong to the binder that opened them.
   */
  private fun attachFrames(s: Session, engine: String) {
    LiveFrameChannel.attach(engine) { method, params ->
      if (method != LiveFrameChannel.METHOD || session !== s || s.engineId != engine || !s.view.open) return@attach null
      val data = params.optString("data")
      if (params.optString("source") !in FRAME_SOURCES || data.isEmpty() || data.length > MAX_FRAME_BASE64) return@attach null
      if (forwardFrame(s, engine, params)) "sent" else null
    }
  }

  /** The one gate both frame paths pass: vision on for this source, connected, unmuted, Gemini Live, ~1 fps. */
  private fun forwardFrame(s: Session, engine: String, params: JSONObject): Boolean {
    val source = params.optString("source")
    if (s.view.vision != source || !s.connected || s.view.muted || s.view.provider != GEMINI_LIVE) return false
    val now = SystemClock.elapsedRealtime()
    if (s.lastFrameAt != 0L && now - s.lastFrameAt < FRAME_INTERVAL_MS) return false
    s.lastFrameAt = now
    // A refused frame (size, rate) never ends the call: no response handler, no disconnect on failure.
    return try {
      s.client?.call(LiveFrameChannel.METHOD, params.put("sessionId", engine)) != null
    } catch (_: Exception) { false }
  }

  fun failHandoff(code: String) {
    session?.let { disconnect(it, code) }
  }

  fun setMuted(muted: Boolean) {
    val s = session ?: return
    if (s.view.muted == muted) return
    revokeInput(s)
    s.connected = false
    s.handoffText = null
    s.handoffTextId = null
    update(s) { it.copy(muted = muted, capturing = false, speech = false,
      lifecycle = if (!muted && s.engineId != null) "connecting" else it.lifecycle,
      generation = if (!muted && s.engineId != null) it.generation + 1 else it.generation,
      playback = if (it.playback == "speaking") "interrupted" else it.playback, input = null, levels = emptyList()) }
    s.engineId?.let { id ->
      s.openMuted = muted
      s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", id).put("muted", muted))
    }
  }

  private fun update(s: Session, change: (LiveTalkSnapshot) -> LiveTalkSnapshot) {
    val next = change(s.view)
    s.view = next.copy(sequence = ++sequence)
    publish(s.view)
  }

  private fun release(s: Session) {
    revokeInput(s)
    s.connected = false
    s.connecting?.cancel()
    val client = s.client
    s.client = null
    s.engineId?.let { id ->
      LiveFrameChannel.detach(id)
      runCatching { client?.cancel(id) }
    }
    runCatching { client?.close() }
    s.engineId = null
    s.openId = null
    s.muteId = null
    s.afterInput = ""
    s.announcement = null
  }

  private fun revokeInput(s: Session) {
    s.permit.valid = false
    s.permit = Permit()
    s.input = null
    s.awaitingResponse = false
    s.responseWatch?.cancel()
    s.responseWatch = null
    s.command?.permit?.valid = false
    s.command = null
  }

  private fun disconnect(s: Session, code: String, detail: String? = null) {
    if (session !== s || !s.view.open) return
    release(s)
    s.handoff = false
    val text = s.handoffText
    s.handoffText = null
    s.handoffTextId = null
    if (text != null) recoverHandoff(text)
    val provider = s.view.provider
    update(s) { it.copy(lifecycle = if (code in CONNECTION_ERRORS) "disconnected" else "failed", error = code,
      errorDetail = detail?.trim()?.take(MAX_ERROR_DETAIL)?.takeIf(String::isNotEmpty),
      setup = provider?.let { accepted -> LiveTalkSetup.service(code, accepted, null) }, vision = "off", facing = null,
      capturing = false, speech = false, playback = if (it.playback == "speaking") "interrupted" else it.playback,
      input = it.input?.takeIf(LiveCaption::final), levels = emptyList()) }
    if (provider == null && LiveTalkSetup.missingKey(code)) resolveSetup(s, code)
  }

  /**
   * The engine refused the open request before naming a provider, so a missing key may be fal's or
   * Gemini's: ask Taku Audio which one, and offer the corresponding setup target. The answer
   * applies to this exact failure; a reconnect or close in the meantime discards it.
   */
  private fun resolveSetup(s: Session, code: String) {
    val generation = s.view.generation
    scope.launch {
      val settings = withContext(Dispatchers.IO) { LiveTalkSetup.readAudioSettings(context) }
      val service = LiveTalkSetup.service(code, null, settings) ?: return@launch
      val same = session === s && s.view.open && s.view.generation == generation && s.view.error == code
      if (same) update(s) { it.copy(setup = service) }
    }
  }

  private fun send(s: Session, method: String, args: JSONObject): String? = try {
    s.client?.call(method, args)
  } catch (_: Exception) {
    disconnect(s, "ENGINE_UNAVAILABLE")
    null
  }

  private fun receive(s: Session, message: JSONObject) {
    if (message.optString("type") == "response") {
      val id = message.getString("id")
      val ok = message.optBoolean("ok")
      val code = message.optJSONObject("error")?.optString("code").orEmpty().ifBlank { "ENGINE_UNAVAILABLE" }
      when (id) {
        s.openId -> {
          if (!ok) return disconnect(s, code, message.optJSONObject("error")?.optString("message"))
          val result = message.getJSONObject("result")
          val engine = result.getString("sessionId")
          if (s.engineId != null && s.engineId != engine) return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          s.engineId = engine
          attachFrames(s, engine)
          val provider = (result.opt("profileId") as? String)?.takeIf(String::isNotBlank)
            ?: return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          update(s) { it.copy(provider = provider) }
          syncInitialMute(s, engine)
        }
        s.muteId -> if (!ok) disconnect(s, code)
        s.handoffTextId -> {
          if (!ok) return disconnect(s, code)
          s.handoffText = null
          s.handoffTextId = null
        }
        s.announcement?.ipcId -> if (!ok) s.announcement = null
      }
      return
    }
    val data = message.optJSONObject("data") ?: return
    val engine = data.optString("sessionId")
    if (engine.isBlank() || s.engineId != null && s.engineId != engine) return
    if (s.engineId == null) attachFrames(s, engine)
    s.engineId = engine
    syncInitialMute(s, engine)
    val seq = data.optLong("sequence")
    if (seq > 0L && seq <= s.engineSequence) return
    if (seq > 0L) s.engineSequence = seq
    when (data.optString("kind", data.optString("type"))) {
      "Running" -> if (s.view.muted) {
        s.connecting?.cancel()
        update(s) { it.copy(lifecycle = "active", capturing = false) }
      }
      "Closed" -> disconnect(s, data.optString("reason").ifBlank { "ENGINE_UNAVAILABLE" }, data.optString("detail"))
      "Level" -> if (s.view.capturing) {
        val level = data.optDouble("level", Double.NaN)
        if (level.isFinite()) update(s) { it.copy(levels = (it.levels + level.coerceIn(0.0, 1.0).toFloat()).takeLast(VoiceState.LEVEL_HISTORY)) }
      }
      "Live" -> liveEvent(s, data.getJSONObject("live"))
    }
  }

  private fun syncInitialMute(s: Session, engine: String) {
    if (s.openMuted == s.view.muted) return
    s.openMuted = s.view.muted
    s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", engine).put("muted", s.openMuted))
  }

  private fun liveEvent(s: Session, value: JSONObject) {
    val kind = value.getString("kind")
    if (kind == "TaskResult") {
      val offer = s.announcement?.takeIf { it.offerId == value.getString("offerId") } ?: return
      s.announcement = null
      if (value.getBoolean("sent")) offer.task.announcedState = offer.outcome
      return
    }
    if (kind == "Mic") {
      val muted = value.getBoolean("muted")
      if (muted == s.view.muted) {
        s.connected = !muted
        s.connecting?.cancel()
        update(s) { it.copy(lifecycle = "active", capturing = !muted) }
        if (!muted) {
          s.afterInput = ""
          s.announcement = null
          s.handoffText?.takeIf { s.handoffTextId == null }?.let { text ->
            s.handoffTextId = send(s, "audio.live.text", JSONObject().put("sessionId", s.engineId).put("text", text))
          }
          maybeAnnounce(s)
          ensureWork(s)
        }
      }
      return
    }
    if (s.view.muted || !s.connected) return
    s.activity++
    when (kind) {
      "Speech" -> {
        val active = value.getBoolean("active")
        if (active) {
          s.input = null
          s.awaitingResponse = true
        }
        update(s) { it.copy(speech = active) }
      }
      "Input" -> {
        val caption = LiveCaption(value.getString("itemId"), value.getString("text"), value.getBoolean("final"))
        val key = "${s.view.generation}:${caption.id}"
        if (key in s.seenInputs) return
        s.awaitingResponse = true
        update(s) { it.copy(input = caption) }
        if (caption.final && caption.text.isNotBlank()) {
          s.afterInput = caption.id
          s.seenInputs.add(key)
          s.input = LiveInput(key, caption.text)
          remember(s, "user", caption.text)
          note(s, "user", caption.text)
        }
      }
      "Output" -> {
        val caption = LiveCaption(value.getString("responseId"), value.getString("text"), value.getBoolean("final"))
        update(s) { it.copy(output = caption) }
      }
      "Playback" -> {
        val id = value.getString("responseId")
        val state = value.getString("state")
        update(s) { it.copy(responseId = id, playback = state) }
        if (state == "stopped") {
          s.view.output?.takeIf { it.id == id && it.final }?.let { remember(s, "model", it.text); note(s, "model", it.text) }
          if (!s.view.speech && s.view.output?.id == id) {
            s.input = null
            s.awaitingResponse = false
            maybeAnnounce(s)
          }
        }
      }
      "ResponseDone" -> {
        if (!s.view.speech && value.getString("itemId") == s.view.input?.id) {
          s.input = null
          s.awaitingResponse = false
        }
        maybeAnnounce(s)
      }
      "Tool" -> tool(s, value)
    }
    watchResponse(s)
  }

  /**
   * The provider stays silent for noise and may never answer a turn, so no Playback or
   * ResponseDone arrives. Once speech has ended and no provider event follows for a grace
   * period, stop waiting so held submits, corrections and task announcements can proceed.
   */
  private fun watchResponse(s: Session) {
    s.responseWatch?.cancel()
    s.responseWatch = null
    if (!s.awaitingResponse || s.view.speech || s.view.playback == "speaking") return
    val mark = s.activity
    s.responseWatch = scope.launch {
      delay(RESPONSE_GRACE_MS)
      if (session !== s || !s.view.open || !s.connected || s.activity != mark || !s.awaitingResponse ||
        s.view.speech || s.view.playback == "speaking") return@launch
      s.responseWatch = null
      s.awaitingResponse = false
      maybeAnnounce(s)
      ensureWork(s)
    }
  }

  private fun remember(s: Session, role: String, text: String) {
    if (text.isBlank() || text.length > 12_000) return
    s.history.addLast(role to text)
    while (s.history.size > 24 || s.history.sumOf { it.second.length } > 12_000) s.history.removeFirst()
  }

  private fun note(s: Session, role: String, text: String) {
    if (text.isBlank()) return
    s.transcript += role to text.take(2_000)
    while (s.transcript.size > MAX_TRANSCRIPT) s.transcript.removeAt(0)
  }

  /**
   * A NON_BLOCKING hand-off (`dispatch_task`, `dispatch_project`, `delegate_to_mac`): published to Single Chat or the
   * project's conversation off the main thread, answered with the real receipt. Only after the owner actually spoke
   * in this call, and a few per call, so a provider loop or restored history cannot flood the Personal Agent.
   */
  private fun dispatch(s: Session, call: String, tool: String, value: JSONObject) {
    val arguments = runCatching { JSONObject(value.optString("arguments", "{}")) }.getOrNull()
      ?: return toolReply(s, call, "notSent", "Invalid task arguments.")
    when {
      s.afterInput.isBlank() -> return toolReply(s, call, "notSent", "No confirmed user request in this call.")
      s.dispatched.size + s.dispatching.count { it.isActive } >= MAX_DISPATCHES ->
        return toolReply(s, call, "notSent", "Too many tasks in one call. Ask the user to continue in Single Chat.")
    }
    val generation = s.view.generation
    val job = scope.launch {
      val result = withContext(Dispatchers.IO) {
        runCatching { bridge.dispatch(call, tool, arguments, s.prepared) }.getOrElse {
          LiveMemoryBridge.Dispatch(call, tool, "the Personal Agent", null, "", "notSent", code = "GATEWAY_UNAVAILABLE")
        }
      }
      s.dispatched += result
      if (session === s && s.view.open) {
        update(s) { it.copy(dispatched = s.dispatched.map { d -> LiveDispatchView(d.callId, d.tool, d.label, d.state, d.taskId, d.code) }) }
        if (s.view.generation == generation) toolReply(s, call, result.toolResult())
      }
    }
    s.dispatching += job
    job.invokeOnCompletion { scope.launch { s.dispatching.remove(job) } }
  }

  private fun tool(s: Session, value: JSONObject) {
    val call = value.getString("callId")
    if (call.isBlank() || !s.calls.add("${s.view.generation}:$call")) return
    val name = value.optString("name", "taku_agent")
    if (name in LiveMemoryBridge.DISPATCH_TOOLS) return dispatch(s, call, name, value)
    if (name != "taku_agent") return toolReply(s, call, "notSent", "Unsupported tool.")
    val item = value.getString("itemId")
    val input = s.input?.takeIf { it.itemId == "${s.view.generation}:$item" }
    if (input != null) s.input = null
    val action = value.getString("action")
    val owned = s.task
    val prior = s.command
    when {
      input == null || s.view.speech || input.text.length > AssistantSession.MAX_TEXT -> toolReply(s, call, "notSent", "No confirmed user input belongs to this call.")
      action == "submit" && (prior != null || owned?.terminal == false) -> toolReply(s, call, "notSent", "A task is pending. Use correction only for an explicit user correction, or ask the user to open chat.")
      action == "correct" && owned == null -> toolReply(s, call, "notSent", "There is no owned task to correct.")
      action == "cancel" && (owned == null || !explicitCancel(input.text)) -> toolReply(s, call, "notSent", "Use Stop in chat to cancel the task.")
      action !in COMMANDS -> toolReply(s, call, "notSent", "Unsupported voice action.")
      else -> {
        if (prior != null) {
          prior.permit.valid = false
          toolReply(s, prior.callId, "notSent", "A newer user request superseded this one.")
        }
        val version = ++s.version
        val additions = if (action == "correct" && prior?.action == "correct") prior.inputs + input else listOf(input)
        s.command = Command(call, action, additions, version, Permit())
        s.awaitingResponse = false
        if (action != "submit") showTask(s, owned, if (action == "correct") "correcting" else "cancelling")
        else showTask(s, null, "submitting")
        ensureWork(s)
      }
    }
  }

  private fun ensureWork(s: Session) {
    if (s.work?.isActive == true) return
    s.work = scope.launch {
      while (isActive && s.view.open) {
        val command = s.command
        try {
          if (command != null) process(s, command) else if (!observe(s) && s.command == null) break
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (failure: Exception) {
          val code = (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE"
          if (command != null && s.command === command && code !in RETRYABLE_REPLACEMENT) {
            s.command = null
            showTask(s, s.task, if (code == "LIVE_TASK_NEEDS_USER") "needs_user" else "blocked", code)
            if (current(s, command)) toolReply(s, command.callId, "notSent", "Continue in the original chat. ($code)")
          } else if (command == null && s.task?.request?.version == s.version) {
            showTask(s, s.task, "unverified", code)
          }
        }
        if (!s.view.open || s.command == null && s.task == null) break
        delay(900)
      }
    }
  }

  private fun current(s: Session, command: Command): Boolean =
    session === s && s.view.open && !s.view.muted && command.permit.valid && s.version == command.version

  private suspend fun process(s: Session, command: Command) {
    if (!current(s, command)) return
    if (s.view.speech || s.awaitingResponse || !s.connected) return
    val old = s.task
    when (command.action) {
      "submit" -> submit(s, command, command.inputs)
      "correct", "cancel" -> {
        old ?: return
        // Receipt lookup is read-only. An unknown publication is never sent a second time.
        val receipt = old.receipt?.takeUnless { it.pending } ?: delivery.reconcile(old.request).also { old.receipt = it }
        if (!current(s, command)) return
        val id = receipt.taskId ?: throw GatewayException("LIVE_TASK_UNCONFIRMED", "The prior request has no verified task")
        if (s.view.speech || s.awaitingResponse) return
        if (command.action == "cancel") {
          val permit = s.permit
          val status = delivery.task("live/task-cancel", old.request, id) { permit.valid && command.permit.valid }
          old.cancellationVersion = command.version
          if (current(s, command)) {
            s.command = null
            if (status.optBoolean("terminal")) {
              toolReply(s, command.callId, "unchanged", "The Agent task already finished. Report only its actual outcome.")
            } else {
              showTask(s, old, "cancelling")
              toolReply(s, command.callId, "cancellationRequested", "Wait for task status before saying it was cancelled.")
            }
          }
          return
        }
        val status = delivery.task("live/task-read", old.request, id)
        if (!current(s, command) || s.view.speech || s.awaitingResponse) return
        if (status.optBoolean("needsUser") || status.optString("state") == "needs_user")
          throw GatewayException("LIVE_TASK_NEEDS_USER", "Review the pending request in chat")
        val inputs = old.request.inputs + command.inputs
        if (inputs.sumOf { it.text.length } + inputs.size - 1 > AssistantSession.MAX_TEXT)
          throw GatewayException("INVALID_TEXT", "The corrected query exceeds the message limit")
        val replacement = if (old.replacementRequested) status else {
          val permit = s.permit
          delivery.task("live/task-replace", old.request, id) { permit.valid && command.permit.valid }.also {
            old.replacementRequested = it.optBoolean("cancellationRequested") || it.optBoolean("terminal")
          }
        }
        if (current(s, command) && replacement.optBoolean("terminal")) submit(s, command, inputs)
      }
    }
  }

  private suspend fun submit(s: Session, command: Command, inputs: List<LiveInput>) {
    val id = s.view.threadId ?: delivery.createThread()
    if (!current(s, command)) return
    if (s.view.threadId == null) update(s) { it.copy(threadId = id) }
    if (s.view.speech || s.awaitingResponse) return
    val next = Task(LiveRequest(s.view.sessionId, id, command.callId, command.version, inputs))
    s.task = next
    s.command = null
    showTask(s, next, "submitting")
    val permit = s.permit
    val receipt = try {
      delivery.submit(next.request) { permit.valid && command.permit.valid }
    } catch (failure: GatewayException) {
      if (failure.code != "RECEIPT_SAVE_FAILED") throw failure
      LiveReceipt("deliveryUnknown", code = failure.code)
    }
    next.receipt = receipt
    next.state = receipt.state
    next.terminal = receipt.state == "notSent"
    if (session === s && s.view.open && next.request.version == s.version) {
      showTask(s, next, receipt.state, receipt.code)
    }
    if (session === s && s.view.open && permit.valid && s.connected && !s.view.muted) {
      toolReply(s, command.callId, receipt.state, when {
        receipt.accepted -> "The Agent accepted the task. It has not finished."
        receipt.pending -> "Delivery has not been verified. Do not resubmit it."
        else -> "The Agent did not receive this request."
      })
    }
  }

  private suspend fun observe(s: Session): Boolean {
    val task = s.task ?: return false
    val receipt = task.receipt?.takeUnless { it.pending } ?: delivery.reconcile(task.request).also { task.receipt = it }
    if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
    val current = task.request.version == s.version || task.cancellationVersion == s.version
    if (!receipt.accepted) {
      task.terminal = receipt.state == "notSent"
      if (current) showTask(s, task, receipt.state, receipt.code)
      return receipt.pending
    }
    val id = receipt.taskId ?: return false
    if (!task.terminal) {
      val status = delivery.task("live/task-read", task.request, id)
      if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
      val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank)
      if (task.turnId != null && turn != task.turnId) throw GatewayException("LIVE_TASK_MISMATCH", "The task turn changed")
      val state = if (status.optBoolean("needsUser")) "needs_user" else status.optString("state")
      task.turnId = turn
      task.terminal = status.optBoolean("terminal")
      task.state = state
      task.result = when (task.state) {
        "needs_user" -> "The Agent needs your input. Review the request in the original chat."
        "completed" -> (status.opt("reply") as? String)?.take(2_400)?.takeIf { turn != null && it.isNotBlank() }
        "failed" -> "The Agent task failed. See the original chat for details."
        "cancelled" -> "The Agent task was cancelled."
        else -> null
      }
    }
    if (current) {
      showTask(s, task, task.state)
      maybeAnnounce(s)
    }
    return !task.terminal || current && s.connected && !s.view.muted &&
      task.result != null && task.announcedState != task.state
  }

  private fun showTask(s: Session, task: Task?, state: String, error: String? = null) {
    if (session !== s || !s.view.open) return
    val next = LiveTaskView(task?.request?.requestId, task?.receipt?.taskId, task?.turnId, state, s.version, error)
    if (s.view.task != next) update(s) { it.copy(task = next) }
  }

  private fun maybeAnnounce(s: Session) {
    val task = s.task ?: return
    val result = task.result ?: return
    val engine = s.engineId ?: return
    if (session !== s || !s.connected || s.view.muted || s.view.speech || s.awaitingResponse || s.view.playback == "speaking" ||
      s.command != null || s.announcement != null || (task.request.version != s.version && task.cancellationVersion != s.version) ||
      task.announcedState == task.state) return
    val offerId = UUID.randomUUID().toString()
    val ipcId = send(s, "audio.live.result", JSONObject().put("sessionId", engine).put("offerId", offerId)
      .put("afterInput", s.afterInput).put("text", result)) ?: return
    s.announcement = Announcement(offerId, ipcId, task, task.state)
  }

  private fun toolReply(s: Session, callId: String, state: String, message: String) =
    toolReply(s, callId, JSONObject().put("state", state).put("message", message))

  private fun toolReply(s: Session, callId: String, result: JSONObject) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted) return
    send(s, "audio.live.tool", JSONObject().put("sessionId", engine).put("callId", callId).put("result", result.toString()))
  }

  private fun explicitCancel(text: String): Boolean = text.trim().lowercase().trimEnd('.', '!', '。', '！') in EXPLICIT_CANCEL

  companion object {
    /** The app's one Live Talk (owned by the [AssistantSession] singleton), for the provider's vision calls. */
    @Volatile internal var current: LiveTalk? = null
      private set
    @Volatile private var cache: LiveMemoryBridge.Prepared? = null
    const val GEMINI_LIVE = "gemini-live"
    const val DISCLOSURE = "Live Talk sends microphone audio, conversation context, your Taku memory, and task details for spoken replies to the provider selected in Taku Audio (Google Gemini Live by default, or Grok Voice via fal)."
    private const val PREPARE_WAIT_MS = 1_500L
    private const val CONTEXT_TTL_MS = 60_000L
    private const val DISPATCH_WAIT_MS = 8_000L
    private const val MAX_DISPATCHES = 8
    private const val MAX_TRANSCRIPT = 80
    private const val FRAME_INTERVAL_MS = 900L
    /** Base64 of a 256 KB JPEG (the engine's per-frame cap). */
    private const val MAX_FRAME_BASE64 = 349_528
    val VISION_MODES = setOf("off", "camera", "screen")
    private val FRAME_SOURCES = setOf("camera", "screen")
    private val FACINGS = setOf("front", "back")
    private const val RESPONSE_GRACE_MS = 8_000L
    private val COMMANDS = setOf("submit", "correct", "cancel")
    private val CONNECTION_ERRORS = setOf("NETWORK_FAILED", "NETWORK_TIMEOUT", "NETWORK_UNREACHABLE", "ENGINE_UNAVAILABLE", "QUEUE_BACKLOG",
      "CONNECT_TIMEOUT", "PROVIDER_DISCONNECTED", "PROVIDER_UNAVAILABLE", "SESSION_EXPIRED")
    private const val MAX_ERROR_DETAIL = 300
    private val RETRYABLE_REPLACEMENT = setOf("LIVE_TASK_STARTING", "GATEWAY_UNAVAILABLE", "RUNTIME_UNAVAILABLE")
    private val EXPLICIT_CANCEL = setOf("cancel", "cancel it", "cancel that", "cancel the task", "cancel my task", "stop the task",
      "取消", "取消任务", "取消这个任务", "取消刚才的任务", "停止任务")
  }
}
