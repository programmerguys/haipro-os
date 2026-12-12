package org.agentos.agent.home

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.AudioIoShim
import org.agentos.agent.home.assistant.ChatDictation
import org.agentos.agent.home.assistant.ChatVoiceSession
import org.agentos.agent.home.assistant.HotCutChatFocus
import org.agentos.agent.home.assistant.ReplySpeech
import org.agentos.agent.home.assistant.EngineVoiceInput
import org.agentos.agent.home.assistant.VoiceInput
import org.agentos.agent.home.assistant.VoiceOutcome
import org.agentos.agent.home.assistant.VoiceState
import org.agentos.agent.home.vision.LiveVision
import org.agentos.agent.home.vision.LiveVisionPreviewView
import org.agentos.agent.home.vision.ScreenVisionService
import org.json.JSONObject

class TakuVoiceModule : Module() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var voiceWatcher: Job? = null
  private var speechWatcher: Job? = null
  private var chatOwner: String? = null
  private var ownedChat: ChatVoiceSession? = null
  private var liveWatcher: Job? = null
  private var visionWatcher: Job? = null
  /** A screen share waiting on the system consent dialog: (Live Talk session, its promise). */
  private var pendingScreen: Pair<String, Promise>? = null

  private val context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()

  private val chat get() = ChatVoiceSession.get(context)

  private fun <T> voiceCall(action: () -> T): T = try {
    action()
  } catch (error: AssistantException) {
    throw CodedException(error.code, error.message, error)
  }

  /** A view of Live Talk's eyes is back (new runtime after a hot cut): adopt a held camera/screen share. */
  private fun attachVision() {
    VoiceHotCut.shim.attach(AudioIoShim.VISION, LiveVision.state.value.sessionId)
  }

  override fun definition() = ModuleDefinition {
    Name("TakuVoice")
    Events("onVoice", "onLiveTalk", "onReplySpeech", "onLiveVision")

    AsyncFunction("enterChat") { owner: String, threadId: String ->
      val session = chat
      // After a hot cut the new runtime re-enters the call's thread under a new owner: it takes over the
      // held focus (Live Talk, dictation, reply reading keep running) instead of releasing it.
      VoiceHotCut.chatFocus(session).enter(owner, threadId)
      ownedChat = session
      chatOwner = owner
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("leaveChat") { owner: String ->
      VoiceHotCut.chatFocus(chat).leave(owner)
      if (chatOwner == owner) chatOwner = null
    }.runOnQueue(Queues.MAIN)

    // Hot-cut hold (src/native/voiceHotCut.ts): the old runtime arms right before it answers the
    // animation barrier; the new runtime settles on its first committed frame.
    Function("hotCutArm") { VoiceHotCut.shim.arm(); true }
    Function("hotCutDisarm") { VoiceHotCut.shim.disarm(); true }
    Function("hotCutSettle") { VoiceHotCut.shim.settle(); true }
    Function("audioIoShimStatus") { VoiceHotCut.statusJson() }

    OnStartObserving("onVoice") {
      voiceWatcher?.cancel()
      voiceWatcher = scope.launch {
        chat.dictation.collect { if (it != null) sendEvent("onVoice", it.snapshot()) }
      }
    }
    OnStopObserving("onVoice") { voiceWatcher?.cancel(); voiceWatcher = null }
    OnStartObserving("onReplySpeech") {
      speechWatcher?.cancel()
      speechWatcher = scope.launch {
        chat.speech.collect { sendEvent("onReplySpeech", mapOf("speech" to it?.snapshot())) }
      }
    }
    OnStopObserving("onReplySpeech") { speechWatcher?.cancel(); speechWatcher = null }

    AsyncFunction("liveState") { AssistantSession.get(context).liveSnapshotJson().toString() }.runOnQueue(Queues.MAIN)
    AsyncFunction("liveAction") { method: String, params: String ->
      require(method in LIVE_METHODS)
      assistantCall(method, params)
    }.runOnQueue(Queues.MAIN)

    // Live Talk's eyes. Frames go camera/screen → JPEG → the session's own Audio Engine call in
    // this process (vision/LiveFrameChannel); JS only picks the mode and draws the native preview.
    AsyncFunction("setVisionMode") { sessionId: String, mode: String, facing: String?, promise: Promise ->
      val lens = facing ?: LiveVision.state.value.facing
      if (mode !in VISION_MODES || lens !in VISION_FACINGS) {
        promise.reject(CodedException("VISION_INVALID", "Unknown vision mode", null)); return@AsyncFunction
      }
      val live = AssistantSession.get(context).liveState.value
      if (mode != "off" && (live == null || !live.open || live.sessionId != sessionId)) {
        promise.reject(CodedException("LIVE_NOT_ACTIVE", "Start Live Talk first", null)); return@AsyncFunction
      }
      VoiceHotCut.guardVision(context)
      attachVision()
      when (mode) {
        "off" -> { LiveVision.stop(context); promise.resolve(visionJson(backendVision(sessionId, mode, lens))) }
        "camera" -> {
          val backend = backendVision(sessionId, mode, lens)
          LiveVision.startCamera(context, sessionId, lens)
          promise.resolve(visionJson(backend))
        }
        else -> {
          val activity = appContext.currentActivity
          if (activity == null) { promise.reject(CodedException("VISION_UNAVAILABLE", "Open the conversation first", null)); return@AsyncFunction }
          pendingScreen?.second?.reject(CodedException("VISION_REPLACED", "A newer screen request replaced this one", null))
          pendingScreen = sessionId to promise
          try {
            activity.startActivityForResult(ScreenVisionService.consentIntent(context), SCREEN_CONSENT_REQUEST)
          } catch (error: Exception) {
            pendingScreen = null
            promise.reject(CodedException("VISION_UNAVAILABLE", "Screen sharing is unavailable", error))
          }
        }
      }
    }.runOnQueue(Queues.MAIN)
    OnActivityResult { _, payload ->
      if (payload.requestCode != SCREEN_CONSENT_REQUEST) return@OnActivityResult
      val (sessionId, promise) = pendingScreen ?: return@OnActivityResult
      pendingScreen = null
      val data = payload.data
      val live = AssistantSession.get(context).liveState.value
      when {
        payload.resultCode != Activity.RESULT_OK || data == null ->
          promise.reject(CodedException("SCREEN_DENIED", "Screen sharing was not allowed", null))
        live == null || !live.open || live.sessionId != sessionId ->
          promise.reject(CodedException("LIVE_NOT_ACTIVE", "Live Talk ended", null))
        else -> {
          val backend = backendVision(sessionId, "screen", LiveVision.state.value.facing)
          LiveVision.startScreen(context, sessionId, payload.resultCode, data)
          promise.resolve(visionJson(backend))
        }
      }
    }
    AsyncFunction("liveVisionState") { attachVision(); visionJson(null) }.runOnQueue(Queues.MAIN)
    OnStartObserving("onLiveVision") {
      attachVision()
      visionWatcher?.cancel()
      visionWatcher = scope.launch {
        LiveVision.state.collect { sendEvent("onLiveVision", mapOf("json" to visionJson(null))) }
      }
    }
    OnStopObserving("onLiveVision") { visionWatcher?.cancel(); visionWatcher = null }
    View(LiveVisionPreviewView::class) {}

    // Gemini Live 4 (default) or FAL (Grok Voice). Newer assistants own the choice
    // (`assistant/live-provider`); older ones fall back to Taku Audio's own setting.
    AsyncFunction("getLiveProvider") { liveProvider(null).toString() }
    AsyncFunction("setLiveProvider") { provider: String ->
      if (provider !in LIVE_PROVIDERS) throw CodedException("PROVIDER_INVALID", "Unknown Live Talk provider", null)
      liveProvider(provider).toString()
    }
    AsyncFunction("callAudioSettings") { commandJson: String ->
      audioSettingsCall(commandJson)
    }
    OnStartObserving("onLiveTalk") {
      liveWatcher?.cancel()
      liveWatcher = scope.launch {
        val session = AssistantSession.get(context)
        session.liveState.collect {
          sendEvent("onLiveTalk", mapOf("json" to session.liveSnapshotJson().toString()))
        }
      }
    }
    OnStopObserving("onLiveTalk") { liveWatcher?.cancel(); liveWatcher = null }

    Function("isAvailable") { EngineVoiceInput.available(context) }
    AsyncFunction("openSettings") {
      val activity = appContext.currentActivity
        ?: throw CodedException("VOICE_UNAVAILABLE", "Open the conversation first", null)
      activity.startActivity(Intent().setClassName("org.agentos.audio", "org.agentos.audio.DictationSettingsActivity"))
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("start") { owner: String, threadId: String -> voiceCall { chat.start(threadId, owner).snapshot() } }.runOnQueue(Queues.MAIN)
    AsyncFunction("finish") { operationId: Long -> chat.finish(operationId) }.runOnQueue(Queues.MAIN)
    AsyncFunction("cancel") { operationId: Long -> chat.cancel(operationId) }.runOnQueue(Queues.MAIN)
    AsyncFunction("speak") { threadId: String, replyId: String, text: String ->
      voiceCall { chat.speak(threadId, replyId, text) }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("stopSpeech") { threadId: String, replyId: String -> chat.stopSpeech(threadId, replyId) }.runOnQueue(Queues.MAIN)

    OnDestroy {
      pendingScreen?.second?.reject(CodedException("VISION_UNAVAILABLE", "The conversation closed", null))
      pendingScreen = null
      val owner = chatOwner
      val session = ownedChat
      val app = appContext.reactContext?.applicationContext
      // Every reload destroys this module. During a hot cut both teardowns are held by AudioIoShim until
      // the new runtime attaches (or its deadline passes); otherwise they run now, as before.
      Handler(Looper.getMainLooper()).post {
        if (owner != null && session != null) VoiceHotCut.chatFocus(session).leave(owner)
        VoiceHotCut.endVision(app)
      }
      scope.cancel()
    }
  }
}

private const val ASSISTANT = "content://org.agentos.agent.home-assistant"
private const val AUDIO_SETTINGS = "content://org.agentos.audio.open-access"
private const val SCREEN_CONSENT_REQUEST = 0x7a1f
private val LIVE_METHODS = setOf(
  "assistant/live-start", "assistant/live-stop", "assistant/live-toggle-mic", "assistant/live-set-mic",
  "assistant/live-set-vision", "assistant/live-provider",
)
private val VISION_MODES = setOf("off", "camera", "screen")
private val VISION_FACINGS = setOf("front", "back")
internal val LIVE_PROVIDERS = setOf("gemini-live", "fal-grok")
internal const val DEFAULT_LIVE_PROVIDER = "gemini-live"
private val AUDIO_SETTINGS_ACTIONS = setOf(
  "read",
  "saveLiveKey",
  "removeLiveKey",
  "saveFalKey",
  "removeFalKey",
  "selectFalModel",
  "selectLiveProvider",
  "setAudioEnabled",
  "configureReading",
  "resetReading",
  "configureDictation",
  "resetDictation",
)

private fun TakuVoiceModule.assistantCall(method: String, params: String): String? =
  appContext.reactContext?.contentResolver?.call(Uri.parse(ASSISTANT), method, params, null)?.getString("result")

/**
 * Calls `content://org.agentos.audio.open-access` with method `settings` and [commandJson].
 * Never logs [commandJson] because it may carry Gemini Live or FAL API keys.
 */
private fun TakuVoiceModule.audioSettingsCall(commandJson: String): String {
  val parsed = try {
    JSONObject(commandJson)
  } catch (_: Exception) {
    throw CodedException("INVALID_ARGUMENT", "Invalid audio settings command", null)
  }
  val action = parsed.optString("action", "")
  if (action !in AUDIO_SETTINGS_ACTIONS) {
    throw CodedException("UNSUPPORTED_OPERATION", "Unsupported audio settings action", null)
  }
  val ctx = appContext.reactContext ?: throw Exceptions.ReactContextLost()
  val result = try {
    ctx.contentResolver.call(Uri.parse(AUDIO_SETTINGS), "settings", commandJson, null)?.getString("result")
  } catch (_: SecurityException) {
    throw CodedException("PERMISSION_DENIED", "Audio settings access denied", null)
  } catch (_: Exception) {
    throw CodedException("CONFIG_UNAVAILABLE", "Audio configuration service temporarily unavailable", null)
  }
  if (result.isNullOrBlank()) {
    throw CodedException("CONFIG_UNAVAILABLE", "Audio configuration service temporarily unavailable", null)
  }
  return result
}

/** The assistant's envelope for [method]: its result, or null when this assistant predates it. */
private fun TakuVoiceModule.assistantResult(method: String, params: JSONObject): Result<JSONObject?> = runCatching {
  val envelope = JSONObject(assistantCall(method, params.toString()) ?: "{}")
  when {
    envelope.optBoolean("ok") -> envelope.optJSONObject("result") ?: JSONObject()
    envelope.optString("code") == "UNKNOWN_METHOD" -> null
    else -> throw CodedException(envelope.optString("code", "LIVE_UNAVAILABLE"), envelope.optString("message", "Live Talk did not respond"), null)
  }
}

/** "ok", "unsupported" (older assistant) or "failed": the assistant's view of the camera/screen. */
private fun TakuVoiceModule.backendVision(sessionId: String, mode: String, facing: String): String =
  assistantResult("assistant/live-set-vision", JSONObject().put("sessionId", sessionId).put("mode", mode).put("facing", facing))
    .fold({ if (it == null) "unsupported" else "ok" }, { "failed" })

private fun visionJson(backend: String?): String {
  val json = JSONObject(LiveVision.state.value.json())
  if (backend != null) json.put("backend", backend)
  return json.toString()
}

/** `{provider, source}` after an optional switch to [select]; source says who answered. */
private fun TakuVoiceModule.liveProvider(select: String?): JSONObject {
  val params = if (select == null) JSONObject() else JSONObject().put("provider", select)
  val assistant = assistantResult("assistant/live-provider", params).getOrNull()
  providerOf(assistant)?.let { return JSONObject().put("provider", it).put("source", "assistant") }
  val context = appContext.reactContext ?: throw Exceptions.ReactContextLost()
  val request = if (select == null) JSONObject().put("action", "read")
    else JSONObject().put("action", "selectLiveProvider").put("profileId", select)
  val settings = runCatching {
    val bundle = context.contentResolver.call(Uri.parse(AUDIO_SETTINGS), "settings", request.toString(), null)
    JSONObject(bundle?.getString("result") ?: "{}")
  }.getOrNull()
  if (settings?.optBoolean("ok") == true) {
    val provider = providerOf(settings.optJSONObject("result")) ?: select ?: DEFAULT_LIVE_PROVIDER
    return JSONObject().put("provider", provider).put("source", "audio")
  }
  if (select != null) throw CodedException(settings?.optString("code")?.ifEmpty { null } ?: "PROVIDER_UNAVAILABLE",
    settings?.optString("message")?.ifEmpty { null } ?: "Live Talk provider could not be changed", null)
  return JSONObject().put("provider", DEFAULT_LIVE_PROVIDER).put("source", "default")
}

/** Accepts the assistant's `{provider}` and Taku Audio's `{live: {profileId}}` shapes. */
internal fun providerOf(result: JSONObject?): String? {
  if (result == null) return null
  val candidates = listOf(result.optString("provider"), result.optString("liveProvider"), result.optString("profileId"),
    result.optJSONObject("live")?.optString("profileId").orEmpty())
  return candidates.firstOrNull { it in LIVE_PROVIDERS }
}

internal fun ReplySpeech.snapshot(): Map<String, Any?> = mapOf(
  "threadId" to threadId, "replyId" to replyId, "phase" to phase, "error" to error,
)

internal fun ChatDictation.snapshot(): Map<String, Any?> {
  val s = voice
  return mapOf(
    "owner" to owner,
    "threadId" to threadId,
    "active" to (s.target != null),
    "operationId" to s.operationId,
    "sessionId" to s.sessionId,
    "phase" to s.phase.name,
    "listening" to s.listening,
    "ready" to s.ready,
    "transcript" to s.transcript,
    "preview" to s.preview,
    "levels" to s.levels.takeLast(VoiceState.LEVEL_HISTORY).map { it.toDouble() },
    "levelSource" to VoiceState.LEVEL_SOURCE,
    "final" to s.final,
    "error" to s.error,
    "outcome" to when (val outcome = s.outcome) {
      null -> null
      is VoiceOutcome.Success -> mapOf("kind" to "Success", "text" to outcome.text)
      is VoiceOutcome.Failed -> mapOf("kind" to "Failed", "code" to outcome.code, "message" to outcome.message)
      is VoiceOutcome.Cancelled -> mapOf("kind" to "Cancelled", "reason" to outcome.reason)
    },
    "session" to s.session?.let { info ->
      mapOf(
        "settingsScope" to info.settingsScope,
        "settingsRevision" to info.settingsRevision,
        "requestedProfileId" to info.requestedProfileId,
        "profileId" to info.profileId,
        "language" to info.language,
        "processing" to info.processing,
        "fallbackUsed" to info.fallbackUsed,
        "fallbackReason" to info.fallbackReason,
        "maxCaptureMs" to info.maxCaptureMs,
        "drainTimeoutMs" to info.drainTimeoutMs,
        "drainDeadlineMonotonicMs" to info.drainDeadlineMonotonicMs,
      )
    },
  )
}

internal fun VoiceInput.finish(operationId: Long) {
  if (state.value.operationId == operationId) finish()
}

internal fun VoiceInput.cancel(operationId: Long) {
  if (state.value.operationId == operationId) cancel()
}

/**
 * Process-resident half of the voice hot cut: the [AudioIoShim] (teardowns run on the main thread) and
 * the guard that ends the camera and screen with the call. The guard lives here, not in the module,
 * because a reload cancels the module's scope and a call can outlive any one runtime.
 */
internal object VoiceHotCut {
  private val main = Handler(Looper.getMainLooper())
  val shim = AudioIoShim(
    schedule = { delay, task ->
      val runnable = Runnable(task)
      main.postDelayed(runnable, delay)
      AudioIoShim.Cancel { main.removeCallbacks(runnable) }
    },
    clock = SystemClock::elapsedRealtime,
    run = { task -> if (Looper.myLooper() == Looper.getMainLooper()) task() else main.post(task) },
    log = { Log.i("AudioIoShim", it) },
  )
  init {
    // The cut is durable only after the native slot transaction. A watchdog rollback keeps the arm
    // through teardown until the matching fallback reports its own first frame.
    org.agentos.agent.bridge.hotbundle.HotBundleRuntime.endVoiceArm = shim::settle
  }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var visionGuard: Job? = null

  /** Main thread. The camera and screen never outlive the call: any close, failure or new session ends them. */
  fun guardVision(context: android.content.Context) {
    if (visionGuard?.isActive == true) return
    val app = context.applicationContext
    val session = AssistantSession.get(app)
    visionGuard = scope.launch {
      session.liveState.collect { live ->
        val owner = LiveVision.state.value.sessionId ?: return@collect
        if (live == null || !live.open || live.sessionId != owner || live.lifecycle == "failed") LiveVision.end(app)
      }
    }
  }

  private var focus: HotCutChatFocus? = null

  /** Main thread. The process's one [ChatVoiceSession] behind the hot-cut focus rules. */
  fun chatFocus(session: ChatVoiceSession): HotCutChatFocus = focus ?: HotCutChatFocus(shim, object : HotCutChatFocus.Port {
    override fun enter(owner: String, threadId: String) = session.enter(owner, threadId)
    override fun adopt(owner: String, threadId: String) = session.adopt(owner, threadId)
    override fun leave(owner: String) = session.leave(owner)
    override fun threadOf(owner: String) = session.threadOf(owner)
    override fun refocused(threadId: String) = session.refocused(threadId)
  }).also { focus = it }

  /** Main thread. The runtime that showed the camera/screen preview is gone: end vision unless held. */
  fun endVision(app: android.content.Context?) {
    val vision = LiveVision.state.value
    val owner = vision.sessionId
    // A late release only ends the share it held, never a newer call's.
    if (vision.mode == "off" || owner == null ||
      !shim.hold(AudioIoShim.VISION, owner) { if (LiveVision.state.value.sessionId == owner) LiveVision.end(app) })
      LiveVision.end(app)
  }

  fun statusJson(): String {
    val status = shim.status()
    return JSONObject().put("phase", status.phase.name).put("armed", status.armed)
      .put("held", org.json.JSONArray(status.held)).put("holds", status.holds)
      .put("adopted", status.adopted).put("released", status.released).toString()
  }
}
