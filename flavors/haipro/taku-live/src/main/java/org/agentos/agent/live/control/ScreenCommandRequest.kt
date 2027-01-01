package org.agentos.agent.live.control

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

internal interface ScreenTransport {
    val currentWindowSince: Long?
    /** Available only to an active, authorized session on the main thread. */
    fun overlayHost(): android.accessibilityservice.AccessibilityService?
    fun submitted()
    /** The last text went into a password field. */
    val typedSecret: Boolean get() = false
    /**
     * Throws [org.agentos.agent.live.skydive.SkydiveRejected] when nothing was done or the outcome is visible on screen.
     * [spoiled] is asked while the finger of a tap is already down, and says why it should not count.
     */
    suspend fun command(command: ScreenCommandRequest, spoiled: suspend () -> String? = { null })
    /** [closeUp] also returns that part of the screen in physical pixels, [described] what the apps say about it. */
    suspend fun capture(closeUp: ScreenRect? = null, described: Boolean = false): org.agentos.agent.live.skydive.ScreenFrame
    /** Numbers the pictures and tells which of them are out of date. */
    val fence: FrameFence
    /** What the apps in front say about the screen right now. Null when they do not answer within [millis]. */
    suspend fun outline(millis: Long = 400): ScreenOutline?
    /** From now until [close], [touched] hears of each touch by the user's own hand, with its time since boot. Main thread. */
    fun watch(touched: (Long) -> Unit)
    /** Main thread. */
    fun close()
}

internal class CaptureRejected(val secure: Boolean) : Exception("屏幕采集已拒绝")

data class ScreenPoint(
    val x: Int,
    val y: Int,
)

data class ScreenRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/** An editing command the focused text field carries out itself. */
enum class TextEdit { SELECT_ALL, COPY, CUT, PASTE, UNDO, REDO }

/** One typed request for the system screen controller. */
data class ScreenCommandRequest(
    val method: String,
    val params: JsonObject,
    val gestureMs: Long = 0,
)

object ScreenPrimitives {
    const val TAP_MS = 50L
    const val LONG_PRESS_MS = 1_000
    const val KEYCODE_UP = 19
    const val KEYCODE_DOWN = 20
    const val KEYCODE_LEFT = 21
    const val KEYCODE_RIGHT = 22
    const val KEYCODE_TAB = 61
    const val KEYCODE_ENTER = 66
    const val KEYCODE_BACKSPACE = 67
    const val KEYCODE_FORWARD_DELETE = 112
    const val KEYCODE_MOVE_HOME = 122
    const val KEYCODE_MOVE_END = 123
    const val META_SHIFT = 0x1
    const val META_CTRL = 0x1000
    const val MAX_TEXT = 20_000
    const val GLOBAL_BACK = 1
    const val GLOBAL_HOME = 2

    /** Repeated taps travel as one gesture. Separate gestures each need a new frame and miss the double-tap window. */
    fun tap(
        point: ScreenPoint,
        count: Int = 1,
    ) =
        ScreenCommandRequest(
            "tap",
            buildJsonObject {
                put("x", point.x)
                put("y", point.y)
                if (count != 1) put("count", count)
            },
            gestureMs = TAP_MS,
        )

    fun swipe(
        start: ScreenPoint,
        end: ScreenPoint,
        durationMs: Int,
    ) = ScreenCommandRequest(
        "swipe",
        buildJsonObject {
            put("startX", start.x)
            put("startY", start.y)
            put("endX", end.x)
            put("endY", end.y)
            put("duration", durationMs)
        },
        gestureMs = durationMs.toLong(),
    )

    fun pinch(
        startA: ScreenPoint,
        endA: ScreenPoint,
        startB: ScreenPoint,
        endB: ScreenPoint,
        durationMs: Int,
    ) = ScreenCommandRequest(
        "pinch",
        buildJsonObject {
            put("startAX", startA.x)
            put("startAY", startA.y)
            put("endAX", endA.x)
            put("endAY", endA.y)
            put("startBX", startB.x)
            put("startBY", startB.y)
            put("endBX", endB.x)
            put("endBY", endB.y)
            put("duration", durationMs)
        },
        gestureMs = durationMs.toLong(),
    )

    fun global(id: Int) = ScreenCommandRequest("global", buildJsonObject { put("action", id) })

    fun key(
        code: Int,
        meta: Int = 0,
    ) = ScreenCommandRequest(
        "keyboard/key",
        buildJsonObject {
            put("key_code", code)
            if (meta != 0) put("meta", meta)
        },
    )

    fun edit(action: TextEdit) = ScreenCommandRequest("keyboard/edit", buildJsonObject { put("action", action.name) })

    fun inputCommand(
        text: String,
        clear: Boolean,
    ) = ScreenCommandRequest(
        "keyboard/input",
        buildJsonObject {
            put("base64_text", Base64.encode(text.encodeToByteArray()))
            put("clear", clear)
        },
    )
}
