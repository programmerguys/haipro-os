// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Echo gating and barge-in on the real [LiveVoiceGate]: silence goes up while a reply is audible, only sustained
 * speech clearly above the echo interrupts it, outside playback everything is uploaded and local speech is detected.
 */
private const val BLOCK = 640 // 40 ms at 16 kHz
private const val VOICED = 0.08 // zero-crossing rate of speech

fun main() {
    val gate = LiveVoiceGate()
    fun block(rms: Double, speaking: Boolean = false, playing: Boolean = false, rate: Double = VOICED) =
        gate.process(rms, rate, BLOCK, speaking, playing)

    // Outside playback: every block is uploaded; 120 ms of speech starts local speech, 600 ms of quiet ends it.
    repeat(20) { check(block(80.0).uploadMic) }
    check(!block(3000.0).speechStarted && !block(3000.0).speechStarted)
    check(block(3000.0).speechStarted) { "three voiced 40 ms blocks start speech" }
    repeat(14) { check(!block(60.0, speaking = true).speechQuiet) }
    check(block(60.0, speaking = true).speechQuiet)

    // A reply is audible: the microphone is held back (silence uploaded), including loud short echo bursts.
    gate.reset()
    repeat(5) { check(!block(2400.0, playing = true).uploadMic) { "warm-up only measures the echo" } }
    repeat(100) { i ->
        val r = block(if (i % 4 == 0) 2400.0 else 40.0, playing = true)
        check(!r.uploadMic && !r.speechStarted) { "echo syllables never barge in" }
    }
    check(gate.echoPeakRms >= 2400.0)

    // Sustained speech well above the echo for 280 ms barges in and reopens the microphone.
    val results = List(7) { block(4000.0, playing = true) }
    check(results.dropLast(1).none { it.speechStarted || it.uploadMic })
    check(results.last().speechStarted && results.last().uploadMic)

    // Unvoiced noise (clicks, hiss) never barges in, however loud.
    repeat(30) { check(!block(8000.0, playing = true, rate = 0.6).speechStarted) }

    // While the owner is already speaking, a reply never mutes them.
    check(block(3000.0, speaking = true, playing = true).uploadMic)

    // Echo statistics reset per reply; the noise floor is never learned from playback.
    val (average, peak) = gate.takeEcho()
    check(average > 0 && peak >= 8000.0 && gate.echoRms == 0.0 && gate.echoPeakRms == 0.0)
    check(gate.noiseRms < 200.0) { "noise floor ${gate.noiseRms} must not learn from reply echo" }

    println("PASS LiveVoiceGateTest: uplink silence during replies, echo-proof barge-in (sustained, voiced, above echo), local speech start/end")
}
