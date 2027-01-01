// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.InputStream
import org.json.JSONObject

/**
 * Pure-Kotlin Fish Audio `s2-pro` streaming TTS protocol helpers (zero Android imports, host-testable).
 */
internal data class FishVoiceOption(val code: String, val label: String, val id: String)

internal object FishTtsProtocol {
    const val DEFAULT_BASE_URL = "https://api.fish.audio"
    const val MODEL_DEFAULT = "s2-pro"
    const val VOICE_NEIGHBOUR_ID = "faccba1a8ac54016bcfc02761285e67f"
    const val VOICE_NEIGHBOUR_LABEL = "温柔邻家"
    const val SAMPLE_RATE = 24_000
    const val CHANNELS = 1
    const val MAX_TEXT_CHARS = 4_096

    val VOICES: List<FishVoiceOption> = listOf(
        FishVoiceOption("NEIGHBOUR", "温柔邻家", "faccba1a8ac54016bcfc02761285e67f"),
        FishVoiceOption("STUDENT", "女大学生", "5c353fdb312f4888836a9a5680099ef0"),
        FishVoiceOption("HONG_KONG_DUB", "经典港片配音", "ef1550af3f524846ac0413c7934e572a"),
        FishVoiceOption("RADIO_HOST", "磁性电台女生", "213197c413fa4f158ca451b093914428"),
        FishVoiceOption("LIVELY", "活力女声", "bf6c479f5a384b8d857310030035824b"),
        FishVoiceOption("TONY_LEUNG", "无间道梁朝伟", "5472806bfdbd48d3b10bc4a554b8b480"),
        FishVoiceOption("ANDY_LAU", "无间道刘德华", "f323df466afd4a2cba08676f95b2ed66"),
    )

    private val VOICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{4,64}$")

    fun resolveVoiceId(requested: String?, fallback: String = VOICE_NEIGHBOUR_ID): String {
        val clean = requested?.trim().orEmpty()
        if (clean.isEmpty()) return fallback.ifBlank { VOICE_NEIGHBOUR_ID }
        VOICES.firstOrNull { it.code.equals(clean, ignoreCase = true) || it.id == clean }?.let { return it.id }
        return if (VOICE_ID_PATTERN.matches(clean)) clean else fallback.ifBlank { VOICE_NEIGHBOUR_ID }
    }

    fun voiceLabel(voiceId: String): String =
        VOICES.firstOrNull { it.id == voiceId }?.label ?: voiceId

    fun buildRequestBody(text: String, referenceId: String): JSONObject =
        JSONObject()
            .put("text", text)
            .put("reference_id", referenceId)
            .put("format", "pcm")
            .put("sample_rate", SAMPLE_RATE)
            .put("latency", "low")

    /**
     * Streams [firstChunk] followed by [input] as strictly 16-bit-aligned (even byte count) PCM chunks.
     * Any trailing odd byte from a network packet is carried to the next chunk so samples never misalign.
     */
    fun copyAlignedPcm(input: InputStream, firstChunk: ByteArray, onChunk: (ByteArray, Int) -> Unit) {
        var hasCarry = false
        var carryByte = 0.toByte()
        val outBuf = ByteArray(4_098)

        fun emit(src: ByteArray, count: Int) {
            if (count <= 0) return
            var outLen = 0
            var start = 0
            if (hasCarry) {
                outBuf[0] = carryByte
                outBuf[1] = src[0]
                outLen = 2
                start = 1
                hasCarry = false
            }
            val rem = count - start
            val even = rem and 1.inv()
            if (even > 0) {
                val needed = outLen + even
                if (needed <= outBuf.size) {
                    System.arraycopy(src, start, outBuf, outLen, even)
                    outLen = needed
                } else {
                    val larger = ByteArray(needed)
                    if (outLen > 0) System.arraycopy(outBuf, 0, larger, 0, outLen)
                    System.arraycopy(src, start, larger, outLen, even)
                    onChunk(larger, needed)
                    outLen = 0
                }
            }
            if (rem > even) {
                carryByte = src[start + even]
                hasCarry = true
            }
            if (outLen > 0) onChunk(outBuf, outLen)
        }

        if (firstChunk.isNotEmpty()) emit(firstChunk, firstChunk.size)
        val readBuf = ByteArray(4_096)
        while (true) {
            val n = input.read(readBuf)
            if (n <= 0) break
            emit(readBuf, n)
        }
    }
}
