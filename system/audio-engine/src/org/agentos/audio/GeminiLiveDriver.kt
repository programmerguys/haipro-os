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
internal class GeminiLiveDriver(context: Context, request: AudioRequest) : AudioDriver {
    private sealed interface Work {
        data class Open(val generation: Long, val socket: WebSocket) : Work
        data class Message(val generation: Long, val json: String) : Work
        data class Command(val generation: Long, val command: LiveAudioCommand) : Work
        data object MuteChanged : Work
        /** The provider refused a resumption handle before setup completed; reconnect fresh with history. */
        data class ResumeRejected(val generation: Long) : Work
        /** The provider connection closed or broke; the worker reconnects (transient) or ends the call with the reason. */
        data class Dropped(val generation: Long, val failure: GeminiLiveProtocol.Failure) : Work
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
    /** Credential-free explanation that accompanies the terminal code (close code/reason, HTTP status, exception). */
    private val failureDetail = AtomicReference<String?>()
    private val incomingBytes = AtomicInteger()
    private val work = ArrayBlockingQueue<Work>(128)
    private val calls = ConcurrentHashMap<String, ToolCall>()
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    private val io: LiveAudioIo = LiveAudioIo(context, failure, stopped, ::captureAllowed, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@GeminiLiveDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun upload(bytes: ByteArray, count: Int) = send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", Base64.encodeToString(bytes, 0, count, Base64.NO_WRAP)))))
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
    /** Monotonic times of recent unplanned drops; more than [MAX_DROPS] within [DROP_WINDOW_MS] ends the call. */
    private val drops = ArrayDeque<Long>()
    private var retryAt = 0L
    /** The call reached `setupComplete` at least once (a later drop is a reconnect, not a failed dial). */
    private var everReady = false
    private var setupSentAt = 0L
    /** Bytes of the newest still frame and when it was queued: the upload backlog bound makes room for it. */
    private var frameBytes = 0
    private var frameAt = 0L
    private var framesSent = 0L
    private var framesBackpressured = 0L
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
                failure.get()?.let { throw AudioFailure(it, failureDetail.get() ?: "Live Talk did not complete") }
                val item = work.poll(10, TimeUnit.MILLISECONDS)
                if(item != null) handle(item)
                if(stopped.get()) break
                if(!connected && retryAt != 0L && SystemClock.elapsedRealtime() >= retryAt) { retryAt = 0L; openConnection() }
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
            val code = (error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE"
            val detail = GeminiLiveProtocol.redact(if(error is AudioFailure) error.message.orEmpty() else error.javaClass.simpleName)
            Log.w("AudioLive", "provider=gemini-live failure=$code detail=$detail ready=$everReady")
            if(!stopped.get()) sink.failed(code, detail)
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
            Log.i("AudioLive", "released monotonicMs=${SystemClock.elapsedRealtime()} capturedFrames=${io.capturedFrames} uploadedFrames=${io.uploadedFrames} gatedFrames=${io.gatedFrames} bargeIns=${io.bargeIns} paddedFrames=${io.paddedFrames} playbackFrames=${io.playbackFrames} videoFrames=$framesSent videoBackpressured=$framesBackpressured restored=$restored")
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
        val key = try { operation.use { it.execute().getString("key") } }
            catch(error: AudioFailure) { throw error }
            catch(error: Exception) {
                // The Broker's audio configuration socket is down or refused this process.
                throw AudioFailure("CONFIG_UNAVAILABLE", "Taku's configuration service did not answer (${error.javaClass.simpleName})")
            }
            finally { credential = null }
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
                if(!stopped.get() && current == generation.get()) dropped(current, GeminiLiveProtocol.transportFailure(response?.code, t))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                if(!stopped.get() && current == generation.get()) dropped(current, GeminiLiveProtocol.closeFailure(code, reason))
            }
        })
    }

    private fun dropped(current: Long, reason: GeminiLiveProtocol.Failure) {
        if(!work.offer(Work.Dropped(current, reason))) {
            failureDetail.compareAndSet(null, reason.detail)
            failure.compareAndSet(null, reason.code)
        }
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
                setupSentAt = SystemClock.elapsedRealtime()
                send(JSONObject().put("setup", GeminiLiveProtocol.setup(instructions, resumptionHandle)))
                Log.i("AudioLive", "setupSent monotonicMs=$setupSentAt model=${GeminiLiveProtocol.MODEL} resumed=$resumedConnection history=${history.size}")
            }
            is Work.Dropped -> if(item.generation == generation.get()) providerDropped(item.failure)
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
            Work.MuteChanged -> {
                connected = false; connectDeadline = 0; resuming = false; reconnectAt = 0; retryAt = 0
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

    /**
     * The provider connection ended without being asked to. A transient cause (network blip, provider restart, a
     * close without `goAway`) reconnects at once — resuming the server session when a handle exists, else replaying
     * history — up to [MAX_DROPS] times per [DROP_WINDOW_MS]; anything else ends the call with the provider's reason.
     */
    private fun providerDropped(reason: GeminiLiveProtocol.Failure) {
        val now = SystemClock.elapsedRealtime()
        Log.w("AudioLive", "providerClosed monotonicMs=$now code=${reason.code} detail=${reason.detail} ready=$connected everReady=$everReady resumed=$resumedConnection transient=${reason.transient}")
        val handleRefused = resumedConnection && !connected &&
            reason.code !in setOf("PROVIDER_AUTH_FAILED", "PROVIDER_QUOTA_EXCEEDED", "PROVIDER_MODEL_UNAVAILABLE", "PROVIDER_REGION_UNSUPPORTED")
        if(handleRefused) {
            // An expired or unknown resumption handle: start a fresh session that replays history.
            handle(Work.ResumeRejected(connectionGeneration))
            return
        }
        while(drops.isNotEmpty() && now - drops.peekFirst() > DROP_WINDOW_MS) drops.removeFirst()
        if(!reason.transient || drops.size >= MAX_DROPS) throw AudioFailure(reason.code, reason.detail)
        drops.addLast(now)
        val wasReady = connected
        io.stopPlayback("interrupted", output)
        output = null; responseInputId = null; calls.clear()
        if(input?.final == false) input = null
        io.setSpeech(false)
        connected = false; reconnectAt = 0L
        generation.incrementAndGet()
        socket?.cancel(); socket = null
        // A dropped live call keeps its microphone route; the owner sees no gap beyond the reconnect itself.
        if(wasReady || everReady) resuming = true
        connectDeadline = 0L
        retryAt = now + RETRY_BACKOFF_MS * drops.size
        Log.i("AudioLive", "reconnect monotonicMs=$now reason=${reason.code} attempt=${drops.size} resumable=${resumptionHandle != null}")
    }

    private fun send(value: JSONObject): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        // A still frame in flight is allowed for; beyond it the microphone upload is genuinely behind.
        val allowance = if(SystemClock.elapsedRealtime() - frameAt < FRAME_ALLOWANCE_MS) frameBytes else 0
        if(ws.queueSize() > UPLOAD_BACKLOG_BYTES + allowance && current == generation.get())
            throw AudioFailure("QUEUE_BACKLOG", "Live microphone uploads are backlogged (${ws.queueSize()} bytes waiting)")
        val accepted = ws.send(value.toString())
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun handleMessage(message: JSONObject) {
        if(message.has("error")) {
            if(resumedConnection && !connected) { offer(Work.ResumeRejected(connectionGeneration)); return }
            val error = message.optJSONObject("error")
            val words = listOfNotNull(error?.optString("status")?.takeIf(String::isNotBlank), error?.optString("message")?.takeIf(String::isNotBlank))
            throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the session" +
                words.joinToString(": ").let { if(it.isBlank()) "" else " (${GeminiLiveProtocol.redact(it)})" })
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
            Log.i("AudioLive", "setupComplete monotonicMs=${SystemClock.elapsedRealtime()} latencyMs=${SystemClock.elapsedRealtime() - setupSentAt} resumed=$resumedConnection")
            // A resumed session already holds the conversation; a fresh one is seeded once with the history.
            if(!resumedConnection) GeminiLiveProtocol.initialHistory(history)?.let(::send)
            synchronized(frames) { frames.reset() }
            if(!io.active) io.start()
            if(!captureAllowed()) return
            connected = true; connectDeadline = 0; everReady = true
            io.resumeClock()
            if(!announced) { announced = true; sink.ready() }
            if(resuming) resuming = false else sink.live(LiveAudioEvent.Mic(false))
        }
        if(!connected || muted.get()) return
        val content = message.optJSONObject("serverContent")
        if(content != null) {
            if(content.optBoolean("interrupted")) {
                Log.i("AudioLive", "bargeIn monotonicMs=${SystemClock.elapsedRealtime()} source=provider")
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
            if(transcript != null && transcript.optString("text").isNotEmpty()) {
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
                if(parsed.name == GeminiLiveProtocol.TAKU_AGENT) deliverTools()
                else {
                    // NON_BLOCKING dispatch: the app hands it off and answers at once; the call keeps going.
                    call.delivered = true
                    emit(LiveAudioEvent.Tool(call.id, call.itemId, call.action, call.text, call.name, call.arguments))
                }
            }
        }
        if(content?.optBoolean("turnComplete") == true) {
            Log.i("AudioLive", "turnComplete monotonicMs=${SystemClock.elapsedRealtime()} responseId=${output?.id} outputChars=${output?.text?.length ?: 0} inputChars=${input?.text?.length ?: 0} interrupted=${output?.interrupted ?: false}")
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
                // Frames are best effort: while the link is still flushing earlier input, skip this one.
                val waiting = socket?.queueSize() ?: 0L
                if(waiting > FRAME_QUEUE_LIMIT_BYTES) { framesBackpressured++; return }
                frameBytes = command.data.length + 128; frameAt = SystemClock.elapsedRealtime()
                if(send(GeminiLiveProtocol.videoFrame(command)) && ++framesSent == 1L)
                    Log.i("AudioLive", "firstFrame monotonicMs=$frameAt source=${command.source} base64Bytes=${command.data.length}")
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
        const val MAX_DROPS = 3
        const val DROP_WINDOW_MS = 60_000L
        const val RETRY_BACKOFF_MS = 400L
        /** About one second of base64 PCM JSON. */
        const val UPLOAD_BACKLOG_BYTES = 48_000L
        const val FRAME_QUEUE_LIMIT_BYTES = 16_000L
        const val FRAME_ALLOWANCE_MS = 3_000L
    }
}
