package org.agentos.agent.live.skydive

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenPoint

/** How the pictures map to the screen. Another one takes over when the phone is turned, see [ScreenTurn]. */
data class SkydiveDisplay(
    val width: Int,
    val height: Int,
    val screenWidth: Int,
    val screenHeight: Int,
) {
    init {
        require(width > 0 && height > 0 && screenWidth > 0 && screenHeight > 0)
    }
}

/** What this phone adds to the service's own commands. The model is only told about what is really there. */
data class SkydiveAbilities(
    /** The "@taku" requests sent through computer.text. */
    val localActions: Boolean = false,
    /** Replies can be spoken aloud. */
    val speech: Boolean = false,
)

/** The phone was turned, or unfolded. */
class ScreenTurn(
    val display: SkydiveDisplay,
    /** Wall clock. Pictures from before are of the old size. */
    val at: Long,
    /** For a model that has to be told. */
    val words: String?,
)

fun interface SkydiveSignaler {
    suspend fun answer(
        offer: String,
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ): String

    /** What the model is told at the start. */
    fun instructions(
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ): String = ""
}

/** Brief visual cue rendered on the click-through overlay when Skydive performs a touch action. */
sealed interface InputVisual {
    /** Every place the fingers come by, in physical pixels. */
    val points: List<ScreenPoint>

    /** What the model aimed at. */
    val from: ScreenPoint get() = ScreenPoint(points.sumOf { it.x } / points.size, points.sumOf { it.y } / points.size)

    data class Tap(
        val at: ScreenPoint,
        val longPress: Boolean = false,
    ) : InputVisual {
        override val points get() = listOf(at)
    }

    data class Swipe(
        val start: ScreenPoint,
        val end: ScreenPoint,
        val durationMs: Int,
    ) : InputVisual {
        override val points get() = listOf(start, end)
        override val from get() = start
    }

    data class Pinch(
        val startA: ScreenPoint,
        val endA: ScreenPoint,
        val startB: ScreenPoint,
        val endB: ScreenPoint,
        val durationMs: Int,
        val zoomIn: Boolean,
    ) : InputVisual {
        override val points get() = listOf(startA, startB, endA, endB)
    }
}

/** Something that only the user may decide. */
class SkydiveQuestion(
    val title: String,
    /** In the words of whoever asks. */
    val detail: String?,
    val yes: String,
    val no: String,
    /** What it is about, in image pixels. */
    val at: ScreenPoint,
    /** How long the user has. */
    val millis: Long,
    /** The user has agreed in advance, in the settings: it is a yes when the time is up, and can be stopped until then. */
    val auto: Boolean = false,
)

/** [yes] is null when the user did not answer in time, unless the question was [SkydiveQuestion.auto]. */
class SkydiveDecision(
    val question: SkydiveQuestion,
    val yes: Boolean?,
)

/** A live Skydive screen session. */
interface SkydiveSession {
    val backend: String
    val events: ReceiveChannel<String>

    val abilities: SkydiveAbilities get() = SkydiveAbilities()

    /** Text for the model that did not come from the user, such as a background agent's answer. */
    val notices: ReceiveChannel<String> get() = NO_NOTICES

    /** Why the user cannot be heard, or null while the microphone is streaming. */
    val microphoneProblem: String? get() = "This session has no microphone."

    /** A locally observed problem delivering the screen or microphone to the service. */
    val streamProblem: String? get() = null

    /** Null pauses commands until the target app is visible and has supplied a frame. */
    val visibleSinceMillis: Long? get() = 0L

    /**
     * The screen is being shared. Unlike [visibleSinceMillis] this stays true between an input and the
     * frame that shows its result, which is when a batch such as tap, type, Enter continues.
     */
    val sharing: Boolean get() = visibleSinceMillis != null

    /** Text can still be delivered in the panel when the overlay is unavailable. */
    val overlayProblem: String? get() = "Taku Live 面板已打开".takeIf { visibleSinceMillis == null }

    /** Service status labels are independent of positioned ink. */
    suspend fun showLabel(text: String?) {}

    /** Latest reply for clients with a dedicated reply surface. */
    suspend fun showReply(text: String?) {}

    /** Brief local notice shown over the target app when a session stops unexpectedly. */
    suspend fun showStopReason(reason: String) {}

    /**
     * Ask the user on the screen, in place of an earlier question. The answer comes through [decisions]. The model's own taps
     * must not reach the question. False when it cannot be shown.
     */
    suspend fun ask(question: SkydiveQuestion): Boolean = false

    /** Take the question away. No answer follows. */
    suspend fun unask() {}

    val decisions: ReceiveChannel<SkydiveDecision> get() = NO_DECISIONS

    /** The user has agreed in the settings to whatever the service's safety check stops. */
    val approvesInAdvance: Boolean get() = false

    /** Say [text] aloud. Returns why it was not spoken, or null. */
    suspend fun speak(text: String): String? = "Speech is unavailable."

    /** Throws [SkydiveRejected] when the app cannot be opened. */
    suspend fun openApp(name: String): Unit = throw SkydiveRejected("opening apps is unavailable")

    /** Throws [SkydiveRejected] when the task was not handed over. Its answer arrives through [notices]. */
    suspend fun startTask(
        prompt: String,
        route: TaskRoute,
    ): Unit = throw SkydiveRejected("no background agent is available")

    /** Magnify the area around [at] in the next frames the model receives. */
    fun look(at: ScreenPoint) {}

    /** Show [text] to the model in the next frames. The service accepts no reason with a failed command. */
    fun note(text: String) {}

    /** The shared screen has another size from now on. Comes before the first picture of that size. */
    val turns: ReceiveChannel<ScreenTurn> get() = NO_TURNS

    /** The user's own touches on the shared screen, as milliseconds since boot. */
    val touches: ReceiveChannel<Long> get() = NO_TOUCHES

    /** See [ModelLink.takenOver]. */
    fun takenOver(): Boolean? = null

    /** Tell the user that their touch has stopped the model. */
    suspend fun showTakenOver() {}

    /**
     * Why an action that was decided on the picture taken at [captureMillis] may no longer touch [at], or null while that
     * place still looks the way it did. For the model and for the log.
     */
    suspend fun late(
        captureMillis: Long,
        at: ScreenPoint,
    ): String? = null

    /** Optional visual touch feedback on the click-through layer. */
    suspend fun showInput(visual: InputVisual) {}

    /** A pointer action needs an image captured after the previous input was delivered. */
    val frameAfterInput: Boolean get() = true
    val requiresFrameTime: Boolean get() = false

    /** How old the picture behind a pointer action may be. Other actions get three times as long. */
    val aimedWithinMs: Long get() = 5_000

    /** When the service says [captured], by the phone's clock. */
    fun phoneTime(captured: Long): Long = captured

    /** Returns why nothing was drawn, or null once the mark is on screen. */
    suspend fun draw(ink: SkydiveInk): String? = "Drawing is unavailable."

    suspend fun connect(goal: String): SkydiveDisplay

    suspend fun stream()

    fun send(event: String): Boolean

    fun moveCursor(
        x: Int,
        y: Int,
    )

    suspend fun perform(command: ScreenCommandRequest)

    suspend fun close()

    companion object {
        /** Begins every background agent's answer in [notices]. The prompts name it. */
        const val BACKGROUND_AGENT = "[Background agent]"
        private val NO_NOTICES = Channel<String>()
        private val NO_TOUCHES = Channel<Long>()
        private val NO_DECISIONS = Channel<SkydiveDecision>()
        private val NO_TURNS = Channel<ScreenTurn>()
    }
}

open class SkydiveFailure(
    message: String,
) : Exception(message)

open class SkydiveRejected(
    val reason: String,
) : IllegalArgumentException(reason)

/** What the finger met was no longer what the model had seen. */
class SkydiveLate(
    reason: String,
) : SkydiveRejected(reason)

class SkydiveDisconnected : SkydiveFailure("Taku Live 已断开。")
