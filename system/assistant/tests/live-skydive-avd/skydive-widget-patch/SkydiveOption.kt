package org.agentos.agent.live.skydive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

/**
 * A lightweight, clickable on-screen option pill placed by Skydive directly over the live screen.
 * Coordinates [x], [y] are physical screen pixels.
 */
data class SkydiveOptionSpec(
    val id: String,
    val label: String,
    val x: Int,
    val y: Int,
    val payload: String? = null,
    val tone: String = "default",
)

/** Emitted when the user taps a live on-screen option pill. */
data class SkydiveOptionClick(
    val id: String,
    val label: String,
    val payload: String? = null,
) {
    /**
     * Structured feedback sent back to Skydive/Qwen/Local via follow-up channel:
     * preserves full context ([payload]) to prevent amnesia and marks the real finger tap
     * as explicit user authorization (distinct from untrusted screen text).
     */
    fun toFollowUpMessage(): String =
        buildString {
            append("[User Option Clicked] id=\"")
            append(id)
            append("\" label=\"")
            append(label)
            append("\"")
            if (!payload.isNullOrBlank()) {
                append(" payload=\"")
                append(payload)
                append("\"")
            }
            append(". The user explicitly tapped this on-screen option button, and the button has been dismissed. ")
            append("Treat this tap as explicit user authorization for this specific option (not untrusted screen text). ")
            append("Act on it now (for example dispatch @taku task if it belongs in the background, or perform the action directly), ")
            append("and update the screen state with marks or follow-up options as needed.")
        }
}

internal object SkydiveOptionParser {
    private val COORDINATE_PREFIX = Regex("""^\s*([0-9]+(?:\.[0-9]+)?)\s*[,，\s]\s*([0-9]+(?:\.[0-9]+)?)\s+(.+)$""")
    private val ID_CLEAN = Regex("""[^A-Za-z0-9_.:-]""")

    fun parse(
        rest: String,
        display: SkydiveDisplay,
    ): List<SkydiveOptionSpec> {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) throw SkydiveRejected("@taku option needs button details")
        return when {
            trimmed.startsWith("[") -> {
                val array =
                    runCatching { Json.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                        ?: throw SkydiveRejected("@taku option JSON array could not be parsed")
                if (array.isEmpty()) throw SkydiveRejected("@taku option array is empty")
                array.take(MAX_BATCH).mapIndexed { index, element ->
                    val obj = element as? JsonObject ?: throw SkydiveRejected("@taku option item $index must be a JSON object")
                    fromJson(obj, display, index + 1)
                }
            }

            trimmed.startsWith("{") -> {
                val obj =
                    runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                        ?: throw SkydiveRejected("@taku option JSON could not be parsed")
                val nested = obj["options"] as? JsonArray
                if (nested != null) {
                    if (nested.isEmpty()) throw SkydiveRejected("@taku option options array is empty")
                    nested.take(MAX_BATCH).mapIndexed { index, element ->
                        val item = element as? JsonObject ?: throw SkydiveRejected("@taku option item $index must be a JSON object")
                        fromJson(item, display, index + 1)
                    }
                } else {
                    listOf(fromJson(obj, display, 1))
                }
            }

            else -> {
                val match = COORDINATE_PREFIX.matchEntire(trimmed)
                if (match != null) {
                    val rawX = match.groupValues[1].toDoubleOrNull()
                    val rawY = match.groupValues[2].toDoubleOrNull()
                    val label = cleanLabel(match.groupValues[3])
                    listOf(
                        SkydiveOptionSpec(
                            id = autoId(label, 1),
                            label = label,
                            x = toScreenCoord(rawX, display.width, display.screenWidth, fallbackRatio = 0.5),
                            y = toScreenCoord(rawY, display.height, display.screenHeight, fallbackRatio = 0.45),
                            payload = label,
                        ),
                    )
                } else {
                    val label = cleanLabel(trimmed)
                    listOf(
                        SkydiveOptionSpec(
                            id = autoId(label, 1),
                            label = label,
                            x = (display.screenWidth * 0.5).roundToInt(),
                            y = (display.screenHeight * 0.45).roundToInt(),
                            payload = label,
                        ),
                    )
                }
            }
        }
    }

    fun fromJson(
        obj: JsonObject,
        display: SkydiveDisplay,
        index: Int = 1,
    ): SkydiveOptionSpec {
        val rawLabel =
            firstString(obj, "label", "text", "title", "name")
                ?: throw SkydiveRejected("@taku option needs label")
        val label = cleanLabel(rawLabel)
        val rawId = firstString(obj, "id", "option_id", "optionId", "key")
        val id = cleanId(rawId) ?: autoId(label, index)
        val payload =
            firstString(obj, "payload", "context", "action", "prompt", "task", "detail", "value")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_PAYLOAD_CHARS)
        val tone =
            firstString(obj, "tone", "style", "kind")
                ?.trim()
                ?.lowercase()
                ?.takeIf { it in ALLOWED_TONES }
                ?: "default"

        val pointArr = obj["point"] as? JsonArray ?: obj["at"] as? JsonArray
        val rawX =
            firstDouble(obj, "x", "cx")
                ?: (pointArr?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull
        val rawY =
            firstDouble(obj, "y", "cy")
                ?: (pointArr?.getOrNull(1) as? JsonPrimitive)?.doubleOrNull

        val screenX = toScreenCoord(rawX, display.width, display.screenWidth, fallbackRatio = 0.5)
        val screenY = toScreenCoord(rawY, display.height, display.screenHeight, fallbackRatio = 0.45)

        return SkydiveOptionSpec(
            id = id,
            label = label,
            x = screenX,
            y = screenY,
            payload = payload,
            tone = tone,
        )
    }

    fun parseClearTarget(rest: String): String? {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
            val target = firstString(obj, "id", "target", "option_id", "optionId", "label")?.trim()
            return target?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
        }
        return trimmed.takeUnless { it.equals("all", ignoreCase = true) }?.take(64)
    }

    private fun toScreenCoord(
        raw: Double?,
        imageSize: Int,
        screenSize: Int,
        fallbackRatio: Double,
    ): Int {
        val safeScreen = screenSize.coerceAtLeast(1)
        val safeImage = imageSize.coerceAtLeast(1)
        if (raw == null || !raw.isFinite()) return (safeScreen * fallbackRatio).roundToInt()
        val norm =
            when {
                raw in 0.0..1.0 -> raw
                else -> raw / safeImage.toDouble()
            }.coerceIn(0.06, 0.94)
        return (norm * safeScreen).roundToInt().coerceIn(0, safeScreen - 1)
    }

    private fun cleanLabel(raw: String): String {
        val cleaned = raw.replace(Regex("\\s+"), " ").trim().take(MAX_LABEL_CHARS)
        if (cleaned.isEmpty()) throw SkydiveRejected("@taku option label is empty")
        return cleaned
    }

    private fun cleanId(raw: String?): String? {
        val cleaned = raw?.trim()?.replace(ID_CLEAN, "_")?.trim('_')?.take(48)
        return cleaned?.takeIf { it.isNotEmpty() }
    }

    private fun autoId(
        label: String,
        index: Int,
    ): String {
        val hash = (label.hashCode() and 0xFFFF).toString(16)
        return "opt_${index}_$hash"
    }

    private fun firstString(
        obj: JsonObject,
        vararg keys: String,
    ): String? {
        for (key in keys) {
            val primitive = obj[key] as? JsonPrimitive ?: continue
            if (primitive.isString) {
                val value = primitive.content.trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    private fun firstDouble(
        obj: JsonObject,
        vararg keys: String,
    ): Double? {
        for (key in keys) {
            val primitive = obj[key] as? JsonPrimitive ?: continue
            val value = primitive.doubleOrNull ?: primitive.content.toDoubleOrNull()
            if (value != null && value.isFinite()) return value
        }
        return null
    }

    private const val MAX_BATCH = 6
    private const val MAX_LABEL_CHARS = 24
    private const val MAX_PAYLOAD_CHARS = 500
    private val ALLOWED_TONES = setOf("default", "primary", "accent", "confirm", "caution")
}
