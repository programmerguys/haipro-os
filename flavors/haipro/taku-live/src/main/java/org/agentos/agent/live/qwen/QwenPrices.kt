package org.agentos.agent.live.qwen

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.log.Rates
import org.agentos.agent.live.log.Usage

/** What an answer costs. */
internal object QwenPrices {
    /**
     * [QwenEndpoint.MODEL] in the Beijing region, as of 17 December 2026: ¥1.5 per million tokens for text and pictures, ¥6
     * for sound, ¥4.5 for written and ¥12 for spoken answers. There is no lower price for cached input.
     * https://help.aliyun.com/zh/model-studio/model-pricing
     */
    val RATES = Rates("CNY", textIn = 1_500, imageIn = 1_500, audioIn = 6_000, textOut = 4_500, audioOut = 12_000)

    /** Null when the service sent no count, as it may for an answer that was cancelled. */
    fun usage(response: JsonObject?): Usage? {
        val usage = response?.obj("usage") ?: return null
        val input = usage.obj("input_tokens_details")
        val output = usage.obj("output_tokens_details")
        val allIn = usage.count("input_tokens") ?: 0
        val allOut = usage.count("output_tokens") ?: 0
        val audioIn = input?.count("audio_tokens") ?: 0
        // It calls the pictures video.
        val imageIn = (input?.count("video_tokens") ?: 0) + (input?.count("image_tokens") ?: 0)
        val audioOut = output?.count("audio_tokens") ?: 0
        return Usage(
            // Whatever the details leave out is still billed.
            textIn = maxOf(input?.count("text_tokens") ?: 0, allIn - audioIn - imageIn),
            imageIn = imageIn,
            audioIn = audioIn,
            textOut = maxOf(output?.count("text_tokens") ?: 0, allOut - audioOut),
            audioOut = audioOut,
            total = usage.count("total_tokens") ?: (allIn + allOut),
            cached = input?.count("cached_tokens"),
        )
    }

    private fun JsonObject.count(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
}
