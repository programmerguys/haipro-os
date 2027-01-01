package org.agentos.agent.live.skydive

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.agentos.agent.live.log.Sensitive
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.Trouble
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack.MediaType
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class SkydiveMediaStats(
    val sentFrames: Long?,
    val sentAudioPackets: Long?,
    val hasAudioSignal: Boolean?,
) {
    fun problem(
        listening: Boolean,
        localSignal: Boolean,
    ): String? =
        when {
            sentFrames == 0L -> "No video sent"
            listening && sentAudioPackets == 0L -> "No audio sent"
            listening && !localSignal && hasAudioSignal == false -> "No microphone signal"
            else -> null
        }

    companion object {
        fun from(report: RTCStatsReport): SkydiveMediaStats {
            val items = report.statsMap.values

            fun count(
                kind: String,
                key: String,
            ) = items
                .filter { it.type == "outbound-rtp" && it.members["kind"] == kind }
                .mapNotNull { (it.members[key] as? Number)?.toLong() }
                .takeIf { it.isNotEmpty() }
                ?.sum()
            val energy =
                items.firstNotNullOfOrNull {
                    if (it.type == "media-source" && it.members["kind"] == "audio") it.members["totalAudioEnergy"] as? Number else null
                }
            return SkydiveMediaStats(count("video", "framesSent"), count("audio", "packetsSent"), energy?.let { it.toDouble() > 0 })
        }
    }
}

internal class SkydivePeer(
    private val factory: PeerConnectionFactory,
    private val signaler: SkydiveSignaler,
    private val log: SessionLog,
) : ModelLink {
    private val turns = SkydiveTurns(log)
    private val clock = CaptureClock.shared.also { it.connecting() }

    /** When the first picture was sent. */
    @Volatile private var first = Long.MAX_VALUE
    private val gathered = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()
    private val created = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    override val events = Channel<String>(Channel.UNLIMITED)

    @Volatile override var connected = false
        private set

    @Volatile override var mediaStats: SkydiveMediaStats? = null
        private set

    override fun sampleMedia() {
        if (connected && !closed.get()) {
            connection.getStats { report -> mediaStats = SkydiveMediaStats.from(report) }
        }
    }

    private fun disconnected() {
        connected = false
        val error = SkydiveDisconnected()
        gathered.completeExceptionally(error)
        opened.completeExceptionally(error)
        created.completeExceptionally(error)
        if (events.close(error) && !closed.get()) log.trouble(Trouble.CONNECTION, "the connection was closed or failed")
    }

    private val observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }

            override fun onIceCandidate(candidate: IceCandidate) = Unit

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

            override fun onAddStream(stream: MediaStream) = Unit

            override fun onRemoveStream(stream: MediaStream) = Unit

            override fun onDataChannel(channel: DataChannel) = Unit

            override fun onRenegotiationNeeded() = Unit

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (newState == PeerConnection.PeerConnectionState.FAILED || newState == PeerConnection.PeerConnectionState.CLOSED) {
                    disconnected()
                }
            }
        }

    private val connection =
        factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), observer)
            ?: throw SkydiveFailure("手机无法建立实时连接，请重试。")
    private val source = factory.createVideoSource(true)
    private val track = factory.createVideoTrack("taku-screen", source)
    private val audioSource = factory.createAudioSource(MediaConstraints())
    private val audio = factory.createAudioTrack("taku-audio", audioSource)
    private var channel: DataChannel? = null

    override suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) {
        connection.setAudioPlayout(false)
        listen(false)
        connection.addTransceiver(audio)
        val video =
            connection.addTransceiver(
                track,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
            )
        val codecs =
            factory.getRtpSenderCapabilities(MediaType.MEDIA_TYPE_VIDEO).codecs.filter {
                it.name.equals("rtx", true) || (it.name.equals("H264", true) && it.parameters["packetization-mode"] == "1")
            }
        if (codecs.none { it.name.equals("H264", true) } || video.setCodecPreferences(codecs).isError) {
            throw SkydiveFailure("设备没有可用的 H.264 屏幕编码器。")
        }
        val dc =
            connection.createDataChannel(
                "",
                DataChannel.Init().apply {
                    negotiated = true
                    ordered = true
                    id = 0
                },
            )
        channel = dc
        dc.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit

                override fun onStateChange() {
                    if (closed.get()) return
                    when (dc.state()) {
                        DataChannel.State.OPEN -> {
                            connected = true
                            opened.complete(Unit)
                        }

                        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> {
                            disconnected()
                        }

                        else -> {
                            return
                        }
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val message = bytes.toString(Charsets.UTF_8)
                    val event = runCatching { Json.parseToJsonElement(message) as? JsonObject }.getOrNull()
                    when ((event?.get("type") as? JsonPrimitive)?.content) {
                        "session.created", "error", "session.closed" -> created.complete(Unit)
                    }
                    event?.let(turns::received)
                    events.trySend(message)
                }
            },
        )
        val started = SystemClock.elapsedRealtime()
        val offer = createDescription { connection.createOffer(it, MediaConstraints()) }
        applyDescription { connection.setLocalDescription(it, offer) }
        withTimeoutOrNull(4_000) { gathered.await() }
        val ready = SystemClock.elapsedRealtime()
        val sdp = connection.localDescription?.description ?: throw SkydiveFailure("手机无法建立实时连接，请重试。")
        val answer = signaler.answer(sdp, goal, display, abilities)
        val answered = SystemClock.elapsedRealtime()
        turns.typed(goal)
        applyDescription { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        val linked =
            withTimeout(45_000) {
                opened.await()
                SystemClock.elapsedRealtime().also { created.await() }
            }
        val done = SystemClock.elapsedRealtime()
        Log.i(
            "TakuLive",
            "connected in ${done - started} ms: offer ${ready - started}, service ${answered - ready}, " +
                "media ${linked - answered}, greeting ${done - linked}",
        )
        if (clock.behind() != 0L) Log.i("TakuLive", "WebRTC's clock is ${clock.behind()} ms behind the phone's")
        log.connected(done - started, Sensitive.fingerprint(signaler.instructions(display, abilities)))
        source.capturerObserver.onCapturerStarted(true)
    }

    override fun listen(enabled: Boolean) {
        if (!closed.get()) audio.setEnabled(enabled)
    }

    override fun frame(
        frame: VideoFrame,
        image: Bitmap,
        takenAt: Long,
        closeUp: Boolean,
    ) {
        if (first == Long.MAX_VALUE) first = takenAt
        source.capturerObserver.onFrameCaptured(frame)
    }

    /** Its coordinates are pixels of the picture, whose size it was told at the start. */
    override fun turned(display: SkydiveDisplay) = SkydivePrompts.turned(display)

    override fun phoneTime(captured: Long) = clock.phoneTime(captured, first)

    override fun send(event: String): Boolean {
        (Json.parseToJsonElement(event) as? JsonObject)?.let(turns::sent)
        return channel?.send(DataChannel.Buffer(ByteBuffer.wrap(event.toByteArray()), false)) == true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        channel?.run {
            unregisterObserver()
            close()
            dispose()
        }
        events.close()
        source.capturerObserver.onCapturerStopped()
        connection.close()
        connection.dispose()
        track.dispose()
        source.dispose()
        audio.dispose()
        audioSource.dispose()
    }
}

private suspend fun createDescription(start: (SdpObserver) -> Unit): SessionDescription =
    suspendCancellableCoroutine { continuation ->
        start(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) {
                    continuation.resume(description)
                }

                override fun onSetSuccess() = Unit

                override fun onCreateFailure(error: String?) {
                    continuation.resumeWithException(IllegalStateException(error ?: "Offer creation failed."))
                }

                override fun onSetFailure(error: String?) = Unit
            },
        )
    }

private suspend fun applyDescription(start: (SdpObserver) -> Unit) {
    suspendCancellableCoroutine { continuation ->
        start(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) = Unit

                override fun onSetSuccess() {
                    continuation.resume(Unit)
                }

                override fun onCreateFailure(error: String?) = Unit

                override fun onSetFailure(error: String?) {
                    continuation.resumeWithException(IllegalStateException(error ?: "Session description was rejected."))
                }
            },
        )
    }
}
