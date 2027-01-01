// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Owns one active external wearable Gemini Live session (`TAKU_LIVE_IO_V1`) inside `org.agentos.audio`.
 * Handles Personal Agent context fetch (`glasses/context`), non-blocking task dispatch (`glasses/dispatch`),
 * deduplicated keyframe capture, call archive + Single Chat bubble (`glasses/calls/add_frame`, `glasses/calls/record`),
 * and foreground playback service lifetime without acquiring phone mic/AEC resources.
 */
internal object ExternalLiveCoordinator {
    private const val BROKER_URI = "content://org.agentos.assistant.open-access"
    private const val MAX_FRAMES = 12
    private const val MAX_FRAME_BYTES = 180 * 1024
    private const val MAX_FRAME_DIM = 1024
    private const val VISUAL_DIFF_THRESHOLD = 10
    private val seq = AtomicLong(0)
    private val lock = Any()
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "audio-ext-live-bg").apply { isDaemon = true }
    }

    @Volatile private var active: ActiveSession? = null

    private data class KeyFrame(
        val frameId: String,
        val capturedAtMs: Long,
        val kind: String,
        val caption: String,
        val turnIndex: Int,
        val jpeg: ByteArray,
    )

    private data class TurnEntry(
        val atMs: Long,
        var question: String = "",
        var answer: String = "",
        val actions: MutableList<String> = mutableListOf(),
        val frameIds: MutableList<String> = mutableListOf(),
    )

    private class ActiveSession(
        val appContext: Context,
        val sessionId: String,
        val callId: String,
        val startedAtMs: Long,
        val source: String,
        val archiveEnabled: Boolean,
        val config: GeminiLiveConfig,
        val alertAttached: Boolean,
    ) {
        @Volatile var io: ExternalLiveIo? = null
        @Volatile var driver: GeminiLiveDriver? = null
        @Volatile var lastFrameJpeg: ByteArray? = null
        @Volatile var latestProactivity: GeminiProactivity =
            if (config.proactive) GeminiProactivity.AUDIO_AND_VIDEO else GeminiProactivity.NONE
        val closed = AtomicBoolean(false)
        val frames = mutableListOf<KeyFrame>()
        val turns = mutableListOf<TurnEntry>()
        private var currentTurn: TurnEntry? = null
        private var lastFrameFingerprint: ByteArray? = null
        private val transcriptLock = Any()

        fun recordFrame(source: String, b64: String) {
            val raw = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
            lastFrameJpeg = raw
            synchronized(transcriptLock) {
                if (frames.size >= MAX_FRAMES) return
                val scaled = scaleFrame(raw) ?: return
                val fp = fingerprint(scaled) ?: return
                val prev = lastFrameFingerprint
                if (prev != null && !isVisualChange(prev, fp)) return
                lastFrameFingerprint = fp
                val frameId = "f${frames.size + 1}_${System.currentTimeMillis() % 1_000_000}"
                val turnIndex = turns.size
                frames.add(KeyFrame(frameId, System.currentTimeMillis(), if (source == "screen") "inspect" else "overview", "", turnIndex, scaled))
            }
        }

        fun recordInput(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            synchronized(transcriptLock) {
                val t = currentTurn ?: TurnEntry(System.currentTimeMillis()).also { currentTurn = it }
                if (t.question.isNotEmpty() && t.answer.isNotEmpty()) {
                    turns.add(t)
                    currentTurn = TurnEntry(System.currentTimeMillis(), question = clean)
                } else {
                    t.question = clean
                }
            }
        }

        fun recordOutput(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            synchronized(transcriptLock) {
                val t = currentTurn ?: TurnEntry(System.currentTimeMillis()).also { currentTurn = it }
                t.answer = clean
                turns.add(t)
                currentTurn = null
            }
        }

        fun recordAction(summary: String) {
            synchronized(transcriptLock) {
                val t = currentTurn ?: TurnEntry(System.currentTimeMillis()).also { currentTurn = it }
                t.actions.add(summary.take(240))
            }
        }

        fun saveLatestFrameForDispatch(): String? {
            val bytes = lastFrameJpeg ?: return null
            return runCatching {
                val dir = File(appContext.filesDir, "live_dispatch").apply { mkdirs() }
                val file = File(dir, "frame_${System.currentTimeMillis()}.jpg")
                file.writeBytes(bytes)
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(10)?.forEach { runCatching { it.delete() } }
                file.absolutePath
            }.getOrNull()
        }

        fun archiveIfNeeded(endedAtMs: Long) {
            if (!archiveEnabled) return
            val snapshotTurns: List<TurnEntry>
            val snapshotFrames: List<KeyFrame>
            synchronized(transcriptLock) {
                currentTurn?.let { pending ->
                    if (pending.question.isNotEmpty() || pending.answer.isNotEmpty() || pending.actions.isNotEmpty()) {
                        turns.add(pending)
                    }
                    currentTurn = null
                }
                snapshotTurns = turns.toList()
                snapshotFrames = frames.toList()
            }
            if (snapshotTurns.isEmpty()) return
            val uri = Uri.parse(BROKER_URI)
            val uploadedIds = mutableListOf<String>()
            for (f in snapshotFrames) {
                val res = callProvider(appContext, uri, "glasses/calls/add_frame", JSONObject()
                    .put("callId", callId)
                    .put("frameId", f.frameId)
                    .put("mime", "image/jpeg")
                    .put("capturedAt", f.capturedAtMs)
                    .put("kind", f.kind)
                    .put("caption", f.caption)
                    .put("turnIndex", f.turnIndex)
                    .put("data", Base64.encodeToString(f.jpeg, Base64.NO_WRAP)))
                if (res.optBoolean("ok")) uploadedIds.add(f.frameId)
            }
            val turnsJson = JSONArray()
            for (t in snapshotTurns) {
                val obj = JSONObject()
                    .put("at", t.atMs)
                    .put("question", t.question)
                    .put("answer", t.answer)
                if (t.actions.isNotEmpty()) obj.put("actions", JSONArray(t.actions))
                turnsJson.put(obj)
            }
            val recordPayload = JSONObject()
                .put("callId", callId)
                .put("startedAt", startedAtMs)
                .put("endedAt", endedAtMs)
                .put("turns", turnsJson)
                .put("frameIds", JSONArray(uploadedIds))
                .put("publishBubble", true)
            val recorded = callProvider(appContext, uri, "glasses/calls/record", recordPayload)
            Log.i("AudioExternalLive", "archived callId=$callId ok=${recorded.optBoolean("ok")} turns=${snapshotTurns.size} frames=${uploadedIds.size}")
        }
    }

    fun open(appContext: Context, params: JSONObject): JSONObject {
        val source = params.optString("source", "glasses").trim().ifEmpty { "glasses" }
        val userReply = params.optString("userReply", "").trim()
        val extraContext = params.optString("extraContext", "").trim()
        val archive = params.opt("archive") as? Boolean ?: true
        val consumeAlert = params.opt("consumeAlert") as? Boolean ?: true

        val snapshot = runCatching { EngineConfig.control(JSONObject().put("op", "read")) }.getOrNull()
            ?: throw AudioFailure("CONFIG_UNAVAILABLE", "Audio configuration service unavailable")
        if (!snapshot.optBoolean("enabled") || !snapshot.optBoolean("audioEnabled")) {
            throw AudioFailure("POLICY_DISABLED", "Voice AI is disabled")
        }
        val geminiJson = snapshot.optJSONObject("live")?.optJSONObject("gemini")
            ?: throw AudioFailure("PROVIDER_NOT_CONFIGURED", "Gemini Live is not configured")
        if (!geminiJson.optBoolean("configured")) {
            throw AudioFailure("PROVIDER_NOT_CONFIGURED", "Add a Gemini API key in Taku Audio first")
        }
        val modelOverride = params.optString("model", "").trim().removePrefix("models/")
        val voiceOverride = params.optString("voice", "").trim()
        val liveConfig = GeminiLiveConfig(
            model = modelOverride.ifEmpty { geminiJson.optString("model", GeminiLiveProtocol.DEFAULT_MODEL) },
            voice = voiceOverride.ifEmpty { geminiJson.optString("voice", GeminiLiveProtocol.DEFAULT_VOICE) },
            proactive = params.opt("proactive") as? Boolean ?: geminiJson.optBoolean("proactive", true),
            clearSpeech = params.opt("clearSpeech") as? Boolean ?: geminiJson.optBoolean("clearSpeech", true),
        )

        val ctxEnv = callProvider(
            appContext,
            Uri.parse(BROKER_URI),
            "glasses/context",
            JSONObject().put("consumeAlert", consumeAlert),
        )
        val ctxResult = if (ctxEnv.optBoolean("ok")) ctxEnv.optJSONObject("result") else null
        val promptBlock = ctxResult?.optString("promptBlock", "").orEmpty().trim()
        val alertAttached = ctxResult?.has("pendingCallAlert") == true && !ctxResult.isNull("pendingCallAlert")
        val instructions = buildString {
            if (promptBlock.isNotEmpty()) append(promptBlock)
            if (userReply.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("机主刚才确认接通时说：").append(userReply)
            }
            if (extraContext.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extraContext.take(2000))
            }
        }.take(GeminiLiveProtocol.MAX_INSTRUCTIONS)

        // Replace any stale external session cleanly.
        closeInternal(active?.sessionId, "REPLACED")

        val sessionId = "ext-${seq.incrementAndGet()}"
        val callId = "ext_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val session = ActiveSession(
            appContext = appContext,
            sessionId = sessionId,
            callId = callId,
            startedAtMs = System.currentTimeMillis(),
            source = source,
            archiveEnabled = archive,
            config = liveConfig,
            alertAttached = alertAttached,
        )
        val authMeta = JSONObject()
            .put("protocol", ExternalLiveWire.PROTOCOL_VERSION)
            .put("sessionId", sessionId)
            .put("profileId", AudioProfiles.LIVE_GEMINI)
            .put("model", liveConfig.model)
            .put("voice", liveConfig.voice)
            .put("proactivity", session.latestProactivity.name)
            .put("alertAttached", alertAttached)

        val request = AudioRequest(
            purpose = "LIVE_TALK",
            profileId = AudioProfiles.LIVE_GEMINI,
            muted = false,
            instructions = instructions,
        )
        val driver = GeminiLiveDriver(
            context = appContext,
            request = request,
            liveConfig = liveConfig,
            deferTakuAgentTool = false,
            ioFactory = { failure, stopped, allowed, listener ->
                ExternalLiveIo(
                    sessionId = sessionId,
                    authMeta = authMeta,
                    failure = failure,
                    stopped = stopped,
                    allowed = allowed,
                    listener = listener,
                    onCommand = { cmd ->
                        runCatching { session.driver?.live(cmd) }
                            .onFailure { err ->
                                if ((err as? AudioFailure)?.code != "LIVE_CONNECTING") {
                                    Log.w("AudioExternalLive", "cmd dropped: ${err.message}")
                                }
                            }
                    },
                    onControl = { ctrl -> handleControl(session, ctrl) },
                ).also { session.io = it }
            },
            onVideoFrameReceived = { src, data -> session.recordFrame(src, data) },
            onSetupReady = { model, voice, proactivity ->
                session.latestProactivity = proactivity
                session.io?.markReady(
                    JSONObject()
                        .put("kind", "ready")
                        .put("model", model)
                        .put("voice", voice)
                        .put("proactivity", proactivity.name)
                        .put("alertAttached", alertAttached),
                )
            },
        )
        session.driver = driver
        synchronized(lock) { active = session }
        notifyForeground(appContext, start = true)

        driver.start(object : AudioDriver.Sink {
            override fun ready() {
                Log.i("AudioExternalLive", "session=$sessionId driver ready model=${liveConfig.model} voice=${liveConfig.voice} alert=$alertAttached")
            }
            override fun text(text: String, final: Boolean) {}
            override fun live(event: LiveAudioEvent) {
                when (event) {
                    is LiveAudioEvent.Input -> {
                        session.io?.sendEvent(JSONObject().put("kind", "input").put("itemId", event.itemId).put("text", event.text).put("final", event.final))
                        if (event.final) session.recordInput(event.text)
                    }
                    is LiveAudioEvent.Output -> {
                        session.io?.sendEvent(JSONObject().put("kind", "output").put("responseId", event.responseId).put("text", event.text).put("final", event.final))
                        if (event.final) session.recordOutput(event.text)
                    }
                    is LiveAudioEvent.Tool -> {
                        session.io?.sendEvent(JSONObject().put("kind", "tool").put("callId", event.callId).put("name", event.name).put("text", event.text))
                        handleToolCall(session, event)
                    }
                    is LiveAudioEvent.Speech -> {
                        session.io?.sendEvent(JSONObject().put("kind", "speech").put("active", event.active))
                    }
                    else -> Unit
                }
            }
            override fun completed() { finishSession(session, "COMPLETED") }
            override fun failed(code: String) {
                session.io?.sendEvent(JSONObject().put("kind", "error").put("code", code))
                finishSession(session, code)
            }
            override fun released(restored: Boolean) { finishSession(session, "RELEASED") }
        })

        val io = session.io ?: throw AudioFailure("AUDIO_UNAVAILABLE", "External live socket did not initialize")
        return JSONObject()
            .put("protocol", ExternalLiveWire.PROTOCOL_VERSION)
            .put("sessionId", sessionId)
            .put("port", io.port)
            .put("token", io.token)
            .put("provider", AudioProfiles.LIVE_GEMINI)
            .put("model", liveConfig.model)
            .put("voice", liveConfig.voice)
            .put("proactive", liveConfig.proactive)
            .put("clearSpeech", liveConfig.clearSpeech)
            .put("alertAttached", alertAttached)
    }

    fun inject(params: JSONObject): JSONObject {
        val requested = params.optString("sessionId", "").trim()
        val text = params.optString("text", "").trim()
        if (text.isEmpty() || text.length > 12_000) throw AudioFailure("INVALID_PARAMS", "text must be 1..12000 characters")
        val session = active ?: return JSONObject().put("injected", false).put("reason", "NO_ACTIVE_SESSION")
        if (requested.isNotEmpty() && requested != session.sessionId) {
            return JSONObject().put("injected", false).put("reason", "SESSION_MISMATCH")
        }
        return try {
            session.driver?.live(LiveAudioCommand.Text(text))
            JSONObject().put("injected", true).put("sessionId", session.sessionId)
        } catch (e: Exception) {
            JSONObject().put("injected", false).put("reason", (e as? AudioFailure)?.code ?: "INJECT_FAILED")
        }
    }

    fun close(params: JSONObject): JSONObject {
        val requested = params.optString("sessionId", "").trim()
        val closed = closeInternal(requested.ifEmpty { null }, "CLIENT_CLOSE")
        return JSONObject().put("closed", closed)
    }

    fun status(): JSONObject {
        val snapshot = runCatching { EngineConfig.control(JSONObject().put("op", "read")) }.getOrNull()
        val enabled = snapshot?.optBoolean("enabled") == true
        val audioEnabled = snapshot?.optBoolean("audioEnabled") == true
        val geminiJson = snapshot?.optJSONObject("live")?.optJSONObject("gemini")
        val geminiConfigured = geminiJson?.optBoolean("configured") == true
        val available = enabled && audioEnabled && geminiConfigured
        val out = JSONObject()
            .put("available", available)
            .put("enabled", enabled)
            .put("audioEnabled", audioEnabled)
            .put("configured", geminiConfigured)
            .put("model", geminiJson?.optString("model", GeminiLiveProtocol.DEFAULT_MODEL) ?: GeminiLiveProtocol.DEFAULT_MODEL)
            .put("voice", geminiJson?.optString("voice", GeminiLiveProtocol.DEFAULT_VOICE) ?: GeminiLiveProtocol.DEFAULT_VOICE)
            .put("proactive", geminiJson?.optBoolean("proactive", true) ?: true)
            .put("clearSpeech", geminiJson?.optBoolean("clearSpeech", true) ?: true)
        val s = active ?: return out.put("active", false)
        return out
            .put("active", true)
            .put("sessionId", s.sessionId)
            .put("callId", s.callId)
            .put("source", s.source)
            .put("model", s.config.model)
            .put("voice", s.config.voice)
            .put("proactivity", s.latestProactivity.name)
            .put("alertAttached", s.alertAttached)
            .put("framesCaptured", s.io?.capturedFrames ?: 0L)
            .put("framesUploaded", s.io?.uploadedFrames ?: 0L)
            .put("framesDownlink", s.io?.playbackFrames ?: 0L)
    }

    private fun closeInternal(expectedSessionId: String?, reason: String): Boolean {
        val session = synchronized(lock) {
            val cur = active ?: return false
            if (expectedSessionId != null && cur.sessionId != expectedSessionId) return false
            cur
        }
        session.driver?.close()
        finishSession(session, reason)
        return true
    }

    private fun finishSession(session: ActiveSession, reason: String) {
        if (!session.closed.compareAndSet(false, true)) return
        session.io?.sendEvent(JSONObject().put("kind", "closed").put("reason", reason))
        synchronized(lock) {
            if (active === session) active = null
        }
        notifyForeground(session.appContext, start = false)
        val endedAt = System.currentTimeMillis()
        ioExecutor.execute {
            runCatching { session.archiveIfNeeded(endedAt) }
                .onFailure { Log.w("AudioExternalLive", "archive failed: ${it.message}") }
        }
    }

    private fun handleControl(session: ActiveSession, ctrl: JSONObject) {
        when (ctrl.optString("op")) {
            "inject_text" -> {
                val text = ctrl.optString("text", "").trim()
                if (text.isNotEmpty()) {
                    runCatching { session.driver?.live(LiveAudioCommand.Text(text)) }
                }
            }
            "mute" -> {
                val muted = ctrl.optBoolean("muted", false)
                runCatching { session.driver?.live(LiveAudioCommand.Mute(muted)) }
            }
            "end" -> closeInternal(session.sessionId, "CLIENT_END")
            else -> Unit
        }
    }

    private fun handleToolCall(session: ActiveSession, event: LiveAudioEvent.Tool) {
        ioExecutor.execute {
            val parsedArgs = runCatching { JSONObject(event.arguments) }.getOrElse { JSONObject() }
            val dispatchSpec = JSONObject()
                .put("tool", event.name)
                .put("text", event.text)
            for (key in listOf("action", "title", "project", "node", "cwd")) {
                val v = parsedArgs.optString(key, "").trim()
                if (v.isNotEmpty()) dispatchSpec.put(key, v)
            }
            session.saveLatestFrameForDispatch()?.let { dispatchSpec.put("framePath", it) }
            val env = callProvider(session.appContext, Uri.parse(BROKER_URI), "glasses/dispatch", dispatchSpec)
            val resultJson = if (env.optBoolean("ok")) {
                env.optJSONObject("result") ?: JSONObject().put("state", "queued")
            } else {
                JSONObject()
                    .put("state", "notSent")
                    .put("code", env.optString("code", "DISPATCH_UNAVAILABLE"))
                    .put("message", env.optString("message", "Personal Agent dispatch failed."))
            }
            session.recordAction("${event.name}:${resultJson.optString("state", "unknown")}")
            runCatching {
                session.driver?.live(LiveAudioCommand.ToolResult(event.callId, resultJson.toString()))
            }.onFailure { err ->
                Log.w("AudioExternalLive", "tool reply failed: ${err.message}")
            }
        }
    }

    private fun notifyForeground(ctx: Context, start: Boolean) {
        runCatching {
            val intent = Intent(ctx, AudioEngineService::class.java).apply {
                action = if (start) AudioEngineService.ACTION_EXTERNAL_LIVE_START else AudioEngineService.ACTION_EXTERNAL_LIVE_STOP
            }
            if (start) ctx.startForegroundService(intent) else ctx.startService(intent)
        }.onFailure { Log.w("AudioExternalLive", "fgs notify failed: ${it.message}") }
    }

    private fun callProvider(ctx: Context, uri: Uri, method: String, args: JSONObject): JSONObject = try {
        val bundle = ctx.contentResolver.call(uri, method, args.toString(), null)
        val raw = bundle?.getString("result")
        if (raw.isNullOrEmpty()) JSONObject().put("ok", false).put("code", "BROKER_UNAVAILABLE")
        else JSONObject(raw)
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("code", "BROKER_UNAVAILABLE").put("message", e.message ?: e.javaClass.simpleName)
    }

    private fun scaleFrame(jpeg: ByteArray): ByteArray? = runCatching {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val maxSide = max(bmp.width, bmp.height)
        val scaled = if (maxSide > MAX_FRAME_DIM) {
            val ratio = MAX_FRAME_DIM.toFloat() / maxSide.toFloat()
            Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).roundToInt(), (bmp.height * ratio).roundToInt(), true)
        } else bmp
        for (q in intArrayOf(72, 58, 45)) {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
            val bytes = out.toByteArray()
            if (bytes.size <= MAX_FRAME_BYTES) return bytes
        }
        null
    }.getOrNull()

    private fun fingerprint(jpeg: ByteArray): ByteArray? = runCatching {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val small = Bitmap.createScaledBitmap(bmp, 16, 16, true)
        val out = ByteArray(256)
        for (y in 0 until 16) for (x in 0 until 16) {
            val px = small.getPixel(x, y)
            out[y * 16 + x] = ((Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100).toByte()
        }
        out
    }.getOrNull()

    private fun isVisualChange(prev: ByteArray, next: ByteArray): Boolean {
        if (prev.size != next.size || prev.isEmpty()) return true
        var sum = 0
        for (i in prev.indices) sum += abs((prev[i].toInt() and 0xFF) - (next[i].toInt() and 0xFF))
        return (sum / prev.size) >= VISUAL_DIFF_THRESHOLD
    }
}
