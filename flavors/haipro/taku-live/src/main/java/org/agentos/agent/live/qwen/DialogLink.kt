package org.agentos.agent.live.qwen

import android.graphics.Bitmap
import android.util.Log
import androidx.core.graphics.scale
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.Trouble
import org.agentos.agent.live.skydive.MicrophoneLevel
import org.agentos.agent.live.skydive.ModelLink
import org.agentos.agent.live.skydive.SkydiveFailure
import org.agentos.agent.live.skydive.SkydiveMediaStats
import org.agentos.agent.live.skydive.SkydiveSession
import org.webrtc.VideoFrame
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** The way between the agent and a [QwenDialog]. What is behind the dialog is up to the service. */
internal abstract class DialogLink(
    private val level: MicrophoneLevel,
    protected val log: SessionLog,
) : ModelLink {
    protected val closed = AtomicBoolean()

    final override val events = Channel<String>(Channel.UNLIMITED)

    @Volatile final override var connected = false
        protected set

    @Volatile final override var mediaStats: SkydiveMediaStats? = null
        private set

    /** Set before [connected]. */
    @Volatile protected lateinit var dialog: QwenDialog
    private var frames = 0L

    /** The apps were asked for what is in the next frame. */
    @Volatile private var described = false

    /** Belong to the next frame. */
    private var number = 0L
    private var outline: ScreenOutline? = null

    /** What the microphone has recorded since it was first turned on. */
    protected abstract val heardBlocks: Long

    /** The phone is about to make a noise of its own. */
    protected abstract fun hold()

    /** From the dialog to the service. */
    protected abstract fun tell(event: JsonObject)

    protected open fun ask(question: QwenDialog.Question) = Unit

    /** The picture for the model, and a smaller one that will do when [outline] tells the rest. */
    protected abstract fun picture(
        image: Bitmap,
        closeUp: Boolean,
        outline: ScreenOutline?,
    ): Pair<ByteArray, ByteArray?>

    /** Called once. */
    protected abstract fun shut()

    protected val wire =
        object : QwenDialog.Wire {
            override fun send(event: JsonObject) = tell(event)

            override fun question(question: QwenDialog.Question) = ask(question)

            override fun deliver(event: JsonObject) {
                hold()
                events.trySend(event.toString())
            }

            override fun fail(reason: String) {
                log.trouble(Trouble.ANSWER, reason)
                broken(reason)
            }

            override fun log(line: String) {
                Log.i(TAG, line)
            }
        }

    protected open fun broken(reason: String) {
        connected = false
        events.close(SkydiveFailure(reason))
    }

    final override val wantsOutline get() = dialog.wantsPicture.also { described = it }

    final override fun scene(
        number: Long,
        outline: ScreenOutline?,
    ) {
        this.number = number
        this.outline = outline
    }

    final override fun takenOver() = dialog.takenOver()

    final override fun frame(
        frame: VideoFrame,
        image: Bitmap,
        takenAt: Long,
        closeUp: Boolean,
    ) {
        frames++
        dialog.tick()
        // The user typed something while this one was being taken. The next one comes with a list of its controls.
        if (!dialog.wantsPicture || !described) return
        val buffer = frame.buffer as VideoFrame.I420Buffer
        val sketch = ScreenSketch(buffer.dataY, buffer.strideY, buffer.width, buffer.height)
        val (full, small) = picture(image, closeUp, outline)
        dialog.picture(ScreenPicture(full, sketch, takenAt, number, outline, small))
    }

    /** In the first of [qualities] that takes no more than [most] bytes, or else in the last one. */
    protected fun Bitmap.jpeg(
        size: Pair<Int, Int>,
        qualities: List<Int>,
        most: Int = Int.MAX_VALUE,
    ): ByteArray {
        val small = scale(size.first, size.second)
        val out = ByteArrayOutputStream(128 * 1024)
        for (quality in qualities) {
            out.reset()
            small.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= most) break
        }
        if (small !== this) small.recycle()
        return out.toByteArray()
    }

    /** What the agent says in the Skydive vocabulary. */
    final override fun send(event: String): Boolean {
        if (!connected) return false
        val message = Json.parseToJsonElement(event) as JsonObject
        when (message.str("type")) {
            "computer.command.results" -> {
                hold()
                dialog.results(message)
            }
            "input.text.append" -> {
                wire.deliver(
                    buildJsonObject {
                        put("type", "input.accepted")
                        put("client_event_id", message.str("event_id"))
                    },
                )
                val text = message.str("text").orEmpty()
                dialog.typed(text, byUser = !text.startsWith(SkydiveSession.BACKGROUND_AGENT))
            }
        }
        return true
    }

    final override fun vibrating() = hold()

    final override fun note(text: String): Boolean {
        dialog.note(text)
        return true
    }

    final override fun sampleMedia() {
        mediaStats = SkydiveMediaStats(frames, heardBlocks, level.hasSignal)
    }

    final override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected = false
        events.close()
        shut()
    }

    protected companion object {
        const val TAG = "TakuLive"
    }
}
