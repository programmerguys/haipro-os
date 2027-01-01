package org.agentos.agent.live.skydive

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.control.ScreenPrimitives
import org.agentos.agent.live.control.TextEdit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Text a model types that starts with this is a command for the phone. Text from anywhere else must not carry it. */
internal const val LOCAL_COMMAND = "@taku"

internal sealed interface ScreenCommand {
    data class Draw(
        val ink: SkydiveInk,
    ) : ScreenCommand

    data class Input(
        val command: ScreenCommandRequest,
        val detail: String,
        val visual: InputVisual? = null,
        val kind: String? = null,
    ) : ScreenCommand

    data class Wait(
        val millis: Long,
    ) : ScreenCommand

    data object Move : ScreenCommand

    /** The model has finished acting on a request. The session stays open. */
    data object Finished : ScreenCommand

    data object Hangup : ScreenCommand

    /** The model wants the user to decide before it goes on. */
    data class Confirm(
        val title: String?,
        val detail: String?,
        /** How long the user has to decide. */
        val millis: Long?,
    ) : ScreenCommand

    data object CancelConfirm : ScreenCommand

    /** Magnify the part of the screen around [at], in image pixels, in the frames the model receives. */
    data class Look(
        val at: ScreenPoint,
    ) : ScreenCommand

    data class Open(
        val app: String,
    ) : ScreenCommand

    data class Say(
        val text: String,
    ) : ScreenCommand

    /** Hand work to an agent in the background. */
    data class Task(
        val prompt: String,
        val route: TaskRoute = TaskRoute.PHONE,
    ) : ScreenCommand
}

/**
 * Translate desktop Skydive commands in transmitted video pixels into Android screen primitives.
 * An [IllegalArgumentException] rejects one command and leaves the session running.
 */
internal class SkydiveCommands(
    private val display: SkydiveDisplay,
    private val localActions: Boolean = false,
) {
    private val ink = SkydiveInkDecoder(display)
    private var cursor = ScreenPoint(display.width / 2, display.height / 2)
    private var dragStart: ScreenPoint? = null
    private val held = linkedSetOf<String>()

    fun releaseModifiers() = held.clear()

    val x get() = cursor.x
    val y get() = cursor.y

    val heldModifiers: List<String> get() = held.toList()

    fun discardDrag() {
        dragStart = null
    }

    /** Commands aimed at coordinates are only valid for a frame captured after the last input. */
    fun needsFrame(command: JsonObject): Boolean =
        when (command.str("type")) {
            in POINTER_COMMANDS -> true
            // Letting go of a key touches nothing.
            "computer.release" -> dragStart != null
            else -> localVerb(command)?.startsWith("zoom") == true
        }

    /** Goes by a name, wherever the user is. No picture can be too old for that. */
    fun isOpen(command: JsonObject): Boolean = localVerb(command) == "open"

    /** Speech is a reply, not an action: like ink, it does not depend on what happened to the commands before it. */
    fun isSpeech(command: JsonObject): Boolean = localVerb(command) == "say"

    private fun localVerb(command: JsonObject): String? {
        if (command.str("type") != "computer.text") return null
        return command.str("text")?.let(::localAction)?.let(::verb)
    }

    fun parse(command: JsonObject): ScreenCommand =
        with(command) {
            val type = str("type")
            if (type.isSkydiveDrawing()) {
                return if (type?.endsWith(".clear") == true) clearInk() else ScreenCommand.Draw(ink.decode(this))
            }
            val modifiers = held + modifiers(this["modifiers"])
            if (modifiers.isNotEmpty() && type !in CHORDS && type !in UNAFFECTED) throw SkydiveRejected("a modifier key is held")
            when (type) {
                "computer.move" -> {
                    require("x" in this || "y" in this)
                    cursor = point(this, cursor)
                    ScreenCommand.Move
                }

                "computer.click" -> {
                    cursor = optionalPoint(this, cursor)
                    val count = (this["count"] ?: this["clicks"])?.let { (it as? JsonPrimitive)?.intOrNull ?: invalid() } ?: 1
                    val button = if ("button" in this) str("button") ?: invalid() else "left"
                    val point = screen(cursor)
                    when (button) {
                        "left" -> {
                            require(count in 1..3)
                            ScreenCommand.Input(
                                ScreenPrimitives.tap(point, count),
                                (if (count == 1) "Tap" else "Tap $count times") + " (${point.x}, ${point.y})",
                                visual = InputVisual.Tap(point),
                            )
                        }

                        "right" -> {
                            require(count == 1)
                            ScreenCommand.Input(
                                ScreenPrimitives.swipe(point, point, ScreenPrimitives.LONG_PRESS_MS),
                                "Long press",
                                visual = InputVisual.Tap(point, longPress = true),
                            )
                        }

                        else -> {
                            invalid()
                        }
                    }
                }

                "computer.drag" -> {
                    require("button" !in this || str("button") == "left")
                    val start = if ("from" in this) explicitPoint(obj("from") ?: invalid(), cursor) else cursor
                    if ("to" !in this && "x" !in this && "y" !in this) {
                        screen(start)
                        dragStart = start
                        cursor = start
                        ScreenCommand.Move
                    } else {
                        discardDrag()
                        val end = explicitPoint(if ("to" in this) obj("to") ?: invalid() else this, start)
                        drag(start, end)
                    }
                }

                "computer.hold" -> {
                    val key = (str("key") ?: str("button") ?: invalid()).lowercase()
                    require(key.isNotBlank() && key !in OTHER_BUTTONS)
                    if (key == "left") {
                        screen(cursor)
                        dragStart = cursor
                    } else {
                        held += key.takeIf { it in MODIFIERS } ?: throw SkydiveRejected("only modifier keys can be held")
                    }
                    ScreenCommand.Move
                }

                "computer.release" -> {
                    val key = (str("key") ?: str("button"))?.lowercase()
                    if (key == null) held.clear() else held -= key
                    val start = dragStart?.takeIf { key == null || key == "left" } ?: return ScreenCommand.Move
                    discardDrag()
                    if (start == cursor) ScreenCommand.Move else drag(start, cursor)
                }

                "computer.scroll" -> {
                    val dx = (this["dx"] ?: this["delta_x"])?.number() ?: 0.0
                    val dy = (this["dy"] ?: this["delta_y"] ?: this["y"])?.number() ?: 0.0
                    require(dx != 0.0 || dy != 0.0)
                    val (sx, ex) = scroll(x, dx, display.width)
                    val (sy, ey) = scroll(y, dy, display.height)
                    val startPoint = screen(ScreenPoint(sx, sy))
                    val endPoint = screen(ScreenPoint(ex, ey))
                    ScreenCommand.Input(
                        ScreenPrimitives.swipe(startPoint, endPoint, 300),
                        "Scroll",
                        visual = InputVisual.Swipe(startPoint, endPoint, 300),
                    )
                }

                "computer.text" -> {
                    val value = str("text") ?: invalid()
                    // Text is text even while a modifier was left down. A single character with Cmd or Ctrl is a shortcut.
                    localAction(value)?.let(::local)
                        ?: if (value.length == 1 && modifiers.any { it != "shift" }) key(value, modifiers) else text(value)
                }

                "computer.press" -> {
                    val character = str("character")
                    if (!character.isNullOrEmpty() && modifiers.isEmpty()) {
                        text(character)
                    } else {
                        key(character?.takeIf(String::isNotEmpty) ?: str("key") ?: invalid(), modifiers)
                    }
                }

                "computer.hotkey" -> {
                    val keys =
                        (this["keys"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: invalid() }
                            ?: (str("name") ?: invalid()).let { if ('+' in it && it.length > 1) it.split('+') else listOf(it) }
                    require(keys.isNotEmpty() && keys.none(String::isBlank))
                    key(keys.last().trim(), modifiers + modifiers(JsonArray(keys.dropLast(1).map(::JsonPrimitive))))
                }

                "computer.sleep", "computer.wait" -> {
                    val duration = this["ms"]?.number() ?: (this["duration"] ?: this["seconds"])?.number()?.times(1000) ?: 250.0
                    require(duration >= 0.0 && duration.isFinite())
                    ScreenCommand.Wait(duration.toLong())
                }

                "computer.inspect" -> {
                    cursor = optionalPoint(this, cursor)
                    ScreenCommand.Look(cursor)
                }

                "computer.confirm.cancel" -> {
                    ScreenCommand.CancelConfirm
                }

                "computer.stop" -> {
                    ScreenCommand.Finished
                }

                "computer.hangup" -> {
                    ScreenCommand.Hangup
                }

                "computer.confirm" -> {
                    // It may point at what it means.
                    cursor = optionalPoint(this, cursor)
                    val words = CONFIRM_WORDS.mapNotNull { str(it)?.trim()?.takeIf(String::isNotEmpty) }.distinctBy(String::lowercase)
                    ScreenCommand.Confirm(words.firstOrNull(), words.drop(1).joinToString("\n").ifEmpty { null }, this["ms"]?.number()?.takeIf { it.isFinite() && it > 0 }?.toLong())
                }

                else -> {
                    invalid()
                }
            }
        }

    /** The request after "@taku", or null for text meant for the focused field. */
    private fun localAction(value: String): String? {
        val trimmed = value.trim()
        if (!localActions || !trimmed.startsWith(LOCAL_COMMAND, ignoreCase = true)) return null
        val request = trimmed.drop(LOCAL_COMMAND.length)
        return request.trim().takeIf { request.isEmpty() || request.first().isWhitespace() }
    }

    private fun verb(request: String) = request.takeWhile { !it.isWhitespace() }.lowercase()

    private fun local(request: String): ScreenCommand {
        val verb = verb(request)
        val rest = request.drop(verb.length).trim()

        fun argument(
            limit: Int,
            missing: String,
        ): String {
            if (rest.isEmpty()) throw SkydiveRejected(missing)
            if (rest.length > limit) throw SkydiveRejected("@taku $verb is limited to $limit characters")
            return rest
        }
        return when (verb) {
            "open" -> ScreenCommand.Open(argument(80, "@taku open needs an app name"))
            "say" -> ScreenCommand.Say(argument(1_000, "@taku say needs the words to speak"))
            "task" -> {
                val (route, prompt) = TaskRoute.of(argument(ScreenPrimitives.MAX_TEXT, "@taku task needs a prompt"))
                if (prompt.isEmpty()) throw SkydiveRejected("@taku task needs a prompt")
                ScreenCommand.Task(prompt, route)
            }
            "look" -> {
                if (rest.isNotEmpty()) {
                    val point = rest.trim('(', ')').split(',', ' ').filter(String::isNotBlank).map { it.toDoubleOrNull() }
                    if (point.size != 2) throw SkydiveRejected("@taku look needs one x,y point")
                    cursor = imagePoint(point[0], point[1]) ?: throw SkydiveRejected("off-screen @taku look point")
                }
                ScreenCommand.Look(cursor)
            }
            else -> zoom(request.lowercase())
        }
    }

    private fun imagePoint(
        x: Double?,
        y: Double?,
    ): ScreenPoint? {
        if (x == null || y == null || x < 0.0 || x >= display.width || y < 0.0 || y >= display.height) return null
        return ScreenPoint(x.roundToInt().coerceAtMost(display.width - 1), y.roundToInt().coerceAtMost(display.height - 1))
    }

    private fun zoom(body: String): ScreenCommand.Input {
        val (zoomIn, rest) =
            when {
                body == "zoom in" || body.startsWith("zoom in ") -> true to body.removePrefix("zoom in").trim()
                body == "zoom-in" || body.startsWith("zoom-in ") -> true to body.removePrefix("zoom-in").trim()
                body == "zoom out" || body.startsWith("zoom out ") -> false to body.removePrefix("zoom out").trim()
                body == "zoom-out" || body.startsWith("zoom-out ") -> false to body.removePrefix("zoom-out").trim()
                else -> throw SkydiveRejected("unknown @taku command")
            }
        val tokens =
            rest
                .replace(',', ' ')
                .replace('(', ' ')
                .replace(')', ' ')
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
        val numbers = mutableListOf<Double>()
        var scale: PinchScale? = null
        for (token in tokens) {
            when (token) {
                "small" -> {
                    if (scale != null) throw SkydiveRejected("duplicate @taku zoom size")
                    scale = PinchScale.SMALL
                }

                "medium" -> {
                    if (scale != null) throw SkydiveRejected("duplicate @taku zoom size")
                    scale = PinchScale.MEDIUM
                }

                "large" -> {
                    if (scale != null) throw SkydiveRejected("duplicate @taku zoom size")
                    scale = PinchScale.LARGE
                }

                else -> {
                    val number = token.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw SkydiveRejected("unsupported @taku zoom argument")
                    numbers += number
                }
            }
        }
        val centerImage =
            when (numbers.size) {
                0 -> {
                    ScreenPoint(display.width / 2, display.height / 2)
                }

                2 -> {
                    imagePoint(numbers[0], numbers[1]) ?: throw SkydiveRejected("off-screen @taku zoom center")
                }

                else -> {
                    throw SkydiveRejected("invalid @taku zoom coordinates")
                }
            }
        return pinch(zoomIn, centerImage, scale ?: PinchScale.MEDIUM)
    }

    private fun pinch(
        zoomIn: Boolean,
        centerImage: ScreenPoint,
        scale: PinchScale,
    ): ScreenCommand.Input {
        discardDrag()
        cursor = centerImage
        val rawCenter = screen(centerImage)
        val marginX = (display.screenWidth * 0.06).roundToInt().coerceAtLeast(24).coerceAtMost(display.screenWidth / 4)
        val marginY = (display.screenHeight * 0.06).roundToInt().coerceAtLeast(24).coerceAtMost(display.screenHeight / 4)
        val safeLeft = marginX
        val safeRight = (display.screenWidth - marginX).coerceAtLeast(safeLeft + 1)
        val safeTop = marginY
        val safeBottom = (display.screenHeight - marginY).coerceAtLeast(safeTop + 1)
        val safeW = (safeRight - safeLeft).toDouble()
        val safeH = (safeBottom - safeTop).toDouble()
        val base = minOf(display.screenWidth, display.screenHeight).toDouble()
        val maxDiag = hypot(safeW, safeH)
        val outerSpan = (base * scale.outerFraction).coerceAtMost(maxDiag * 0.95)
        val innerSpan = (base * INNER_SPAN_FRACTION).coerceAtMost(outerSpan * 0.75)
        val halfOuter = outerSpan / 2.0
        val halfInner = innerSpan / 2.0

        var cx = rawCenter.x.coerceIn(safeLeft, safeRight)
        var cy = rawCenter.y.coerceIn(safeTop, safeBottom)
        val availX = minOf(cx - safeLeft, safeRight - cx).toDouble()
        val availY = minOf(cy - safeTop, safeBottom - cy).toDouble()

        val (ux, uy) =
            when {
                availX >= halfOuter * SQRT_HALF && availY >= halfOuter * SQRT_HALF -> {
                    SQRT_HALF to -SQRT_HALF
                }

                hypot(availX, availY) >= halfOuter -> {
                    val len = hypot(availX, availY)
                    (availX / len) to (-availY / len)
                }

                safeH / 2.0 >= halfOuter && availX < availY -> {
                    0.0 to -1.0
                }

                safeW / 2.0 >= halfOuter && availY < availX -> {
                    1.0 to 0.0
                }

                else -> {
                    (safeW / maxDiag) to (-safeH / maxDiag)
                }
            }

        val extX = (halfOuter * abs(ux)).roundToInt()
        val extY = (halfOuter * abs(uy)).roundToInt()
        cx = if (safeLeft + extX <= safeRight - extX) cx.coerceIn(safeLeft + extX, safeRight - extX) else (safeLeft + safeRight) / 2
        cy = if (safeTop + extY <= safeBottom - extY) cy.coerceIn(safeTop + extY, safeBottom - extY) else (safeTop + safeBottom) / 2

        val innerA =
            ScreenPoint(
                (cx - halfInner * ux).roundToInt().coerceIn(safeLeft, safeRight),
                (cy - halfInner * uy).roundToInt().coerceIn(safeTop, safeBottom),
            )
        val innerB =
            ScreenPoint(
                (cx + halfInner * ux).roundToInt().coerceIn(safeLeft, safeRight),
                (cy + halfInner * uy).roundToInt().coerceIn(safeTop, safeBottom),
            )
        val outerA =
            ScreenPoint(
                (cx - halfOuter * ux).roundToInt().coerceIn(safeLeft, safeRight),
                (cy - halfOuter * uy).roundToInt().coerceIn(safeTop, safeBottom),
            )
        val outerB =
            ScreenPoint(
                (cx + halfOuter * ux).roundToInt().coerceIn(safeLeft, safeRight),
                (cy + halfOuter * uy).roundToInt().coerceIn(safeTop, safeBottom),
            )

        val startA = if (zoomIn) innerA else outerA
        val endA = if (zoomIn) outerA else innerA
        val startB = if (zoomIn) innerB else outerB
        val endB = if (zoomIn) outerB else innerB
        val label = if (zoomIn) "Zoom in" else "Zoom out"
        return ScreenCommand.Input(
            command = ScreenPrimitives.pinch(startA, endA, startB, endB, scale.durationMs),
            detail = "$label ($cx, $cy)",
            visual = InputVisual.Pinch(startA, endA, startB, endB, scale.durationMs, zoomIn),
            kind = "pinch",
        )
    }

    private fun text(value: String): ScreenCommand.Input {
        require(value.isNotEmpty())
        if (value.length > ScreenPrimitives.MAX_TEXT) throw SkydiveRejected("text is limited to ${ScreenPrimitives.MAX_TEXT} characters at a time")
        return ScreenCommand.Input(ScreenPrimitives.inputCommand(value, clear = false), "Type text")
    }

    fun clearInk() = ScreenCommand.Draw(ink.clear())

    fun label(text: String): SkydiveInk = ink.label(text)

    private fun drag(
        start: ScreenPoint,
        end: ScreenPoint,
    ): ScreenCommand.Input {
        val startScreen = screen(start)
        val endScreen = screen(end)
        val swipe = ScreenPrimitives.swipe(startScreen, endScreen, 350)
        cursor = end
        return ScreenCommand.Input(swipe, "Drag", visual = InputVisual.Swipe(startScreen, endScreen, 350))
    }

    /** The service drives a Mac, so Cmd, Ctrl and Option all appear. Android text fields know Ctrl and Shift. */
    private fun modifiers(source: JsonElement?): Set<String> {
        if (source == null) return emptySet()
        return (source as? JsonArray ?: invalid()).mapTo(linkedSetOf()) { item ->
            val name = (item as? JsonPrimitive)?.content?.trim()?.lowercase() ?: invalid()
            name.takeIf { it in MODIFIERS } ?: throw SkydiveRejected("unknown modifier key")
        }
    }

    private fun key(
        raw: String,
        modifiers: Set<String> = emptySet(),
    ): ScreenCommand.Input {
        val name = raw.lowercase()
        val command = modifiers.any { it in COMMAND_KEYS }
        val control = modifiers.any { it in CONTROL_KEYS }
        val option = modifiers.any { it in OPTION_KEYS }
        val shift = "shift" in modifiers
        val editorKey = EDITOR_KEYS[name]
        if (modifiers.isEmpty()) {
            when (name) {
                "escape", "esc", "back" -> return ScreenCommand.Input(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_BACK), "Back")
                "show_desktop", "home", "spotlight", "spotlight_window" -> {
                    return ScreenCommand.Input(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_HOME), "Home")
                }
                "space" -> return text(" ")
            }
            EDIT_NAMES[name]?.let { return edit(it) }
            if (editorKey != null) return ScreenCommand.Input(ScreenPrimitives.key(editorKey), name.replaceFirstChar(Char::uppercase))
            return if (raw.length == 1) text(raw) else invalid()
        }
        val shiftMeta = if (shift) ScreenPrimitives.META_SHIFT else 0
        val horizontal = editorKey == ScreenPrimitives.KEYCODE_LEFT || editorKey == ScreenPrimitives.KEYCODE_RIGHT
        val vertical = editorKey == ScreenPrimitives.KEYCODE_UP || editorKey == ScreenPrimitives.KEYCODE_DOWN
        val toStart = editorKey == ScreenPrimitives.KEYCODE_LEFT || editorKey == ScreenPrimitives.KEYCODE_UP
        val edge = if (toStart) ScreenPrimitives.KEYCODE_MOVE_HOME else ScreenPrimitives.KEYCODE_MOVE_END
        val letter = raw.singleOrNull()?.lowercaseChar()
        val pressed =
            when {
                // Ctrl stays a key: text fields know the same shortcuts, and in a terminal Ctrl+C interrupts.
                command && !control && !option && letter != null && letter in EDIT_LETTERS -> {
                    return edit(if (letter == 'z' && shift) TextEdit.REDO else EDIT_LETTERS.getValue(letter))
                }
                command && horizontal -> ScreenPrimitives.key(edge, shiftMeta)
                command && vertical -> ScreenPrimitives.key(edge, shiftMeta or ScreenPrimitives.META_CTRL)
                // Option moves by word on a Mac. Ctrl does the same here.
                option && !command && !control && (horizontal || editorKey == ScreenPrimitives.KEYCODE_BACKSPACE) -> {
                    ScreenPrimitives.key(checkNotNull(editorKey), shiftMeta or ScreenPrimitives.META_CTRL)
                }
                option -> null
                command || control -> {
                    val code = editorKey ?: letter?.let { if (it in 'a'..'z') 29 + (it - 'a') else if (it in '0'..'9') 7 + (it - '0') else null }
                    // Cmd+Tab and the like switch windows on a Mac.
                    code?.takeIf { it != ScreenPrimitives.KEYCODE_TAB }?.let { ScreenPrimitives.key(it, shiftMeta or ScreenPrimitives.META_CTRL) }
                }
                editorKey != null -> ScreenPrimitives.key(editorKey, shiftMeta)
                letter != null -> return text(raw.uppercase())
                else -> null
            } ?: throw SkydiveRejected("this key combination does nothing on a phone")
        return ScreenCommand.Input(pressed, (modifiers + name).joinToString("+"))
    }

    private fun edit(action: TextEdit) =
        ScreenCommand.Input(ScreenPrimitives.edit(action), action.name.lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase))

    private fun screen(point: ScreenPoint) =
        ScreenPoint(
            (point.x.toLong() * display.screenWidth / display.width).toInt(),
            (point.y.toLong() * display.screenHeight / display.height).toInt(),
        )

    private fun scroll(
        at: Int,
        delta: Double,
        size: Int,
    ): Pair<Int, Int> {
        if (delta == 0.0) return at to at
        val distance = abs(delta).coerceIn(size * 0.1, size * 0.65).roundToInt()
        val low = (at - distance / 2).coerceIn(size / 10, size - size / 10 - distance)
        // Negative wheel delta moves down the page, so the finger swipes up.
        return if (delta < 0) low + distance to low else low to low + distance
    }

    private fun optionalPoint(
        command: JsonObject,
        base: ScreenPoint,
    ): ScreenPoint = if ("x" in command || "y" in command) explicitPoint(command, base) else base

    private fun explicitPoint(
        command: JsonObject,
        base: ScreenPoint,
    ): ScreenPoint {
        require("x" in command && "y" in command)
        return point(command, base)
    }

    private fun point(
        command: JsonObject,
        base: ScreenPoint,
    ) = ScreenPoint(
        axis(command["x"], base.x, display.width),
        axis(command["y"], base.y, display.height),
    )

    private fun axis(
        value: JsonElement?,
        previous: Int,
        size: Int,
    ): Int {
        if (value == null) return previous
        val number =
            if (value is JsonObject) {
                require(("absolute" in value) != ("relative" in value))
                value["absolute"]?.number() ?: (previous + value.getValue("relative").number()).coerceIn(0.0, size - 1.0)
            } else {
                value.number()
            }
        require(number >= 0 && number < size)
        return number.roundToInt().coerceAtMost(size - 1)
    }

    private fun JsonElement.number(): Double = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: invalid()

    private fun invalid(): Nothing = throw IllegalArgumentException("Unsupported or incomplete gesture")

    private enum class PinchScale(
        val outerFraction: Double,
        val durationMs: Int,
    ) {
        SMALL(0.65, 300),
        MEDIUM(0.87, 350),
        LARGE(1.11, 400),
    }

    private companion object {
        /** Android ignores two fingers closer than 27 mm, which is 0.42 of the width of a phone. */
        const val INNER_SPAN_FRACTION = 0.44
        val SQRT_HALF = sqrt(0.5)
        val OTHER_BUTTONS = setOf("right", "middle")
        val POINTER_COMMANDS = setOf("computer.click", "computer.scroll", "computer.drag")
        val CHORDS = setOf("computer.text", "computer.press", "computer.hotkey", "computer.hold", "computer.release")

        /** The service does not document where a request for a confirmation says what it is about. The title comes first. */
        val CONFIRM_WORDS = listOf("title", "message", "text", "question", "prompt", "description", "reason", "action")

        /** A held key changes nothing about these. */
        val UNAFFECTED =
            setOf(
                "computer.move", "computer.wait", "computer.sleep", "computer.inspect", "computer.stop", "computer.hangup",
                "computer.confirm", "computer.confirm.cancel",
            )
        val COMMAND_KEYS = setOf("cmd", "command", "super", "meta", "win")
        val CONTROL_KEYS = setOf("ctrl", "control")
        val OPTION_KEYS = setOf("alt", "option")
        val MODIFIERS = COMMAND_KEYS + CONTROL_KEYS + OPTION_KEYS + "shift"
        val EDIT_LETTERS =
            mapOf(
                'a' to TextEdit.SELECT_ALL, 'c' to TextEdit.COPY, 'x' to TextEdit.CUT,
                'v' to TextEdit.PASTE, 'z' to TextEdit.UNDO, 'y' to TextEdit.REDO,
            )
        val EDIT_NAMES = TextEdit.entries.associateBy { it.name.lowercase() }
        val EDITOR_KEYS =
            mapOf(
                "return" to ScreenPrimitives.KEYCODE_ENTER, "enter" to ScreenPrimitives.KEYCODE_ENTER,
                "delete" to ScreenPrimitives.KEYCODE_BACKSPACE, "backspace" to ScreenPrimitives.KEYCODE_BACKSPACE,
                "forward_delete" to ScreenPrimitives.KEYCODE_FORWARD_DELETE, "tab" to ScreenPrimitives.KEYCODE_TAB,
                "up" to ScreenPrimitives.KEYCODE_UP, "arrowup" to ScreenPrimitives.KEYCODE_UP,
                "down" to ScreenPrimitives.KEYCODE_DOWN, "arrowdown" to ScreenPrimitives.KEYCODE_DOWN,
                "left" to ScreenPrimitives.KEYCODE_LEFT, "arrowleft" to ScreenPrimitives.KEYCODE_LEFT,
                "right" to ScreenPrimitives.KEYCODE_RIGHT, "arrowright" to ScreenPrimitives.KEYCODE_RIGHT,
                "end" to ScreenPrimitives.KEYCODE_MOVE_END,
            )
    }
}
