package org.agentos.agent.live.skydive

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Keeps the phone from hearing itself. While a reply is audible the upload carries silence, and only the user talking
 * clearly over it is reported, through [onInterrupt]. The idea is the Audio Engine's `LiveVoiceGate`: voiced, sustained
 * and above the echo that is left after cancellation. The numbers were measured on a Pixel 9 with Fish Audio voices at
 * three volumes. What the canceller leaves is as loud as a person, but only in short bursts: never more than 7 of 12
 * blocks, after a first second in which it still adapts. The phone's own Matcha voice leaves far more, up to 12 of 12,
 * so its replies ignore [onInterrupt].
 */
internal class SpeechGate(
    private val rate: Int = 48_000,
) {
    /** 40 ms. */
    private val block = rate / 25

    /** Crossings per sample: the same voice has fewer at a higher rate. */
    private val voice = VOICED_HERTZ.start / rate..VOICED_HERTZ.endInclusive / rate

    /** Set from any thread. Each new value starts a new measurement. */
    @Volatile var speaking = false

    /** Called on the recording thread, at most once for each time [speaking] becomes true. */
    @Volatile var onInterrupt: () -> Unit = {}

    private var active = false
    private var fired = false
    private var measured = 0
    /** One bit for each of the last [WINDOW] blocks, set when the user seemed to talk. */
    private var voiced = 0
    private var echo = 0.0

    // One block of sound, collected from the recorder's 10 ms buffers.
    private var samples = 0
    private var power = 0.0
    private var crossings = 0
    private var last = 0

    /** The recording thread, before [buffer] is sent: 16-bit mono at [rate]. */
    fun filter(
        buffer: ByteBuffer,
        bytes: Int,
    ) {
        if (speaking != active) {
            active = speaking
            fired = false
            measured = 0
            voiced = 0
            echo = 0.0
            clearBlock()
        }
        if (!active) return
        val end = minOf(bytes, buffer.limit())
        var index = 0
        while (index + 1 < end) {
            val sample = (buffer.get(index).toInt() and 255) or (buffer.get(index + 1).toInt() shl 8)
            buffer.put(index, 0)
            buffer.put(index + 1, 0)
            power += sample.toDouble() * sample
            if ((sample < 0) != (last < 0) && abs(sample - last) > 1) crossings++
            last = sample
            if (++samples == block) {
                measure(sqrt(power / block), crossings.toDouble() / block)
                clearBlock()
            }
            index += 2
        }
    }

    private fun clearBlock() {
        samples = 0
        power = 0.0
        crossings = 0
    }

    private fun measure(
        rms: Double,
        crossingRate: Double,
    ) {
        val talking = measured >= WARMUP && crossingRate in voice && rms > maxOf(MIN_RMS, echo * ECHO_RATIO)
        voiced = (voiced shl 1 or if (talking) 1 else 0) and (1 shl WINDOW) - 1
        // The echo estimate holds still while the user talks, so their own voice cannot raise the bar.
        if (!talking) {
            echo = if (measured == 0) rms else echo * (1 - SMOOTHING) + rms * SMOOTHING
        }
        measured++
        if (Integer.bitCount(voiced) < SUSTAINED || fired) return
        fired = true
        onInterrupt()
    }

    private companion object {
        /** The first second only measures the echo. */
        const val WARMUP = 25

        /** 360 of 480 ms: a sentence has gaps. */
        const val WINDOW = 12
        const val SUSTAINED = 9
        const val MIN_RMS = 900.0
        const val ECHO_RATIO = 2.0
        const val SMOOTHING = 0.05

        /** Crossings in a second. `LiveVoiceGate` counts 0.015 to 0.40 for each sample at 16 kHz. */
        val VOICED_HERTZ = 240.0..6_400.0
    }
}
