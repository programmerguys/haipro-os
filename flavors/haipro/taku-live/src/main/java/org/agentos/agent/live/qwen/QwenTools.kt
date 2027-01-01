package org.agentos.agent.live.qwen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.skydive.SkydiveDisplay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** What one tool call of the model means on this phone. */
internal sealed interface QwenAction {
    /** Skydive commands for the agent. After [ends] it is the user's turn. */
    data class Run(
        val commands: List<JsonObject>,
        val ends: Boolean = false,
    ) : QwenAction

    data class Wait(
        val millis: Long,
    ) : QwenAction

    data object Done : QwenAction

    /** The model reads [reason] and tries again. */
    data class Refused(
        val reason: String,
    ) : QwenAction
}

/**
 * The one function offered to Qwen, and the translation of its actions into the Skydive commands that the agent already
 * knows how to check and execute. The model counts both axes from 0 to 1000.
 *
 * One function, because its definition is billed again with every answer: with a function for each action it took 1,800
 * tokens, more than everything else in a turn. This and [GUIDE] take 750.
 */
internal class QwenTools(
    /** Changes when the phone is turned. */
    @Volatile var display: SkydiveDisplay,
) {
    /** What the last translation had to read in another way than the tool asks for. */
    var repairs: List<String> = emptyList()
        private set

    private fun repaired(how: String) {
        repairs += how
    }

    /** What a call wants to do. A function that does not exist stands for the action of that name. */
    fun action(
        function: String,
        arguments: String,
    ): String = if (function == FUNCTION) parse(arguments)?.str("action") ?: function else function

    /** [action]: see there. [firstMark]: the first one since the user's request, which replaces those of the request before. */
    fun translate(
        action: String,
        arguments: String,
        firstMark: Boolean = false,
    ): QwenAction {
        repairs = emptyList()
        val args = parse(arguments) ?: return QwenAction.Refused("参数不是完整的 JSON")
        return try {
            args.read(action, firstMark)
        } catch (refused: Refusal) {
            QwenAction.Refused(checkNotNull(refused.message))
        }
    }

    /** For [QwenMemory]: a few words about an action that is being carried out. Never what is typed, it can be a password. */
    fun outline(
        action: String,
        arguments: String,
    ): String {
        val args = parse(arguments) ?: return action
        val text = args.str("text").orEmpty().replace(SPACES, " ").trim()
        return when (action) {
            "type_text" -> "$action（${text.length} 个字）"
            "swipe" -> {
                val (start, end) = runCatching { args.point("point") to args.point("to") }.getOrNull() ?: return action
                val right = end.x - start.x
                val down = end.y - start.y
                action +
                    when {
                        abs(down) < abs(right) -> if (right < 0) "向左" else "向右"
                        else -> if (down < 0) "向上" else "向下"
                    }
            }
            else -> "$action ${text.take(LONGEST_OUTLINE)}".trim()
        }
    }

    /** Of a `say` that was accepted. */
    fun words(arguments: String): String = parse(arguments)?.str("text").orEmpty().replace(SPACES, " ").trim()

    private fun parse(arguments: String) = runCatching { Json.parseToJsonElement(arguments.ifBlank { "{}" }) as JsonObject }.getOrNull()

    private fun JsonObject.read(
        action: String,
        firstMark: Boolean,
    ): QwenAction =
        when (action) {
            "tap" -> one("computer.click") { at(point("point")) }
            "double_tap" ->
                one("computer.click") {
                    at(point("point"))
                    put("count", 2)
                }
            "long_press" ->
                one("computer.click") {
                    at(point("point"))
                    put("button", "right")
                }
            "swipe" -> {
                val from = point("point")
                val to = point("to")
                if (from == to) refuse("point 和 to 是同一个点")
                one("computer.drag") {
                    putJsonObject("from") { at(from) }
                    putJsonObject("to") { at(to) }
                }
            }
            "zoom_in", "zoom_out" -> {
                val at = if ("point" in this) " " + point("point").let { "${it.x},${it.y}" } else ""
                local("zoom ${action.removePrefix("zoom_")}$at")
            }
            "type_text" -> {
                val text = str("text")?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")
                val enter = (this["enter"] as? JsonPrimitive)?.booleanOrNull == true
                QwenAction.Run(listOfNotNull(command("computer.text") { put("text", text) }, key("enter").takeIf { enter }))
            }
            "press_key" -> {
                val key = str("text")?.trim()?.lowercase()
                if (key !in KEYS) refuse("text 只能是 ${KEYS.joinToString()}")
                QwenAction.Run(listOf(key(checkNotNull(key))))
            }
            "open_app" -> local("open " + line())
            in SHAPES -> mark(action, firstMark)
            "clear_marks" -> one("computer.annotations.clear") {}
            "look" -> local("look " + point("point").let { "${it.x},${it.y}" })
            "say" -> local("say " + line(), ends = true)
            "run_task" -> local("task " + (str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")))
            "wait" -> QwenAction.Wait(WAIT_MS)
            "done" -> QwenAction.Done
            "hang_up" -> QwenAction.Run(listOf(command("computer.hangup") {}), ends = true)
            FUNCTION -> refuse("缺少 action")
            else -> refuse("没有 $action 这个 action")
        }

    /** An answer without a tool call: the words still have to reach the user. */
    fun say(text: String): JsonObject = localCommand("say " + text.replace(MARKUP, "").replace(SPACES, " ").trim().take(LONGEST_LINE))

    private fun JsonObject.mark(
        shape: String,
        first: Boolean,
    ): QwenAction {
        val label = (str("text") ?: "").replace(SPACES, " ").trim()
        val area = area()
        if (area == null && (shape != "label" || label.isEmpty())) refuse("缺少 area")
        val commands = mutableListOf<JsonObject>()
        if (first) commands += command("computer.annotations.clear") {}
        if (area != null && shape != "label") {
            val (left, top, right, bottom) = area
            val points =
                when (shape) {
                    "box" -> listOf(left to top, right to top, right to bottom, left to bottom, left to top)
                    "underline" -> listOf(left to bottom, right to bottom)
                    else -> loop(area)
                }
            commands +=
                command("computer.ink") {
                    put("tool", "pen")
                    putJsonArray("points") { points.forEach { (x, y) -> add(buildJsonObject { at(Spot(x, y)) }) } }
                }
        }
        if (label.isNotEmpty()) {
            commands +=
                command("computer.ink") {
                    put("tool", "text1")
                    put("text", label)
                    if (area != null) {
                        val below = area[3] + GAP
                        at(Spot(area[0], if (shape == "label") area[1] else if (below < display.height * 0.88) below else (area[1] - LABEL_HEIGHT).coerceAtLeast(0)))
                    }
                }
        }
        return QwenAction.Run(commands)
    }

    /** A superellipse: it follows a wide row as closely as it does a round button, and passes outside the corners. */
    private fun loop(area: List<Int>): List<Pair<Int, Int>> {
        val (left, top, right, bottom) = area
        val room = 6 + 0.12 * minOf(right - left, bottom - top)
        val rx = (right - left) / 2.0 + room
        val ry = (bottom - top) / 2.0 + room

        fun bend(value: Double) = sign(value) * abs(value).pow(2.0 / LOOP_POWER)
        return (0..LOOP_STEPS).map {
            val angle = 2 * PI * it / LOOP_STEPS - PI / 2
            ((left + right) / 2.0 + rx * bend(cos(angle))).roundToInt().coerceIn(0, display.width - 1) to
                ((top + bottom) / 2.0 + ry * bend(sin(angle))).roundToInt().coerceIn(0, display.height - 1)
        }
    }

    /** The marked area in image pixels: left, top, right, bottom. A single point gets some room around it. */
    private fun JsonObject.area(): List<Int>? {
        val source = this["area"] ?: this["box"] ?: this["bbox"] ?: this["point"] ?: return null
        if ("area" !in this) repaired("other_name_for_area")
        val values = numbers(source)
        plain(source)
        if (values.size == 2) repaired("point_for_area")
        val corners =
            when (values.size) {
                2 -> listOf(values[0] - 50, values[1] - 22, values[0] + 50, values[1] + 22).map { it.coerceIn(0.0, SCALE) }
                4 -> values
                else -> refuse("area 要有四个数 [x1, y1, x2, y2]")
            }
        corners.forEach(::check)
        val (x1, y1, x2, y2) = corners
        return listOf(x(minOf(x1, x2)), y(minOf(y1, y2)), x(maxOf(x1, x2)), y(maxOf(y1, y2)))
    }

    private data class Spot(
        val x: Int,
        val y: Int,
    )

    /**
     * Tolerates every form seen in tests with the real model. Asked for separate axes it often puts the whole point into
     * the first one, and sometimes answers with the box around the target, as it was trained to.
     */
    private fun JsonObject.point(key: String): Spot {
        val source = this[key] ?: if (key == "point") OTHER_POINTS.firstNotNullOfOrNull(::get) else null
        if (key !in this && source != null) repaired("other_name_for_point")
        source?.let(::plain)
        if (source == null && "x" in this) repaired(if ((this["x"] as? JsonPrimitive)?.doubleOrNull == null) "pair_in_x" else "separate_axes")
        val values =
            when {
                source is JsonObject -> source.axes()
                source != null -> numbers(source)
                key == "point" -> axes()
                else -> null
            } ?: refuse("缺少 $key")
        val (x, y) =
            when (values.size) {
                2 -> values[0] to values[1]
                4 -> ((values[0] + values[2]) / 2 to (values[1] + values[3]) / 2).also { repaired("area_for_point") }
                else -> refuse("$key 要有两个数 [x, y]")
            }
        check(x)
        check(y)
        return Spot(x(x), y(y))
    }

    private fun plain(source: JsonElement) {
        when {
            source is JsonObject -> repaired("object_for_array")
            source is JsonPrimitive -> repaired("text_for_array")
            source is JsonArray && source.any { it !is JsonPrimitive } -> repaired("nested_array")
            source is JsonArray && source.any { it is JsonPrimitive && it.isString } -> repaired("text_for_number")
        }
    }

    private fun JsonObject.axes(): List<Double>? {
        val x = this["x"]?.let(::numbers) ?: return null
        if (x.size >= 2) return x.take(2)
        val y = this["y"]?.let(::numbers) ?: return null
        return listOf(x.firstOrNull() ?: return null, y.firstOrNull() ?: return null)
    }

    private fun numbers(source: JsonElement): List<Double> =
        when (source) {
            is JsonArray -> source.flatMap(::numbers)
            is JsonObject -> source.axes() ?: refuse("坐标要写成 [x, y]")
            is JsonPrimitive ->
                source.content.trim('[', ']', '(', ')', ' ').split(',', ' ').filter(String::isNotBlank).map {
                    it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: refuse("坐标不是数字")
                }
        }

    private fun check(value: Double) {
        if (value !in 0.0..SCALE) refuse("坐标超出 0 到 1000")
    }

    private fun x(value: Double) = (value / SCALE * display.width).roundToInt().coerceIn(0, display.width - 1)

    private fun y(value: Double) = (value / SCALE * display.height).roundToInt().coerceIn(0, display.height - 1)

    private fun JsonObject.line() = str("text")?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() }?.take(LONGEST_LINE) ?: refuse("缺少 text")

    private fun JsonObjectBuilder.at(spot: Spot) {
        put("x", spot.x)
        put("y", spot.y)
    }

    private fun key(name: String) = command("computer.press") { put("key", name) }

    private fun local(
        request: String,
        ends: Boolean = false,
    ) = QwenAction.Run(listOf(localCommand(request)), ends)

    /** The phone's own extensions travel as text, see `SkydiveCommands`. */
    private fun localCommand(request: String) = command("computer.text") { put("text", "@taku $request") }

    private fun one(
        type: String,
        fields: JsonObjectBuilder.() -> Unit,
    ) = QwenAction.Run(listOf(command(type, fields)))

    private fun command(
        type: String,
        fields: JsonObjectBuilder.() -> Unit,
    ) = buildJsonObject {
        put("type", type)
        fields()
    }

    private class Refusal(
        reason: String,
    ) : Exception(reason)

    private fun refuse(reason: String): Nothing = throw Refusal(reason)

    companion object {
        private const val FUNCTION = "phone"
        private const val SCALE = 1000.0
        private const val WAIT_MS = 1_500L
        private const val LONGEST_LINE = 990
        private const val LONGEST_OUTLINE = 24
        private const val LOOP_STEPS = 48
        private const val LOOP_POWER = 5.0
        private const val GAP = 12
        private const val LABEL_HEIGHT = 56
        private val SPACES = Regex("\\s+")
        private val MARKUP = Regex("[*_#`>]+")
        private val KEYS = listOf("back", "home", "enter", "backspace", "select_all", "copy", "cut", "paste", "undo")
        val SHAPES = setOf("circle", "box", "underline", "label")

        /** Where else the model has put a point. */
        private val OTHER_POINTS = listOf("from", "position", "area", "box", "bbox")

        private val ACTIONS =
            listOf(
                "tap" to "点按 point。text 写要点的元素。",
                "double_tap" to "双击 point。",
                "long_press" to "长按 point。",
                "swipe" to "从 point 滑到 to。想看下方的内容就向上滑。",
                "zoom_in zoom_out" to "以 point 为中心双指缩放地图、图片或网页。",
                "type_text" to "把 text 原样输入到有光标的输入框。没有光标时先 tap 输入框。enter 为 true 时接着按回车。",
                "press_key" to "按一个键。text 是 ${KEYS.joinToString("、")} 之一。",
                "open_app" to "打开名为 text 的应用，比在桌面上找图标快。",
                "circle box underline" to "在 area 上圈出、画框或画下划线，不出声。text 是旁边的短标签，最多 12 个字。",
                "label" to "只在 area 写字。",
                "clear_marks" to "清除标注。",
                "look" to "放大看 point 附近的小字，下一张画面会附上放大图。",
                "say" to "对用户说 text，一句完整的短话，最多 20 个字，会念出声。说完就轮到用户，所以任务没做完时不要用。",
                "run_task" to "把不需要看屏幕的工作（联网搜索、调研、长任务）交给手机上的后台 Agent。text 是完整的任务说明，包含用户给的所有细节。" +
                    "用户说“后台屏”，或者要边用手机边在应用里查东西，text 以“screen:”开头。用户要 Codex 来做，text 以“codex:”开头；只是谈到 Codex 时不要用。" +
                    "灵动岛会显示进度，不要复述，也不要等。答案稍后会作为消息送到。",
                "wait" to "等屏幕加载，之后会收到新画面。",
                "done" to "已经在最新画面上看到用户的要求完成了，或者不需要做什么。",
                "hang_up" to "用户要求结束会话。",
            )

        /** What each action does, for the instructions. */
        val GUIDE = ACTIONS.joinToString("\n", "工具 $FUNCTION 的 action\n") { (names, use) -> "- ${names.replace(" ", "、")}：$use" }

        /** An explicit pair. Separate x and y parameters came back as arrays in every test. */
        private fun JsonObjectBuilder.numbers(
            name: String,
            form: String,
        ) = putJsonObject(name) {
            put("type", "array")
            putJsonObject("items") { put("type", "integer") }
            put("description", form)
        }

        val DEFINITIONS =
            buildJsonArray {
                addJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", FUNCTION)
                        put("description", "操作手机、在屏幕上标注，或对用户说话。")
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("action") {
                                    put("type", "string")
                                    putJsonArray("enum") { ACTIONS.flatMap { it.first.split(' ') }.forEach { add(it) } }
                                }
                                putJsonObject("text") { put("type", "string") }
                                numbers("point", "[x, y]")
                                numbers("to", "[x, y]")
                                numbers("area", "[x1, y1, x2, y2]")
                                putJsonObject("enter") { put("type", "boolean") }
                            }
                            putJsonArray("required") { add("action") }
                        }
                    }
                }
            }
    }
}
