// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/** Host unit tests for `TAKU_LIVE_IO_V1` binary framing, payload helpers, and token checks. */
private fun expectIoFailure(label: String, block: () -> Unit) {
    try {
        block()
    } catch (_: IOException) {
        return
    }
    error("expected IOException for $label")
}

fun main() {
    val out = ByteArrayOutputStream()
    val audio = byteArrayOf(1, 2, 3, 4, 5, 6)
    ExternalLiveWire.writeFrame(out, ExternalLiveWire.TYPE_PCM_DOWN, ExternalLiveWire.encodeSeqPayload(42, audio))
    val empty = ByteArray(0)
    ExternalLiveWire.writeFrame(out, ExternalLiveWire.TYPE_TURN_END, ExternalLiveWire.encodeSeqPayload(42))
    val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
    ExternalLiveWire.writeFrame(out, ExternalLiveWire.TYPE_JPEG_FRAME, ExternalLiveWire.encodeJpegPayload(ExternalLiveWire.SOURCE_SCREEN, jpegBytes))

    val inp = ByteArrayInputStream(out.toByteArray())
    val f1 = ExternalLiveWire.readFrame(inp) ?: error("missing f1")
    check(f1.type == ExternalLiveWire.TYPE_PCM_DOWN)
    check(ExternalLiveWire.decodeSeq(f1.payload) == 42)
    check(f1.payload.copyOfRange(4, f1.payload.size).contentEquals(audio))

    val f2 = ExternalLiveWire.readFrame(inp) ?: error("missing f2")
    check(f2.type == ExternalLiveWire.TYPE_TURN_END)
    check(ExternalLiveWire.decodeSeq(f2.payload) == 42)

    val f3 = ExternalLiveWire.readFrame(inp) ?: error("missing f3")
    check(f3.type == ExternalLiveWire.TYPE_JPEG_FRAME)
    val (source, decodedJpeg) = ExternalLiveWire.decodeJpegPayload(f3.payload)
    check(source == "screen" && decodedJpeg.contentEquals(jpegBytes))

    check(ExternalLiveWire.readFrame(inp) == null) { "clean EOF returns null" }

    // Truncated header & body must fail with EOFException/IOException.
    try {
        ExternalLiveWire.readFrame(ByteArrayInputStream(byteArrayOf(0x10, 0x00, 0x00)))
        error("expected EOFException for truncated header")
    } catch (_: EOFException) {}
    try {
        ExternalLiveWire.readFrame(ByteArrayInputStream(byteArrayOf(0x10, 0x00, 0x00, 0x00, 0x04, 0x01)))
        error("expected EOFException for truncated payload")
    } catch (_: EOFException) {}

    // Oversized frame & invalid JPEG source must fail loudly.
    expectIoFailure("oversized write") {
        ExternalLiveWire.writeFrame(ByteArrayOutputStream(), ExternalLiveWire.TYPE_PCM_UP, ByteArray(ExternalLiveWire.MAX_FRAME_BYTES + 1))
    }
    expectIoFailure("oversized header") {
        ExternalLiveWire.readFrame(ByteArrayInputStream(byteArrayOf(0x10, 0x01, 0x00, 0x00, 0x00)))
    }
    expectIoFailure("bad source encode") { ExternalLiveWire.encodeJpegPayload(9, jpegBytes) }
    expectIoFailure("bad source decode") { ExternalLiveWire.decodeJpegPayload(byteArrayOf(9, 1, 2)) }
    expectIoFailure("empty jpeg") { ExternalLiveWire.encodeJpegPayload(ExternalLiveWire.SOURCE_CAMERA, empty) }
    expectIoFailure("short seq") { ExternalLiveWire.decodeSeq(byteArrayOf(1, 2)) }

    // Hex & constant-time token comparison.
    val token = ExternalLiveWire.toHex(ByteArray(32) { it.toByte() })
    check(token.length == ExternalLiveWire.TOKEN_HEX_LENGTH)
    check(ExternalLiveWire.tokensEqual(token, token))
    check(!ExternalLiveWire.tokensEqual(token, token.dropLast(1) + "0"))
    check(!ExternalLiveWire.tokensEqual(token, "short"))

    println("PASS ExternalLiveWireTest: TAKU_LIVE_IO_V1 framing, seq, JPEG source, truncation/oversize rejection, and constant-time token checks")
}
