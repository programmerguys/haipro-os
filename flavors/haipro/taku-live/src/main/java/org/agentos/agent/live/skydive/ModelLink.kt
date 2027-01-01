package org.agentos.agent.live.skydive

import android.graphics.Bitmap
import kotlinx.coroutines.channels.ReceiveChannel
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.log.SessionLog
import org.webrtc.VideoFrame
import java.io.Closeable

/**
 * One connection to a model. Whatever the service speaks, [events] and [send] use the Skydive vocabulary, so that
 * [SkydiveAgent] checks and executes every model's actions in the same way.
 */
internal interface ModelLink : Closeable {
    val events: ReceiveChannel<String>
    val connected: Boolean
    val mediaStats: SkydiveMediaStats?

    suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    )

    /** The microphone is sent, or not. */
    fun listen(enabled: Boolean)

    /**
     * Both show the same picture and are only valid during the call. [takenAt] is the wall clock before the capture.
     * [closeUp]: part of it is enlarged, because the model asked for a closer look.
     */
    fun frame(
        frame: VideoFrame,
        image: Bitmap,
        takenAt: Long,
        closeUp: Boolean,
    )

    /** What the apps say about their screen is of use now. Asking them takes time, so nobody asks without need. */
    val wantsOutline: Boolean get() = false

    /**
     * About the picture in the next [frame]: the [number] of the state it shows, see
     * [org.agentos.agent.live.control.FrameFence], and what the apps say about it.
     */
    fun scene(
        number: Long,
        outline: ScreenOutline?,
    ) = Unit

    /**
     * The user has begun to use the phone by hand. Whatever the model was doing has to end here. True when the link made
     * it stop, false when there was nothing to stop, null when this link cannot: then the agent tells the model in words.
     */
    fun takenOver(): Boolean? = null

    fun send(event: String): Boolean

    /** The next [frame] is the first of another size. Returns what to tell the model, if it has to know. */
    fun turned(display: SkydiveDisplay): String?

    /** When the service says [captured], by the phone's clock. */
    fun phoneTime(captured: Long): Long = captured

    fun sampleMedia()

    /** The phone is about to speak. Returns once nothing of this link is in the way of that. */
    suspend fun beforeSpeech() = Unit

    /** The phone is about to vibrate, which its own microphone hears. */
    fun vibrating() = Unit

    /** True when the model gets [text] with the result of its action. Otherwise it is drawn into the next frames. */
    fun note(text: String): Boolean = false
}

/** A service that can drive the phone, with the microphone state its links share. */
internal interface ModelBackend {
    val level: MicrophoneLevel
    val gate: SpeechGate
    val microphoneFailed: Boolean

    /** The same microphone, for a recording of the session. Null when another process listens. */
    val sound: SoundTap? get() = null

    /** How old the picture behind a tap may be. */
    val aimedWithinMs: Long get() = 5_000

    /** Its links listen with the Audio Engine, see [Ears]. */
    val sharesVoice: Boolean get() = false

    /** The model follows its own pointer in the frames. */
    val showsPointer: Boolean get() = true

    /** [log] hears what the model was asked, what it answered and what that cost. */
    fun link(
        listening: Boolean,
        log: SessionLog,
    ): ModelLink
}

/** OpenAI's Skydive, with the user's ChatGPT account. */
internal class SkydiveBackend(
    private val factory: ScreenWebRtcFactory,
    private val signaler: SkydiveSignaler,
) : ModelBackend {
    override val level get() = factory.screenLevel
    override val gate get() = factory.speechGate
    override val microphoneFailed get() = factory.screenMicrophoneFailed
    override val sound get() = factory.screenSound

    override fun link(
        listening: Boolean,
        log: SessionLog,
    ) = SkydivePeer(if (listening) factory.listeningScreenFactory else factory.screenFactory, signaler, log)
}
