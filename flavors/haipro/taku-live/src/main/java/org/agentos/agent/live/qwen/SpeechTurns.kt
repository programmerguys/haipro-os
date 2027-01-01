package org.agentos.agent.live.qwen

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Finds where the user starts and stops talking. The phone has to do this itself: while the service does it, it takes no
 * new picture between two spoken requests, and an action's result could not be checked. A useful side effect is that no
 * sound leaves the phone while nobody talks. Noise that passes for a voice is dropped later, when the service hears no
 * words in it.
 */
internal class SpeechTurns(
    private val listener: Listener,
) {
    /** Called on the recording thread. */
    interface Listener {
        fun started()

        /** Between [started] and [ended], beginning shortly before the voice. */
        fun audio(pcm: ByteArray)

        fun ended()

        /** The recording stopped in the middle of a sentence. */
        fun dropped()
    }

    private val before = ArrayDeque<ByteArray>()
    private var talking = false

    /** One bit for each of the last [WINDOW] blocks, set for a voice. */
    private var voiced = 0
    private var quiet = 0
    private var length = 0
    private var held = 0
    private var floor = FIRST_FLOOR

    /** One block of [BLOCK_BYTES], 16-bit mono at [RATE]. */
    fun feed(pcm: ByteArray) {
        var power = 0.0
        var crossings = 0
        var last = 0
        for (i in 0 until BLOCK) {
            val sample = (pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)
            power += sample.toDouble() * sample
            if ((sample < 0) != (last < 0) && abs(sample - last) > 1) crossings++
            last = sample
        }
        val rms = sqrt(power / BLOCK)
        // The quietest recent moment, so a sentence with its gaps cannot raise it but a fan can.
        floor = minOf(floor * RISE, rms.coerceAtLeast(MIN_FLOOR), MAX_FLOOR)
        if (talking) {
            listener.audio(pcm)
            length++
            // Consonants are noisy and endings are soft, so it takes less to go on than to start.
            quiet = if (rms > maxOf(GO_ON_RMS, floor * GO_ON_RATIO)) 0 else quiet + 1
            if (quiet >= SILENCE || length >= LONGEST) {
                talking = false
                clear()
                listener.ended()
            }
            return
        }
        before.addLast(pcm)
        if (before.size > LEAD) before.removeFirst()
        if (held > 0) {
            held--
            voiced = 0
            return
        }
        val voice = rms > maxOf(START_RMS, floor * START_RATIO) && crossings.toDouble() / BLOCK in VOICED
        voiced = (voiced shl 1 or if (voice) 1 else 0) and (1 shl WINDOW) - 1
        if (Integer.bitCount(voiced) < SUSTAINED) return
        talking = true
        listener.started()
        before.forEach(listener::audio)
        clear()
    }

    /**
     * The phone is touching its own screen. Keys vibrate, and the microphone next to the motor hears a voice in that. A
     * sentence that begins now is found a little later and still whole.
     */
    fun hold() {
        held = HOLD
    }

    /** Recording stopped, or what comes next is not the user. */
    fun reset() {
        clear()
        if (!talking) return
        talking = false
        listener.dropped()
    }

    private fun clear() {
        before.clear()
        voiced = 0
        quiet = 0
        length = 0
    }

    companion object {
        const val RATE = 16_000

        /** 40 ms. */
        const val BLOCK = RATE / 25
        const val BLOCK_BYTES = BLOCK * 2

        /** 160 of 240 ms: longer than a knock, shorter than "停". */
        private const val WINDOW = 6
        private const val SUSTAINED = 4

        /** 320 ms. */
        private const val HOLD = 8

        /** 480 ms before the decision, so the first syllable is whole, also after [HOLD]. */
        private const val LEAD = HOLD + SUSTAINED

        /** 640 ms. Shorter cuts people off who think in the middle of a sentence, longer makes every answer wait. */
        private const val SILENCE = 16

        /** How long ago the last word was when [Listener.ended] comes. */
        const val SILENCE_MS = SILENCE * 40L

        /** One minute. Music must not hold the line forever. */
        private const val LONGEST = 60 * 25

        private const val START_RMS = 350.0
        private const val START_RATIO = 3.0
        private const val GO_ON_RMS = 200.0
        private const val GO_ON_RATIO = 2.0

        private const val FIRST_FLOOR = 100.0
        private const val MIN_FLOOR = 10.0
        private const val MAX_FLOOR = 1_500.0

        /** Per block: a quarter louder each second. */
        private const val RISE = 1.01

        /** Zero crossings per sample, the same range as [org.agentos.agent.live.skydive.SpeechGate]. */
        private val VOICED = 0.015..0.40
    }
}
