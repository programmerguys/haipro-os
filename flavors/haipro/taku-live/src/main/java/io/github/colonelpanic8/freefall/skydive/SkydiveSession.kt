package io.github.colonelpanic8.freefall.skydive

import io.github.colonelpanic8.freefall.control.ScreenCommandRequest
import io.github.colonelpanic8.freefall.control.ScreenPoint
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** One fixed mapping for a session. Rotation or folding requires a new offer and cursor. */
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
    /** The "@ff" requests sent through computer.text. */
    val localActions: Boolean = false,
    /** Replies can be spoken aloud. */
    val speech: Boolean = false,
)

fun interface SkydiveSignaler {
    suspend fun answer(
        offer: String,
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ): String
}

/** Brief visual cue rendered on the click-through overlay when Skydive performs a touch action. */
sealed interface InputVisual {
    data class Tap(
        val at: ScreenPoint,
        val longPress: Boolean = false,
    ) : InputVisual

    data class Swipe(
        val start: ScreenPoint,
        val end: ScreenPoint,
        val durationMs: Int,
    ) : InputVisual

    data class Pinch(
        val startA: ScreenPoint,
        val endA: ScreenPoint,
        val startB: ScreenPoint,
        val endB: ScreenPoint,
        val durationMs: Int,
        val zoomIn: Boolean,
    ) : InputVisual
}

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

    /** Text can still be delivered in Freefall when the overlay is unavailable. */
    val overlayProblem: String? get() = "Taku Live 面板已打开".takeIf { visibleSinceMillis == null }

    /** Service status labels are independent of positioned ink. */
    suspend fun showLabel(text: String?) {}

    /** Latest reply for clients with a dedicated reply surface. */
    suspend fun showReply(text: String?) {}

    /** Brief local notice shown over the target app when a session stops unexpectedly. */
    suspend fun showStopReason(reason: String) {}

    /** Say [text] aloud. Returns why it was not spoken, or null. */
    suspend fun speak(text: String): String? = "Speech is unavailable."

    /** Throws [SkydiveRejected] when the app cannot be opened. */
    suspend fun openApp(name: String): Unit = throw SkydiveRejected("opening apps is unavailable")

    /** Throws [SkydiveRejected] when the task was not handed over. Its answer arrives through [notices]. */
    suspend fun startTask(prompt: String): Unit = throw SkydiveRejected("no background agent is available")

    /** Only accepts a local submission. The actual render receipt follows through [notices]. */
    suspend fun startScene(text: String): Unit = throw SkydiveRejected("Taku Live Studio is unavailable")

    /** Magnify the area around [at] in the next frames the model receives. */
    fun look(at: ScreenPoint) {}

    /** Show [text] to the model in the next frames. The service accepts no reason with a failed command. */
    fun note(text: String) {}

    /** Optional visual touch feedback on the click-through layer. */
    suspend fun showInput(visual: InputVisual) {}

    /** A pointer action needs an image captured after the previous input was delivered. */
    val frameAfterInput: Boolean get() = true
    val requiresFrameTime: Boolean get() = false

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

    private companion object {
        val NO_NOTICES = Channel<String>()
    }
}

open class SkydiveFailure(
    message: String,
) : Exception(message)

class SkydiveRejected(
    val reason: String,
) : IllegalArgumentException(reason)

class SkydiveDisconnected : SkydiveFailure("Taku Live 已断开。")
