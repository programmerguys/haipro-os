package org.agentos.agent.live.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenOutline.Element
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.qwen.QwenTools

/** The arguments of the one function that [QwenTools] knows, from what the model writes in the form of [LocalPrompt]. */
internal object LocalAction {
    /** The finger's way, from 0 to 1000. */
    private val WAYS =
        mapOf(
            "up" to listOf(500, 720, 500, 300),
            "down" to listOf(500, 300, 500, 720),
            "left" to listOf(850, 500, 150, 500),
            "right" to listOf(150, 500, 850, 500),
        )
    val directions get() = WAYS.keys

    /** An action and the control that it meets, if there is one. */
    class Aimed(
        val arguments: JsonObject,
        val target: Element? = null,
    ) {
        val name = arguments.str("action").orEmpty()
    }

    /** Null for an answer that is not complete. */
    fun read(
        answer: String,
        outline: ScreenOutline?,
    ): Aimed? {
        val action = runCatching { Json.parseToJsonElement(answer) as JsonObject }.getOrNull() ?: return null
        val name = action.str("action") ?: return null
        if (name == "swipe") return action.str("direction").takeIf { it in directions }?.let { Aimed(swipe(it)) }
        val (x, y) = listOf("x", "y").map { (action[it] as? JsonPrimitive)?.intOrNull }
        if (x == null || y == null) return Aimed(action).takeUnless { name in AIMED }
        val label = action.str("text").orEmpty()
        val hit = outline?.at(ScreenPoint(x * outline.width / SCALE, y * outline.height / SCALE))
        // It names what it means better than it finds it.
        if (name == "circle") {
            val meant = outline?.named(label) ?: hit
            if (outline == null || meant == null) return Aimed(circle(listOf(x - 60, y - 25, x + 60, y + 25), label))
            return Aimed(circle(meant, outline, label), meant)
        }
        return Aimed(
            call(name) {
                numbers("point", x, y)
                text(hit?.name.orEmpty())
            },
            hit,
        )
    }

    fun tap(
        target: Element,
        outline: ScreenOutline,
    ) = call("tap") {
        numbers("point", target.point.x * SCALE / outline.width, target.point.y * SCALE / outline.height)
        text(target.name)
    }

    fun swipe(direction: String): JsonObject {
        val (x1, y1, x2, y2) = WAYS.getValue(direction)
        return call("swipe") {
            numbers("point", x1, y1)
            numbers("to", x2, y2)
        }
    }

    fun circle(
        target: Element,
        outline: ScreenOutline,
        label: String = target.name.substringBefore(' '),
    ) = target.box.run { circle(listOf(left * SCALE / outline.width, top * SCALE / outline.height, right * SCALE / outline.width, bottom * SCALE / outline.height), label) }

    private fun circle(
        area: List<Int>,
        label: String,
    ) = call("circle") {
        numbers("area", *area.map { it.coerceIn(0, SCALE) }.toIntArray())
        text(label)
    }

    fun say(words: String) = call("say") { text(words) }

    val DONE = call("done") {}

    fun call(
        action: String,
        fields: JsonObjectBuilder.() -> Unit,
    ) = buildJsonObject {
        put("action", action)
        fields()
    }

    fun JsonObjectBuilder.text(text: String) = put("text", text)

    private fun JsonObjectBuilder.numbers(
        name: String,
        vararg values: Int,
    ) = putJsonArray(name) { values.forEach { add(it) } }

    /** A row often carries its summary behind its title. */
    fun String.called(words: String): Boolean = words.plain().let { listOf(it, it.replace(KIND_OF_THING, "")) }.any { it.isNotEmpty() && (plain() == it || substringBefore(' ').plain() == it) }

    /** It is what somebody who says [words] means. */
    fun String.fits(words: String): Boolean {
        val wanted = words.plain().replace(KIND_OF_THING, "")
        return wanted in plain() || substringBefore(' ').plain().let { it.isNotEmpty() && it in wanted }
    }

    /** The only control that is called [words], which may end in what kind of thing it is. [switch]: rather a switch. */
    fun ScreenOutline.named(
        words: String,
        switch: Boolean = false,
    ): Element? {
        val name = words.plain()
        val usable = controls.filter { it.kind != ScreenOutline.Kind.FIELD }
        for (wanted in listOf(name, name.replace(KIND_OF_THING, "")).distinct()) {
            if (wanted.isEmpty()) return null
            // The switch in a row is one more control of the same name.
            val titled = usable.filter { it.name.called(wanted) }
            if (switch) titled.singleOrNull { it.kind == ScreenOutline.Kind.SWITCH }?.let { return it }
            titled.singleOrNull { it.name.plain() == wanted }?.let { return it }
            if (titled.isNotEmpty()) return titled.singleOrNull()
        }
        return null
    }

    /** The only control with [words] in what it says about itself, such as "Display" with "dark theme, font size, brightness". */
    fun ScreenOutline.leadingTo(words: String): Element? {
        val wanted = words.plain().replace(KIND_OF_THING, "").takeIf { it.length > 1 } ?: return null
        return controls.filter { it.kind == ScreenOutline.Kind.CONTROL && wanted in it.name.substringAfter(' ', "").plain() }.singleOrNull()
    }

    /** As two people would write it. */
    fun String.plain() = filterNot { it.isWhitespace() || it in QUOTES }.lowercase()

    /** The recogniser writes a number as it is spoken. Nobody means three or more in a row as words. */
    fun String.digits() = DIGITS.replace(this) { run -> run.value.map { SPOKEN.indexOf(it) % 10 }.joinToString("") }

    /** "幺" is how a one is said in a telephone number. */
    private const val SPOKEN = "零一二三四五六七八九〇幺"
    private val DIGITS = Regex("[$SPOKEN]{3,}")
    private const val SCALE = 1000
    private const val QUOTES = "“”\"「」『』‘’'《》"
    private val KIND_OF_THING = Regex("(这个|那个|那一?|这一?)?(页面|界面|页|按钮|标签|选项|开关|设置|一栏|应用)$")
    private val AIMED = setOf("tap", "long_press", "circle")
}
