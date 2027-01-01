// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Pure-Kotlin binary framing for the open `TAKU_LIVE_IO_V1` loopback wearable stream.
 * Frame format: `[1B type][4B big-endian length][payload]`.
 * Kept free of Android types so `system/audio-engine/test.sh` runs full host unit tests.
 */
internal object ExternalLiveWire {
    const val PROTOCOL_VERSION = "TAKU_LIVE_IO_V1"
    const val MAX_FRAME_BYTES = 300 * 1024
    const val MAX_JPEG_BYTES = 256 * 1024
    const val TOKEN_HEX_LENGTH = 64

    // Client -> Engine
    const val TYPE_AUTH: Byte = 0x01
    const val TYPE_PCM_UP: Byte = 0x10
    const val TYPE_JPEG_FRAME: Byte = 0x11
    const val TYPE_CONTROL_JSON: Byte = 0x12

    // Engine -> Client
    const val TYPE_AUTH_OK: Byte = 0x02
    const val TYPE_PCM_DOWN: Byte = 0x20
    const val TYPE_TURN_END: Byte = 0x21
    const val TYPE_INTERRUPT: Byte = 0x22
    const val TYPE_EVENT_JSON: Byte = 0x23

    const val SOURCE_CAMERA: Byte = 1
    const val SOURCE_SCREEN: Byte = 2

    data class Frame(val type: Byte, val payload: ByteArray)

    fun writeFrame(out: OutputStream, type: Byte, payload: ByteArray) {
        if (payload.size > MAX_FRAME_BYTES) {
            throw IOException("Frame payload exceeds limit: ${payload.size}")
        }
        val header = ByteArray(5)
        header[0] = type
        header[1] = ((payload.size ushr 24) and 0xFF).toByte()
        header[2] = ((payload.size ushr 16) and 0xFF).toByte()
        header[3] = ((payload.size ushr 8) and 0xFF).toByte()
        header[4] = (payload.size and 0xFF).toByte()
        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    /** Returns null on clean EOF before the header; throws on truncated/oversized frames. */
    fun readFrame(input: InputStream): Frame? {
        val header = ByteArray(5)
        val first = input.read()
        if (first < 0) return null
        header[0] = first.toByte()
        var filled = 1
        while (filled < 5) {
            val n = input.read(header, filled, 5 - filled)
            if (n < 0) throw EOFException("Truncated frame header")
            filled += n
        }
        val length = ((header[1].toInt() and 0xFF) shl 24) or
            ((header[2].toInt() and 0xFF) shl 16) or
            ((header[3].toInt() and 0xFF) shl 8) or
            (header[4].toInt() and 0xFF)
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw IOException("Invalid frame length: $length")
        }
        val payload = ByteArray(length)
        if (length > 0) DataInputStream(input).readFully(payload)
        return Frame(header[0], payload)
    }

    fun encodeSeqPayload(turnSeq: Int, audio: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(4 + audio.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(turnSeq)
        if (audio.isNotEmpty()) buf.put(audio)
        return buf.array()
    }

    fun decodeSeq(payload: ByteArray): Int {
        if (payload.size < 4) throw IOException("Sequence payload too short")
        return ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    }

    fun encodeJpegPayload(source: Byte, jpeg: ByteArray): ByteArray {
        if (source != SOURCE_CAMERA && source != SOURCE_SCREEN) {
            throw IOException("Invalid frame source: $source")
        }
        if (jpeg.isEmpty() || jpeg.size > MAX_JPEG_BYTES) {
            throw IOException("Invalid JPEG size: ${jpeg.size}")
        }
        val out = ByteArray(1 + jpeg.size)
        out[0] = source
        System.arraycopy(jpeg, 0, out, 1, jpeg.size)
        return out
    }

    fun decodeJpegPayload(payload: ByteArray): Pair<String, ByteArray> {
        if (payload.size < 2 || payload.size - 1 > MAX_JPEG_BYTES) {
            throw IOException("Invalid JPEG frame payload size: ${payload.size}")
        }
        val source = when (payload[0]) {
            SOURCE_CAMERA -> "camera"
            SOURCE_SCREEN -> "screen"
            else -> throw IOException("Unknown JPEG source byte: ${payload[0]}")
        }
        val jpeg = payload.copyOfRange(1, payload.size)
        return source to jpeg
    }

    fun tokensEqual(expectedHex: String, candidateHex: String): Boolean {
        if (expectedHex.length != TOKEN_HEX_LENGTH || candidateHex.length != TOKEN_HEX_LENGTH) return false
        return MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.US_ASCII),
            candidateHex.toByteArray(Charsets.US_ASCII),
        )
    }

    fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}
