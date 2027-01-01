// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Loopback TCP `TAKU_LIVE_IO_V1` adapter implementing [LiveIo] for external wearables (e.g. glasses).
 * Acquires NO phone microphone, speaker, AudioFocus, or AEC resources so it never collides with
 * Bluetooth HFP/A2DP routes owned by the wearable adapter.
 */
internal class ExternalLiveIo(
    private val sessionId: String,
    private val authMeta: JSONObject,
    private val failure: AtomicReference<String?>,
    private val stopped: AtomicBoolean,
    private val allowed: () -> Boolean,
    private val listener: LiveAudioIo.Listener,
    private val onCommand: (LiveAudioCommand) -> Unit,
    private val onControl: (JSONObject) -> Unit,
) : LiveIo {
    private val server: ServerSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
        soTimeout = 10_000
    }
    val port: Int = server.localPort
    val token: String = ExternalLiveWire.toHex(ByteArray(32).also { SecureRandom().nextBytes(it) })

    private val outgoing = ArrayBlockingQueue<Pair<Byte, ByteArray>>(256)
    private val turnSeqs = ConcurrentHashMap<String, Int>()
    private val nextTurnSeq = AtomicInteger(1)
    private val authenticated = AtomicBoolean(false)
    private val geminiReady = AtomicBoolean(false)
    private val readyEvent = AtomicReference<JSONObject?>(null)
    private val released = AtomicBoolean(false)
    @Volatile private var clientSocket: Socket? = null
    private var acceptThread: Thread? = null
    private var writerThread: Thread? = null

    override val outputs = ArrayDeque<LiveOutputTurn>()
    override val active: Boolean get() = authenticated.get() && !released.get()
    @Volatile override var speaking: Boolean = false
        private set
    @Volatile override var capturedFrames: Long = 0L
        private set
    @Volatile override var uploadedFrames: Long = 0L
        private set
    @Volatile override var playbackFrames: Long = 0L
        private set

    init {
        startAcceptLoop()
    }

    private fun startAcceptLoop() {
        acceptThread = Thread({
            var sock: Socket? = null
            try {
                sock = server.accept()
                sock.tcpNoDelay = true
                sock.soTimeout = 5_000
                // Close listening socket immediately after accepting the single authorized peer.
                runCatching { server.close() }
                clientSocket = sock
                val input = BufferedInputStream(sock.getInputStream())
                val authFrame = ExternalLiveWire.readFrame(input)
                if (authFrame == null || authFrame.type != ExternalLiveWire.TYPE_AUTH) {
                    Log.w("AudioExternalLive", "session=$sessionId rejected missing AUTH frame")
                    failure.compareAndSet(null, "EXTERNAL_AUTH_FAILED")
                    return@Thread
                }
                val candidate = authFrame.payload.toString(Charsets.UTF_8).trim()
                if (!ExternalLiveWire.tokensEqual(token, candidate)) {
                    Log.w("AudioExternalLive", "session=$sessionId rejected invalid token")
                    failure.compareAndSet(null, "EXTERNAL_AUTH_FAILED")
                    return@Thread
                }
                sock.soTimeout = 0
                authenticated.set(true)
                val out = BufferedOutputStream(sock.getOutputStream())
                ExternalLiveWire.writeFrame(
                    out,
                    ExternalLiveWire.TYPE_AUTH_OK,
                    authMeta.toString().toByteArray(Charsets.UTF_8),
                )
                startWriterLoop(out, sock)
                readyEvent.get()?.let { pending ->
                    val bytes = pending.toString().toByteArray(Charsets.UTF_8)
                    if (bytes.size <= ExternalLiveWire.MAX_FRAME_BYTES) {
                        outgoing.offer(ExternalLiveWire.TYPE_EVENT_JSON to bytes)
                    }
                }
                readClientLoop(input)
            } catch (_: SocketTimeoutException) {
                if (!stopped.get()) failure.compareAndSet(null, "EXTERNAL_CONNECT_TIMEOUT")
            } catch (e: Exception) {
                if (!stopped.get()) {
                    Log.i("AudioExternalLive", "session=$sessionId socket ended: ${e.javaClass.simpleName}")
                    failure.compareAndSet(null, "EXTERNAL_DISCONNECTED")
                }
            } finally {
                runCatching { server.close() }
                runCatching { sock?.close() }
                if (!stopped.get() && !released.get()) {
                    failure.compareAndSet(null, "EXTERNAL_DISCONNECTED")
                }
            }
        }, "audio-ext-live-io-$sessionId").apply {
            isDaemon = true
            start()
        }
    }

    private fun startWriterLoop(out: BufferedOutputStream, sock: Socket) {
        writerThread = Thread({
            try {
                while (!stopped.get() && !released.get()) {
                    val item = outgoing.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    ExternalLiveWire.writeFrame(out, item.first, item.second)
                }
            } catch (_: Exception) {
                if (!stopped.get()) failure.compareAndSet(null, "EXTERNAL_DISCONNECTED")
            } finally {
                runCatching { sock.close() }
            }
        }, "audio-ext-live-tx-$sessionId").apply {
            isDaemon = true
            start()
        }
    }

    private fun readClientLoop(input: BufferedInputStream) {
        while (!stopped.get() && !released.get()) {
            val frame = ExternalLiveWire.readFrame(input) ?: break
            when (frame.type) {
                ExternalLiveWire.TYPE_PCM_UP -> {
                    if (frame.payload.isEmpty() || frame.payload.size % 2 != 0) continue
                    capturedFrames += frame.payload.size / 2
                    if (geminiReady.get() && allowed()) {
                        try {
                            if (listener.upload(frame.payload, frame.payload.size)) {
                                uploadedFrames += frame.payload.size / 2
                            }
                        } catch (err: AudioFailure) {
                            failure.compareAndSet(null, err.code)
                            return
                        }
                    }
                }
                ExternalLiveWire.TYPE_JPEG_FRAME -> {
                    val (source, jpeg) = runCatching { ExternalLiveWire.decodeJpegPayload(frame.payload) }.getOrNull() ?: continue
                    val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    if (allowed()) {
                        onCommand(LiveAudioCommand.VideoFrame(source, GeminiLiveProtocol.FRAME_MIME, b64))
                    }
                }
                ExternalLiveWire.TYPE_CONTROL_JSON -> {
                    val json = runCatching { JSONObject(frame.payload.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                    onControl(json)
                }
                else -> {
                    Log.w("AudioExternalLive", "session=$sessionId ignoring unknown frame type=${frame.type}")
                }
            }
        }
    }

    fun markReady(event: JSONObject? = null) {
        if (event != null) readyEvent.set(event)
        geminiReady.set(true)
        if (event != null && authenticated.get() && !released.get()) {
            sendEvent(event)
        }
    }

    fun sendEvent(event: JSONObject) {
        if (!authenticated.get() || released.get()) return
        val bytes = event.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size <= ExternalLiveWire.MAX_FRAME_BYTES) {
            outgoing.offer(ExternalLiveWire.TYPE_EVENT_JSON to bytes)
        }
    }

    private fun seqFor(turnId: String): Int = turnSeqs.computeIfAbsent(turnId) { nextTurnSeq.getAndIncrement() }

    override fun start() {
        // Socket is already listening; do NOT claim phone mic/speaker/AEC.
    }

    override fun resumeClock() {}
    override fun resetVoice() {}
    override fun capture() {}

    override fun setSpeech(active: Boolean) {
        if (speaking == active) return
        speaking = active
        listener.emit(LiveAudioEvent.Speech(active))
        listener.speechChanged(active)
    }

    override fun enqueue(turn: LiveOutputTurn, bytes: ByteArray) {
        if (bytes.size % 2 != 0) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live PCM is not aligned")
        if (bytes.isEmpty()) return
        val seq = seqFor(turn.id)
        if (!turn.speaking) {
            turn.speaking = true
            listener.emit(LiveAudioEvent.Playback(turn.id, "speaking"))
        }
        playbackFrames += bytes.size / 2
        val payload = ExternalLiveWire.encodeSeqPayload(seq, bytes)
        if (!outgoing.offer(ExternalLiveWire.TYPE_PCM_DOWN to payload)) {
            Log.w("AudioExternalLive", "session=$sessionId downlink queue full; dropping audio chunk")
        }
    }

    override fun play() {
        // No local AudioTrack playback head: flush TURN_END once Gemini marks the turn complete.
        while (outputs.isNotEmpty()) {
            val turn = outputs.peekFirst()
            if (!turn.complete || turn.pendingBytes != 0) break
            outputs.removeFirst()
            if (!turn.interrupted) {
                if (turn.speaking) {
                    val seq = seqFor(turn.id)
                    outgoing.offer(ExternalLiveWire.TYPE_TURN_END to ExternalLiveWire.encodeSeqPayload(seq))
                    listener.emit(LiveAudioEvent.Playback(turn.id, "stopped"))
                } else {
                    listener.emit(LiveAudioEvent.ResponseDone(turn.id, turn.inputId ?: ""))
                }
                if (turn.final) listener.remember(turn)
            }
            turnSeqs.remove(turn.id)
        }
    }

    override fun stopPlayback(state: String, current: LiveOutputTurn?) {
        for (turn in outputs) {
            turn.pendingBytes = 0
            if (!turn.interrupted) {
                turn.interrupted = true
                if (turn.speaking) {
                    val seq = seqFor(turn.id)
                    outgoing.offer(ExternalLiveWire.TYPE_INTERRUPT to ExternalLiveWire.encodeSeqPayload(seq))
                    listener.emit(LiveAudioEvent.Playback(turn.id, state))
                }
            }
            turnSeqs.remove(turn.id)
        }
        current?.interrupted = true
        outputs.clear()
    }

    override fun stopNow() {
        released.set(true)
        runCatching { server.close() }
        runCatching { clientSocket?.close() }
        writerThread?.interrupt()
    }

    override fun clear() {
        outputs.clear()
        outgoing.clear()
        turnSeqs.clear()
    }

    override fun release(): Boolean {
        stopNow()
        clear()
        return true
    }
}
