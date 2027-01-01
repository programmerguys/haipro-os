package org.agentos.agent.live.log

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.math.BigDecimal

/** Tokens as the service counted them for one answer. Pictures and video are one kind. */
data class Usage(
    val textIn: Long,
    val imageIn: Long,
    val audioIn: Long,
    val textOut: Long,
    val audioOut: Long,
    val total: Long,
    /** Part of the input. Null when the service does not say. */
    val cached: Long? = null,
) {
    operator fun plus(other: Usage) =
        Usage(
            textIn + other.textIn,
            imageIn + other.imageIn,
            audioIn + other.audioIn,
            textOut + other.textOut,
            audioOut + other.audioOut,
            total + other.total,
            if (cached == null && other.cached == null) null else (cached ?: 0) + (other.cached ?: 0),
        )

    companion object {
        val NONE = Usage(0, 0, 0, 0, 0, 0)
    }
}

/**
 * List prices in whole billionths of [currency] per token, so that sums stay exact. ¥1.5 per million tokens is 1500.
 * Free quotas and discounts are the account's business: the bill can be lower.
 */
class Rates(
    val currency: String,
    private val textIn: Long,
    private val imageIn: Long,
    private val audioIn: Long,
    private val textOut: Long,
    private val audioOut: Long,
) {
    fun cost(usage: Usage): Long =
        usage.textIn * textIn + usage.imageIn * imageIn + usage.audioIn * audioIn + usage.textOut * textOut + usage.audioOut * audioOut

    fun describe(): JsonObject =
        buildJsonObject {
            put("currency", currency)
            putJsonObject("per_million_tokens") {
                put("input_text", perMillion(textIn))
                put("input_image", perMillion(imageIn))
                put("input_audio", perMillion(audioIn))
                put("output_text", perMillion(textOut))
                put("output_audio", perMillion(audioOut))
            }
        }

    companion object {
        /** The user's own computer does the work. */
        val FREE = Rates("CNY", 0, 0, 0, 0, 0)

        private fun perMillion(rate: Long) = money(rate * 1_000_000)

        fun money(billionths: Long?): JsonPrimitive {
            val exact = BigDecimal.valueOf(billionths ?: return JsonPrimitive(null as Number?), 9).stripTrailingZeros()
            return JsonPrimitive(if (exact.scale() < 0) exact.setScale(0) else exact)
        }
    }
}
