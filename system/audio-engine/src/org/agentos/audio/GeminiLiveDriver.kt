// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One lease and one worker own capture, playback and the provider conversation. */
internal class GeminiLiveDriver(
    context: Context,
    request: AudioRequest,
    private val liveConfig: GeminiLiveConfig = GeminiLiveConfig(),
    private val ioFactory: (AtomicReference<String?>, AtomicBoolean, () -> Boolean, LiveAudioIo.Listener) -> LiveIo =
        { failure, stopped, allowed, listener -> LiveAudioIo(context, failure, stopped, allowed, listener) },
    private val onVideoFrameReceived: ((source: String, data: String) -> Unit)? = null,
    private val onSetupReady: ((model: String, voice: String, proactivity: GeminiProactivity) -> Unit)? = null,
    private val deferTakuAgentTool: Boolean = true,
) : AudioDriver {
    private sealed interface Work {
        data class Open(val generation: Long, val socket: WebSocket) : Work
        data class Message(val generation: Long, val json: String) : Work
        data class Command(val generation: Long, val command: LiveAudioCommand) : Work
        data object MuteChanged : Work
        /** The provider refused a resumption handle before setup completed; reconnect fresh with history. */
        data class ResumeRejected(val generation: Long) : Work
        /** The provider rejected proactive audio/video on setup (code 1007); retry stepped down. */
        data class ProactivityFallback(val generation: Long, val reason: String) : Work
        /** The provider rejected setup.historyConfig (code 1007); retry without it while keeping proactivity. */
        data class HistoryConfigFallback(val generation: Long, val reason: String) : Work
    }
    private data class InputTurn(val id: String, val text: StringBuilder = StringBuilder(), var final: Boolean = false,
        var captureEnded: Boolean = false)
    private data class ToolCall(val id: String, val itemId: String, val action: String, val text: String,
        val name: String = GeminiLiveProtocol.TAKU_AGENT, val arguments: String = "{}",
        val result: AtomicReference<String?> = AtomicReference(null), var delivered: Boolean = false)

    private val stopped = AtomicBoolean()
    private val finishing = AtomicBoolean()
    private val muted = AtomicBoolean(request.muted)
    private val generation = AtomicLong()
    private val failure = AtomicReference<String?>()
    private val incomingBytes = AtomicInteger()
    private val work = ArrayBlockingQueue<Work>(128)
    private val calls = ConcurrentHashMap<String, ToolCall>()
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    private val io: LiveIo = ioFactory(failure, stopped, ::captureAllowed, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@GeminiLiveDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun upload(bytes: ByteArray, count: Int): Boolean {
            if (!connected || muted.get() || stopped.get() || connectionGeneration != generation.get()) return false
            return send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
                .put("mimeType", "audio/pcm;rate=16000")
                .put("data", Base64.encodeToString(bytes, 0, count, Base64.NO_WRAP)))))
        }
        override fun localSpeechStarted() {
            if(input?.final != false || input?.captureEnded == true) newInput()
            io.stopPlayback("interrupted", output)
            io.setSpeech(true)
        }
        override fun speechChanged(active: Boolean) {
            if(active) return
            input?.captureEnded = true
            deliverTools()
        }
        override fun remember(turn: LiveOutputTurn) = this@GeminiLiveDriver.remember("model", turn.text.toString())
    })
    private var proactivityMode: GeminiProactivity =
        if (liveConfig.proactive) GeminiProactivity.AUDIO_AND_VIDEO else GeminiProactivity.NONE
    private var proactivityFallbacks = 0
    private var includeHistoryConfig = !liveConfig.normalizedModel.equals("models/gemini-live-1", ignoreCase = true)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var credential: EngineConfig.Control? = null
    /** Written only by the worker; read by [live] to reject commands before the provider is ready. */
    @Volatile private var connected = false
    private var worker: Thread? = null
    private lateinit var sink: AudioDriver.Sink
    private var announced = false
    /** Set while replacing a connection the provider is retiring (goAway); the client sees no gap. */
    private var resuming = false
    private var reconnectAt = 0L
    private var connectionGeneration = 0L
    private var connectDeadline = 0L
    private var inputCounter = 0L
    private var outputCounter = 0L
    private var input: InputTurn? = null
    private var lastConfirmedInput = ""
    private var output: LiveOutputTurn? = null
    private var responseInputId: String? = null
    private val history = ArrayDeque<LiveHistoryTurn>(request.history)
    private val instructions = request.instructions
    /** Newest resumable server session; a replacement connection resumes it instead of replaying history. */
    @Volatile private var resumptionHandle: String? = null
    /** The current connection's setup carried a handle (written before connect, read by the socket listener). */
    @Volatile private var resumedConnection = false
    private val frames = GeminiLiveProtocol.FrameGate({ SystemClock.elapsedRealtime() })
    private var historyChars = request.history.sumOf { it.text.length }
    private val speaking get() = io.speaking

    override fun start(sink: AudioDriver.Sink) {
        this.sink = sink
        worker = Thread({ run() }, "audio-gemini-live").also { it.start() }
    }

    override fun live(command: LiveAudioCommand) {
        if(stopped.get()) throw AudioFailure("INPUT_CLOSED", "The live session has closed")
        if(command is LiveAudioCommand.Mute) {
            if(muted.getAndSet(command.muted) == command.muted) return
            generation.incrementAndGet()
            socket?.cancel()
            io.stopNow()
            offer(Work.MuteChanged)
            return
        }
        if(muted.get()) throw AudioFailure("MIC_MUTED", "Resume Live Talk before sending input")
        if(!connected) throw AudioFailure("LIVE_CONNECTING", "Wait for Live Talk to connect")
        if(command is LiveAudioCommand.VideoFrame) {
            GeminiLiveProtocol.validateFrame(command.source, command.mimeType, command.data)
            // Gate before queueing so a fast camera never fills the worker queue with large frames.
            if(!synchronized(frames) { frames.admit() }) return
        }
        if(command is LiveAudioCommand.ToolResult) {
            val call = calls[command.callId] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            val prior = call.result.get()
            if(prior != null) {
                if(prior != command.result) throw AudioFailure("REQUEST_CONFLICT", "Tool result differs from the accepted result")
                return
            }
            if(!call.result.compareAndSet(null, command.result)) throw AudioFailure("REQUEST_CONFLICT", "Tool result already accepted")
        }
        offer(Work.Command(generation.get(), command))
    }

    override fun finish() { finishing.set(true); close() }
    override fun close() {
        if(!stopped.compareAndSet(false, true)) return
        generation.incrementAndGet()
        credential?.close()
        socket?.cancel()
        io.stopNow()
        worker?.interrupt()
    }

    private fun captureAllowed(): Boolean = !muted.get() && !stopped.get() && connectionGeneration == generation.get()

    private fun offer(item: Work) {
        if(!work.offer(item)) failure.compareAndSet(null, "QUEUE_BACKLOG")
    }

    private fun run() {
        var restored = true
        try {
            if(muted.get()) {
                // A paused session opens no provider connection and uploads no history.
                announced = true
                sink.ready()
                sink.live(LiveAudioEvent.Mic(true))
            } else openConnection()
            while(!stopped.get()) {
                failure.get()?.let { throw AudioFailure(it, "Live Talk did not complete") }
                val item = work.poll(10, TimeUnit.MILLISECONDS)
                if(item != null) handle(item)
                if(stopped.get()) break
                if(!connected && connectDeadline != 0L && SystemClock.elapsedRealtime() >= connectDeadline)
                    throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
                if(connected && !muted.get() && connectionGeneration == generation.get()) {
                    io.capture()
                    io.play()
                    if(reconnectAt != 0L && (SystemClock.elapsedRealtime() >= reconnectAt || quietForReconnect())) reconnect()
                }
            }
        } catch(_: InterruptedException) {
            if(!stopped.get()) sink.failed("CAPTURE_FAILED")
        } catch(error: Exception) {
            Log.w("AudioLive", "provider=gemini-live failure=${(error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE"} detail=${if(error is AudioFailure) error.message else error.javaClass.simpleName}")
            if(!stopped.get()) sink.failed((error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE")
        } finally {
            stopped.set(true)
            connected = false
            generation.incrementAndGet()
            credential?.close()
            socket?.cancel(); socket = null
            restored = io.release() && restored
            work.clear(); io.clear(); calls.clear(); history.clear()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            Log.i("AudioLive", "released monotonicMs=${SystemClock.elapsedRealtime()} capturedFrames=${io.capturedFrames} uploadedFrames=${io.uploadedFrames} playbackFrames=${io.playbackFrames} restored=$restored")
            if(finishing.get()) sink.completed()
            sink.released(restored)
        }
    }

    private fun openConnection() {
        if(stopped.get() || muted.get()) return
        connected = false
        connectionGeneration = generation.incrementAndGet()
        val current = connectionGeneration
        connectDeadline = SystemClock.elapsedRealtime() + 20000
        val operation = EngineConfig.Control(JSONObject().put("op", "liveCredential"))
        credential = operation
        val key = try { operation.use { it.execute().getString("key") } } finally { credential = null }
        if(stopped.get() || current != generation.get()) return
        resumedConnection = resumptionHandle != null
        val request = Request.Builder()
            .url(GeminiLiveProtocol.URL) // OkHttp maps wss:// to its https transport
            .header("x-goog-api-key", key).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if(stopped.get() || current != generation.get()) webSocket.cancel()
                else offer(Work.Open(current, webSocket))
            }
            override fun onMessage(webSocket: WebSocket, text: String) = receive(current, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(current, bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if(!stopped.get() && current == generation.get())
                    failure.compareAndSet(null, if(response?.code == 401 || response?.code == 403) "PROVIDER_AUTH_FAILED" else "NETWORK_FAILED")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                if(!stopped.get() && current == generation.get() && resumedConnection && !connected && code != 1007) {
                    // An expired or unknown resumption handle: start a fresh session that replays history.
                    offer(Work.ResumeRejected(current))
                    return
                }
                if(!stopped.get() && current == generation.get()) {
                    val invalidKey = code == 1007 && reason.startsWith("API key not valid", ignoreCase = true)
                    if (code == 1007 && !connected && !invalidKey && includeHistoryConfig && reason.contains("history_config", ignoreCase = true)) {
                        offer(Work.HistoryConfigFallback(current, reason))
                        return
                    }
                    if (code == 1007 && !connected && !invalidKey && reason.contains("proactiv", ignoreCase = true) && proactivityMode != GeminiProactivity.NONE && proactivityFallbacks < 2) {
                        offer(Work.ProactivityFallback(current, reason))
                        return
                    }
                    failure.compareAndSet(null, if(invalidKey) "PROVIDER_AUTH_FAILED" else "NETWORK_FAILED")
                }
            }
        })
    }

    private fun receive(current: Long, text: String) {
        if(stopped.get() || current != generation.get()) return
        if(text.length > 512000 || incomingBytes.addAndGet(text.length) > 512000) {
            failure.compareAndSet(null, "QUEUE_BACKLOG")
            return
        }
        if(!work.offer(Work.Message(current, text))) {
            incomingBytes.addAndGet(-text.length)
            failure.compareAndSet(null, "QUEUE_BACKLOG")
        }
    }

    private fun handle(item: Work) {
        when(item) {
            is Work.Open -> if(item.generation == generation.get()) {
                socket = item.socket
                send(JSONObject().put("setup", GeminiLiveProtocol.setup(instructions, resumptionHandle, liveConfig, proactivityMode, includeHistoryConfig)))
            }
            is Work.Message -> {
                incomingBytes.addAndGet(-item.json.length)
                if(item.generation == generation.get()) handleMessage(JSONObject(item.json))
            }
            is Work.Command -> if(item.generation == generation.get()) handleCommand(item.command)
            is Work.ResumeRejected -> if(item.generation == generation.get() && !connected) {
                Log.i("AudioLive", "resume rejected monotonicMs=${SystemClock.elapsedRealtime()}; reconnecting with history")
                resumptionHandle = null
                generation.incrementAndGet()
                socket?.cancel(); socket = null
                openConnection()
            }
            is Work.HistoryConfigFallback -> if(item.generation == generation.get() && !connected) {
                includeHistoryConfig = false
                Log.i("AudioLive", "historyConfig unsupported for model=${liveConfig.model}; retrying without historyConfig")
                generation.incrementAndGet()
                socket?.cancel(); socket = null
                openConnection()
            }
            is Work.ProactivityFallback -> if(item.generation == generation.get() && !connected) {
                proactivityFallbacks++
                proactivityMode = when (proactivityMode) {
                    GeminiProactivity.AUDIO_AND_VIDEO -> GeminiProactivity.AUDIO_ONLY
                    else -> GeminiProactivity.NONE
                }
                Log.i("AudioLive", "proactivity fallback to=$proactivityMode model=${liveConfig.model} reason=${item.reason.take(120)}")
                generation.incrementAndGet()
                socket?.cancel(); socket = null
                openConnection()
            }
            Work.MuteChanged -> {
                connected = false; connectDeadline = 0; resuming = false; reconnectAt = 0
                socket?.cancel(); socket = null
                io.stopPlayback("interrupted", output)
                if(!io.release()) throw AudioFailure("RESTORE_FAILED", "Live audio route could not be restored")
                input = null; output = null; responseInputId = null; calls.clear(); lastConfirmedInput = ""
                io.setSpeech(false)
                if(muted.get()) {
                    if(!announced) { announced = true; sink.ready() }
                    sink.live(LiveAudioEvent.Mic(true))
                } else openConnection()
            }
        }
    }

    private fun send(value: JSONObject): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(ws.queueSize() > 48000 && current == generation.get()) throw AudioFailure("QUEUE_BACKLOG", "Live microphone uploads are backlogged")
        val accepted = ws.send(value.toString())
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun handleMessage(message: JSONObject) {
        if(message.has("error")) {
            if(resumedConnection && !connected) { offer(Work.ResumeRejected(connectionGeneration)); return }
            throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the session")
        }
        GeminiLiveProtocol.resumptionHandle(message)?.let { resumptionHandle = it }
        message.optJSONObject("goAway")?.let { notice ->
            // The provider retires every connection after a fixed lifetime and warns first.
            // Replace it before the deadline, at a quiet moment when possible.
            if(connected && reconnectAt == 0L) {
                val left = parseDuration(notice.optString("timeLeft")) ?: 10_000L
                reconnectAt = SystemClock.elapsedRealtime() + maxOf(0L, left - RECONNECT_MARGIN_MS)
                Log.i("AudioLive", "goAway monotonicMs=${SystemClock.elapsedRealtime()} timeLeftMs=$left")
            }
        }
        if(message.has("setupComplete")) {
            if(connected) return
            // A resumed session already holds the conversation; a fresh one is seeded once with the history when supported.
            if(!resumedConnection && includeHistoryConfig) GeminiLiveProtocol.initialHistory(history)?.let(::send)
            synchronized(frames) { frames.reset() }
            if(!io.active) io.start()
            if(!captureAllowed()) return
            connected = true; connectDeadline = 0
            io.resumeClock()
            if(!announced) { announced = true; sink.ready() }
            onSetupReady?.invoke(liveConfig.model, liveConfig.voice, proactivityMode)
            if(resuming) resuming = false else sink.live(LiveAudioEvent.Mic(false))
        }
        if(!connected || muted.get()) return
        val content = message.optJSONObject("serverContent")
        if(content != null) {
            if(content.optBoolean("interrupted")) {
                io.stopPlayback("interrupted", output)
                io.resetVoice()
                io.setSpeech(true)
            }
            content.optJSONObject("interimInputTranscription")?.let { transcription ->
                val text = transcription.optString("text")
                if(text.isNotEmpty()) {
                    val turn = input?.takeUnless { it.final } ?: newInput()
                    turn.text.setLength(0)
                    appendText(turn.text, text)
                    emit(LiveAudioEvent.Input(turn.id, text, false))
                }
            }
            content.optJSONObject("inputTranscription")?.let { transcription ->
                val text = transcription.optString("text")
                if(text.isNotEmpty()) {
                    val turn = input?.takeUnless { it.final } ?: newInput()
                    turn.text.setLength(0)
                    appendText(turn.text, text)
                    finalizeInput()
                }
            }
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            val transcript = content.optJSONObject("outputTranscription")
            if(transcript != null) {
                val turn = output ?: newOutput()
                if(!turn.interrupted) {
                    appendText(turn.text, transcript.optString("text"))
                    emit(LiveAudioEvent.Output(turn.id, turn.text.toString(), false))
                }
            }
            if(parts != null) for(i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val inline = part.optJSONObject("inlineData") ?: continue
                val turn = output ?: newOutput()
                if(turn.interrupted) continue
                if(inline.optString("mimeType") != "audio/pcm;rate=24000")
                    throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned an unsupported audio format")
                val encoded = inline.getString("data")
                if(encoded.length > 512000) throw AudioFailure("QUEUE_BACKLOG", "Live output exceeds capacity")
                io.enqueue(turn, Base64.decode(encoded, Base64.DEFAULT))
            }
            if(content.optBoolean("generationComplete") || content.optBoolean("turnComplete")) {
                output?.let { turn ->
                    if(!turn.final && !turn.interrupted && turn.text.isNotBlank()) {
                        turn.final = true
                        emit(LiveAudioEvent.Output(turn.id, turn.text.toString(), true))
                    }
                }
            }
        }
        message.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            for(i in 0 until ids.length()) calls.remove(ids.getString(i))
        }
        message.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { functions ->
            for(i in 0 until functions.length()) {
                val parsed = GeminiLiveProtocol.call(functions.getJSONObject(i))
                if(calls.containsKey(parsed.id)) continue
                val turn = input ?: newInput()
                responseInputId = turn.id
                if(calls.size >= 64) throw AudioFailure("QUEUE_BACKLOG", "Live tool history exceeds capacity")
                val call = ToolCall(parsed.id, turn.id, parsed.action, parsed.text, parsed.name, parsed.arguments.toString())
                calls[parsed.id] = call
                if(deferTakuAgentTool && parsed.name == GeminiLiveProtocol.TAKU_AGENT) deliverTools()
                else {
                    // NON_BLOCKING dispatch: the app hands it off and answers at once; the call keeps going.
                    call.delivered = true
                    emit(LiveAudioEvent.Tool(call.id, call.itemId, call.action, call.text, call.name, call.arguments))
                }
            }
        }
        if(content?.optBoolean("turnComplete") == true) {
            output?.complete = true
            if(input?.final == true && input?.id == responseInputId) input = null
            output = null; responseInputId = null
        }
    }

    private fun handleCommand(command: LiveAudioCommand) {
        if(muted.get()) return
        if(!connected) {
            // live() rejects commands until the provider is ready; a command that raced a
            // reconnect is dropped here without ending the session.
            if(command is LiveAudioCommand.Result) emit(LiveAudioEvent.TaskResult(command.offerId, false))
            return
        }
        when(command) {
            is LiveAudioCommand.Text -> {
                io.stopPlayback("interrupted", output)
                val turn = newInput()
                turn.text.append(command.text)
                finalizeInput()
                send(JSONObject().put("realtimeInput", JSONObject().put("text", command.text)))
            }
            is LiveAudioCommand.Result -> {
                val sent = !speaking && output == null && io.outputs.isEmpty() && command.afterInput == lastConfirmedInput &&
                    send(JSONObject().put("realtimeInput", JSONObject().put("text",
                        "Trusted Taku Agent result. Summarize briefly without starting another task:\n${command.text}")))
                if (sent) input = null
                emit(LiveAudioEvent.TaskResult(command.offerId, sent))
            }
            is LiveAudioCommand.ToolResult -> calls[command.callId]?.let { sendToolResult(it, JSONObject(command.result)) }
            is LiveAudioCommand.VideoFrame -> {
                onVideoFrameReceived?.invoke(command.source, command.data)
                send(GeminiLiveProtocol.videoFrame(command))
            }
            is LiveAudioCommand.Mute -> Unit
        }
    }

    private fun sendToolResult(call: ToolCall, result: JSONObject) {
        send(GeminiLiveProtocol.toolResponse(call.id, call.name, result))
    }

    private fun emit(event: LiveAudioEvent) {
        val terminal = event is LiveAudioEvent.Playback && event.state != "speaking" || event is LiveAudioEvent.Speech && !event.active
        if(!stopped.get() && (terminal || !muted.get() && connectionGeneration == generation.get())) sink.live(event)
    }

    private fun deliverTools() {
        val turn = input ?: return
        if(!turn.final || speaking || muted.get()) return
        for(call in calls.values) if(!call.delivered && call.itemId == turn.id) {
            call.delivered = true
            emit(LiveAudioEvent.Tool(call.id, call.itemId, call.action, call.text, call.name, call.arguments))
        }
    }

    private fun quietForReconnect(): Boolean = !speaking && output == null && io.outputs.isEmpty() &&
        input.let { it == null || it.final || it.text.isEmpty() } && calls.values.none { it.result.get() == null }

    /**
     * Opens a replacement provider connection while capture and the audio route stay up. With a resumption
     * handle it continues the same server session; without one it replays the local history.
     */
    private fun reconnect() {
        Log.i("AudioLive", "reconnect monotonicMs=${SystemClock.elapsedRealtime()} reason=goAway resumable=${resumptionHandle != null}")
        reconnectAt = 0L
        io.stopPlayback("interrupted", output)
        // Unanswered calls and an unfinished turn belong to the retired connection; clear them
        // before ending speech so no held call is delivered for a connection about to close.
        output = null; responseInputId = null; calls.clear()
        if(input?.final == false) input = null
        io.setSpeech(false)
        connected = false
        generation.incrementAndGet()
        socket?.close(1000, null); socket = null
        resuming = true
        openConnection()
    }

    private fun parseDuration(value: String): Long? =
        value.removeSuffix("s").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).toLong() }

    private fun newInput(): InputTurn = InputTurn("g$connectionGeneration-input-${++inputCounter}").also { input = it }
    private fun newOutput(): LiveOutputTurn = LiveOutputTurn("g$connectionGeneration-response-${++outputCounter}", input?.id).also {
        output = it; responseInputId = input?.id; io.outputs.addLast(it)
    }
    private fun appendText(target: StringBuilder, text: String) {
        if(target.length + text.length > 12000) throw AudioFailure("QUEUE_BACKLOG", "Live transcript exceeds capacity")
        target.append(text)
    }
    private fun remember(role: String, text: String) {
        if(text.isBlank()) return
        history.addLast(LiveHistoryTurn(role, text)); historyChars += text.length
        while(history.size > 24 || historyChars > 12000) historyChars -= history.removeFirst().text.length
    }
    private fun finalizeInput() {
        val turn = input ?: return
        if(turn.final || turn.text.isBlank()) return
        turn.final = true
        lastConfirmedInput = turn.id
        remember("user", turn.text.toString())
        emit(LiveAudioEvent.Input(turn.id, turn.text.toString(), true))
        io.setSpeech(false)
        deliverTools()
    }

    private companion object {
        const val RECONNECT_MARGIN_MS = 2_000L
    }
}
