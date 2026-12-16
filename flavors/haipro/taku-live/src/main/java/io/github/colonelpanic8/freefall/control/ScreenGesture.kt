package io.github.colonelpanic8.freefall.control

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.math.abs

/** Only the gestures, keys and navigation actions emitted by the screen command translator. */
internal sealed interface ScreenGesture {
    /** Aimed at coordinates, so it is only valid for the frame it was decided on. */
    sealed interface Touch : ScreenGesture

    /** Goes to the focused text field, wherever that is. */
    sealed interface Keyboard : ScreenGesture

    data class Tap(val x: Int, val y: Int, val durationMs: Long, val count: Int = 1) : Touch

    data class Swipe(
        val startX: Int,
        val startY: Int,
        val endX: Int,
        val endY: Int,
        val durationMs: Long,
    ) : Touch {
        /** A scroll has to stop where the finger does: rows that fly past are never in a frame the model sees. A drag may fling. */
        val settles get() = durationMs == SCROLL_MS.toLong()
    }

    data class Pinch(
        val startA: ScreenPoint,
        val endA: ScreenPoint,
        val startB: ScreenPoint,
        val endB: ScreenPoint,
        val durationMs: Long,
    ) : Touch

    data class Type(val text: String) : Keyboard

    data class Key(val code: Int, val meta: Int = 0) : Keyboard

    data class Edit(val action: TextEdit) : Keyboard

    object Home : ScreenGesture

    object Back : ScreenGesture

    companion object {
        private const val SCROLL_MS = 300
        private const val DRAG_MS = 350
        private val EDITOR_KEYS = setOf(
            ScreenPrimitives.KEYCODE_UP, ScreenPrimitives.KEYCODE_DOWN, ScreenPrimitives.KEYCODE_LEFT, ScreenPrimitives.KEYCODE_RIGHT,
            ScreenPrimitives.KEYCODE_TAB, ScreenPrimitives.KEYCODE_ENTER, ScreenPrimitives.KEYCODE_BACKSPACE,
            ScreenPrimitives.KEYCODE_FORWARD_DELETE, ScreenPrimitives.KEYCODE_MOVE_HOME, ScreenPrimitives.KEYCODE_MOVE_END,
        )
        /** KEYCODE_0..9 and KEYCODE_A..Z, only together with Ctrl. Without it they are text. */
        private val SHORTCUT_KEYS = (7..16) + (29..54)

        fun parse(command: ScreenCommandRequest, width: Int, height: Int): ScreenGesture? {
            if (width <= 0 || height <= 0) return null
            val params = command.params
            val ms = command.gestureMs
            return when (command.method) {
                "tap" -> {
                    val count = if ("count" in params) params.integer("count")?.takeIf { it in 2..3 } ?: return null else 1
                    if (params.size != (if (count == 1) 2 else 3) || ms != ScreenPrimitives.TAP_MS) return null
                    val x = params.coordinate("x", width) ?: return null
                    val y = params.coordinate("y", height) ?: return null
                    Tap(x, y, ms, count)
                }
                "swipe" -> {
                    if (params.size != 5) return null
                    val duration = params.integer("duration") ?: return null
                    if (ms != duration.toLong()) return null
                    val x0 = params.coordinate("startX", width) ?: return null
                    val y0 = params.coordinate("startY", height) ?: return null
                    val x1 = params.coordinate("endX", width) ?: return null
                    val y1 = params.coordinate("endY", height) ?: return null
                    // Freefall represents a long press as a stationary one-second swipe.
                    if (x0 == x1 && y0 == y1) {
                        if (duration != ScreenPrimitives.LONG_PRESS_MS) return null
                        Tap(x0, y0, ms)
                    } else {
                        if (duration != SCROLL_MS && duration != DRAG_MS) return null
                        Swipe(x0, y0, x1, y1, ms)
                    }
                }
                "pinch" -> {
                    if (params.size != 9 || ms != params.integer("duration")?.toLong()) return null
                    // The only speeds emitted by SkydiveCommands.PinchScale.
                    if (ms != 300L && ms != 350L && ms != 400L) return null
                    val startA = params.point("startA", width, height) ?: return null
                    val endA = params.point("endA", width, height) ?: return null
                    val startB = params.point("startB", width, height) ?: return null
                    val endB = params.point("endB", width, height) ?: return null
                    if (!isZoom(startA, endA, startB, endB)) return null
                    Pinch(startA, endA, startB, endB, ms)
                }
                "global" -> {
                    if (params.size != 1 || ms != 0L) return null
                    when (params.integer("action")) {
                        ScreenPrimitives.GLOBAL_HOME -> Home
                        ScreenPrimitives.GLOBAL_BACK -> Back
                        else -> null
                    }
                }
                "keyboard/input" -> {
                    if (params.size != 2 || ms != 0L || params["clear"] != JsonPrimitive(false)) return null
                    val encoded = (params["base64_text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                    val text = runCatching { Base64.decode(encoded).decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                    text?.takeIf { it.length in 1..ScreenPrimitives.MAX_TEXT }?.let(::Type)
                }
                "keyboard/key" -> {
                    val meta = if ("meta" in params) params.integer("meta")?.takeIf { it != 0 } ?: return null else 0
                    if (params.size != (if (meta == 0) 1 else 2) || ms != 0L) return null
                    if (meta and (ScreenPrimitives.META_SHIFT or ScreenPrimitives.META_CTRL).inv() != 0) return null
                    val code = params.integer("key_code") ?: return null
                    val shortcut = meta and ScreenPrimitives.META_CTRL != 0 && code in SHORTCUT_KEYS
                    if (code in EDITOR_KEYS || shortcut) Key(code, meta) else null
                }
                "keyboard/edit" -> {
                    if (params.size != 1 || ms != 0L) return null
                    val name = (params["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    TextEdit.entries.firstOrNull { it.name == name }?.let(::Edit)
                }
                else -> null
            }
        }

        private fun JsonObject.point(name: String, width: Int, height: Int): ScreenPoint? {
            val x = coordinate("${name}X", width) ?: return null
            val y = coordinate("${name}Y", height) ?: return null
            return ScreenPoint(x, y)
        }

        /** A zoom changes span about a fixed midpoint without crossing, panning or rotating. */
        private fun isZoom(startA: ScreenPoint, endA: ScreenPoint, startB: ScreenPoint, endB: ScreenPoint): Boolean {
            if (startA == endA || startB == endB) return false
            // Opposite points are rounded independently. The doubled center can differ by one pixel.
            if (abs(startA.x.toLong() + startB.x - endA.x - endB.x) > 1L ||
                abs(startA.y.toLong() + startB.y - endA.y - endB.y) > 1L
            ) return false
            val sx = startB.x.toLong() - startA.x
            val sy = startB.y.toLong() - startA.y
            val ex = endB.x.toLong() - endA.x
            val ey = endB.y.toLong() - endA.y
            if (sx * ex + sy * ey <= 0L || sx * sx + sy * sy == ex * ex + ey * ey) return false
            // Collinear spans have zero cross product before rounding each span component by up to 1 px.
            return abs(sx * ey - sy * ex) <= abs(sx) + abs(sy) + abs(ex) + abs(ey)
        }

        private fun JsonObject.coordinate(name: String, limit: Int): Int? =
            integer(name)?.takeIf { it < limit }

        /** No string coercion, signs, decimals, exponents, leading zeroes or narrowing overflow. */
        private fun JsonObject.integer(name: String): Int? {
            val value = this[name] as? JsonPrimitive ?: return null
            if (value.isString || value.content.length !in 1..10) return null
            val number = value.content.toIntOrNull() ?: return null
            return number.takeIf { it >= 0 && it.toString() == value.content }
        }
    }
}
