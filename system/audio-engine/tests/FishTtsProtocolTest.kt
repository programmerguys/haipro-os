// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Host unit tests for Fish Audio `s2-pro` request framing, voice resolution, and 16-bit PCM chunk alignment. */
fun main() {
    // Voice catalog defaults to NEIGHBOUR ("温柔邻家").
    check(FishTtsProtocol.VOICES.first().code == "NEIGHBOUR")
    check(FishTtsProtocol.VOICE_NEIGHBOUR_ID == "faccba1a8ac54016bcfc02761285e67f")
    check(FishTtsProtocol.VOICE_NEIGHBOUR_LABEL == "温柔邻家")
    check(FishTtsProtocol.resolveVoiceId(null) == "faccba1a8ac54016bcfc02761285e67f")
    check(FishTtsProtocol.resolveVoiceId("") == "faccba1a8ac54016bcfc02761285e67f")
    check(FishTtsProtocol.resolveVoiceId("neighbour") == "faccba1a8ac54016bcfc02761285e67f")
    check(FishTtsProtocol.resolveVoiceId("STUDENT") == "5c353fdb312f4888836a9a5680099ef0")
    check(FishTtsProtocol.resolveVoiceId("custom_voice-1234") == "custom_voice-1234")
    check(FishTtsProtocol.resolveVoiceId("bad id!") == "faccba1a8ac54016bcfc02761285e67f")
    check(FishTtsProtocol.voiceLabel("faccba1a8ac54016bcfc02761285e67f") == "温柔邻家")
    check(FishTtsProtocol.voiceLabel("unknown-id") == "unknown-id")

    // Request JSON contract matches Fish Audio low-latency streaming API.
    val body = FishTtsProtocol.buildRequestBody("你好，测试。", FishTtsProtocol.VOICE_NEIGHBOUR_ID)
    check(body.getString("text") == "你好，测试。")
    check(body.getString("reference_id") == "faccba1a8ac54016bcfc02761285e67f")
    check(body.getString("format") == "pcm")
    check(body.getInt("sample_rate") == 24_000)
    check(body.getString("latency") == "low")

    // Odd-byte split chunks across firstChunk and subsequent network reads stay strictly 16-bit aligned.
    val source = ByteArray(17) { (it + 1).toByte() } // 17 bytes -> 16 emitted, trailing 1 byte dropped cleanly.
    val first = source.copyOfRange(0, 3) // odd length 3
    val parts = listOf(
        source.copyOfRange(3, 8),  // odd length 5
        source.copyOfRange(8, 9),  // odd length 1
        source.copyOfRange(9, 17), // even length 8
    )
    val fragmented = object : InputStream() {
        private var idx = 0
        override fun read(): Int = error("unused")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (idx >= parts.size) return -1
            val p = parts[idx++]
            System.arraycopy(p, 0, b, off, p.size)
            return p.size
        }
    }
    val collected = ByteArrayOutputStream()
    FishTtsProtocol.copyAlignedPcm(fragmented, first) { buf, len ->
        check(len % 2 == 0) { "emitted odd PCM length=$len" }
        collected.write(buf, 0, len)
    }
    val out = collected.toByteArray()
    check(out.contentEquals(source.copyOfRange(0, 16))) { "misaligned PCM output: ${out.toList()}" }

    // Empty trailing stream still flushes even prefix of firstChunk.
    val single = ByteArrayOutputStream()
    FishTtsProtocol.copyAlignedPcm(ByteArrayInputStream(ByteArray(0)), byteArrayOf(10, 20, 30)) { buf, len ->
        check(len == 2)
        single.write(buf, 0, len)
    }
    check(single.toByteArray().contentEquals(byteArrayOf(10, 20)))

    println("PASS FishTtsProtocolTest: NEIGHBOUR default, request payload, and odd-chunk 16-bit PCM alignment")
}
