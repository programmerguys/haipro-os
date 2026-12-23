package org.agentos.agent.live.skydive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.roundToInt

/** A user-requested interactive floating MDX widget placed over the current screen. */
data class SkydiveWidgetSpec(
    val label: String,
    /** Normalized center X in [0.08, 0.92]. */
    val x: Double,
    /** Normalized center Y in [0.14, 0.86]. */
    val y: Double,
    val request: String,
    val start: Int? = null,
    val actionViews: Boolean = true,
    val bg: String = "#171717",
    val fg: String = "#FFFFFF",
    val shape: String = "pill",
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2424,
)

/** In-place update instruction for an active floating widget or a pinned desktop panel card. */
data class SkydiveWidgetUpdateSpec(
    /** Optional cardId or title substring; when null/blank, targets the active floating widget (or falls back to place). */
    val target: String? = null,
    val request: String,
)

internal object SkydiveWidgetUpdateParser {
    fun parse(rest: String): SkydiveWidgetUpdateSpec {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) throw SkydiveRejected("@taku update_widget needs a modification request")
        if (trimmed.startsWith("{")) {
            val obj =
                runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                    ?: throw SkydiveRejected("@taku update_widget JSON could not be parsed")
            return fromJson(obj)
        }
        return SkydiveWidgetUpdateSpec(
            target = null,
            request = cleanRequest(trimmed),
        )
    }

    fun fromJson(obj: JsonObject): SkydiveWidgetUpdateSpec {
        val targetRaw = firstString(obj, "target", "cardId", "card_id", "id", "label", "title", "name")
        val target = targetRaw?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.take(128)
        val requestRaw =
            firstString(obj, "request", "prompt", "instruction", "change", "desc", "description", "text", "goal")
                ?: throw SkydiveRejected("@taku update_widget needs request")
        return SkydiveWidgetUpdateSpec(
            target = target,
            request = cleanRequest(requestRaw),
        )
    }

    private fun cleanRequest(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw SkydiveRejected("@taku update_widget request is empty")
        if (text.length > 1000) throw SkydiveRejected("@taku update_widget request is too long")
        return text
    }

    private fun firstString(
        obj: JsonObject,
        vararg keys: String,
    ): String? =
        keys.firstNotNullOfOrNull { key ->
            val prim = obj[key] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
            if (prim.isString) prim.content.trim().takeIf(String::isNotEmpty) else null
        }
}

internal object SkydiveWidgetParser {
    private val HEX_COLOR = Regex("^#[0-9a-fA-F]{6}$")
    private val SHORTHAND = Regex("^\\s*\\(?\\s*([0-9]+(?:\\.[0-9]+)?)\\s*[,，\\s]+\\s*([0-9]+(?:\\.[0-9]+)?)\\s*\\)?\\s+([^|｜:：]+?)\\s*[|｜:：]\\s*(.+?)\\s*$")

    fun parse(
        rest: String,
        display: SkydiveDisplay,
    ): SkydiveWidgetSpec {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) throw SkydiveRejected("@taku widget needs label, coordinates and request")
        if (trimmed.startsWith("{")) {
            val obj =
                runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                    ?: throw SkydiveRejected("@taku widget JSON could not be parsed")
            return fromJson(obj, display)
        }
        val match = SHORTHAND.matchEntire(trimmed)
        if (match != null) {
            val rawX = match.groupValues[1].toDoubleOrNull() ?: throw SkydiveRejected("@taku widget invalid x")
            val rawY = match.groupValues[2].toDoubleOrNull() ?: throw SkydiveRejected("@taku widget invalid y")
            val label = cleanLabel(match.groupValues[3])
            val request = cleanRequest(match.groupValues[4])
            return SkydiveWidgetSpec(
                label = label,
                x = normX(rawX, display),
                y = normY(rawY, display),
                request = request,
                screenWidth = display.screenWidth,
                screenHeight = display.screenHeight,
            )
        }
        throw SkydiveRejected("@taku widget expects JSON {\"label\",\"x\",\"y\",\"request\"}")
    }

    fun fromJson(
        obj: JsonObject,
        display: SkydiveDisplay,
    ): SkydiveWidgetSpec {
        val labelRaw =
            firstString(obj, "label", "title", "name", "caption", "button")
                ?: throw SkydiveRejected("@taku widget needs label")
        val requestRaw =
            firstString(obj, "request", "prompt", "description", "desc", "goal", "text")
                ?: throw SkydiveRejected("@taku widget needs request")
        val rawX = firstNumber(obj, "x", "cx", "px") ?: (display.width * 0.5)
        val rawY = firstNumber(obj, "y", "cy", "py") ?: (display.height * 0.22)
        val start =
            (obj["start"] as? JsonPrimitive)?.intOrNull
                ?: (obj["initial"] as? JsonPrimitive)?.intOrNull
                ?: (obj["start"] as? JsonPrimitive)?.doubleOrNull?.roundToInt()
        val actionViews =
            (obj["actionViews"] as? JsonPrimitive)?.booleanOrNull
                ?: (obj["action_views"] as? JsonPrimitive)?.booleanOrNull
                ?: !Regex("K\\s*线|做空|回补价|ohlc", RegexOption.IGNORE_CASE).containsMatchIn("$labelRaw $requestRaw")
        val bg = firstString(obj, "bg")?.takeIf { HEX_COLOR.matches(it) } ?: "#171717"
        val fg = firstString(obj, "fg")?.takeIf { HEX_COLOR.matches(it) } ?: "#FFFFFF"
        val shape = if (firstString(obj, "shape") == "rounded") "rounded" else "pill"
        return SkydiveWidgetSpec(
            label = cleanLabel(labelRaw),
            x = normX(rawX, display),
            y = normY(rawY, display),
            request = cleanRequest(requestRaw),
            start = start,
            actionViews = actionViews,
            bg = bg,
            fg = fg,
            shape = shape,
            screenWidth = display.screenWidth,
            screenHeight = display.screenHeight,
        )
    }

    private fun cleanLabel(raw: String): String {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) throw SkydiveRejected("@taku widget label is empty")
        return text.take(10)
    }

    private fun cleanRequest(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw SkydiveRejected("@taku widget request is empty")
        if (text.length > 1000) throw SkydiveRejected("@taku widget request is too long")
        return text
    }

    private fun normX(
        raw: Double,
        display: SkydiveDisplay,
    ): Double {
        if (!raw.isFinite()) return 0.5
        val value = if (raw > 1.0) raw / display.width.toDouble() else raw
        return value.coerceIn(0.08, 0.92)
    }

    private fun normY(
        raw: Double,
        display: SkydiveDisplay,
    ): Double {
        if (!raw.isFinite()) return 0.22
        val value = if (raw > 1.0) raw / display.height.toDouble() else raw
        return value.coerceIn(0.14, 0.86)
    }

    private fun firstString(
        obj: JsonObject,
        vararg keys: String,
    ): String? =
        keys.firstNotNullOfOrNull { key ->
            val prim = obj[key] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
            if (prim.isString) prim.content.trim().takeIf(String::isNotEmpty) else null
        }

    private fun firstNumber(
        obj: JsonObject,
        vararg keys: String,
    ): Double? =
        keys.firstNotNullOfOrNull { key ->
            val prim = obj[key] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
            prim.doubleOrNull?.takeIf(Double::isFinite)
        }
}
