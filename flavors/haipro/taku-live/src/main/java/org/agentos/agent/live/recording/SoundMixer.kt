package org.agentos.agent.live.recording

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * The sound of a recording: what several sources hear, at the moment they heard it, as 16-bit mono at [RATE]. Where nobody
 * hears anything there is silence, so the sound is as long as the picture and stays in step with it, whatever the
 * microphone does in between. Sources write from their own threads.
 *
 * [startedAt] and every other time is [System.nanoTime].
 */
internal class SoundMixer(
    private val startedAt: Long,
) {
    private val ring = IntArray(RING)

    /** Samples since the start that [read] has handed out. */
    @Volatile var position = 0L
        private set

    fun samplesAt(nanos: Long) = (nanos - startedAt) / 1_000 * RATE / 1_000_000

    /** The next [count] samples. Nothing can be added to them afterwards. */
    @Synchronized
    fun read(count: Int) =
        ShortArray(count) {
            val at = ((position + it) % RING).toInt()
            limited(ring[at]).also { ring[at] = 0 }
        }.also { position += count }

    /** Loud parts are bent instead of cut off, which would crackle. */
    private fun limited(sample: Int): Short {
        val loud = abs(sample) - KNEE
        if (loud <= 0) return sample.toShort()
        val bent = (KNEE + ROOM * (1 - exp(-loud / ROOM))).toInt().coerceAtMost(Short.MAX_VALUE.toInt())
        return (if (sample < 0) -bent else bent).toShort()
    }

    /** [rate] must divide [RATE]. */
    inner class Source(
        rate: Int,
    ) {
        private val upsampler = Upsampler(RATE / rate)

        /** Where the next sample belongs, if nothing is missing. */
        private var next = NOWHERE
        private var fresh = 0

        /** How late the blocks of the last second were: the least of it is no delay but a gap, or a clock that runs differently. */
        private var least = Long.MAX_VALUE
        private var measured = 0
        private var surplus = 0L

        /** [pcm] has just been recorded. It is not changed. */
        fun write(
            pcm: ByteBuffer,
            bytes: Int,
            now: Long,
        ) {
            val count = minOf(bytes, pcm.limit()) / 2
            if (count == 0) return
            val samples = count * upsampler.factor
            synchronized(this@SoundMixer) {
                val late = samplesAt(now) - samples - next
                if (next == NOWHERE || late > GAP) {
                    place(samplesAt(now) - samples)
                } else {
                    follow(late, samples)
                }
                if (surplus > 0) {
                    surplus -= samples
                    return
                }
                add(pcm, count)
            }
        }

        private fun place(at: Long) {
            next = at
            fresh = 0
            upsampler.clear()
            forget()
        }

        private fun forget() {
            least = Long.MAX_VALUE
            measured = 0
            surplus = 0
        }

        private fun follow(
            late: Long,
            samples: Int,
        ) {
            least = minOf(least, late)
            measured += samples
            if (measured < RATE || surplus > 0) return
            val apart = least
            when {
                apart > SLACK -> place(next + apart)
                apart < -SLACK -> {
                    forget()
                    surplus = -apart
                }
                else -> forget()
            }
        }

        private fun add(
            pcm: ByteBuffer,
            count: Int,
        ) {
            fun sample(index: Int) = (pcm.get(2 * index).toInt() and 255) or (pcm.get(2 * index + 1).toInt() shl 8)
            for (index in 0 until count) {
                upsampler.push(sample(index).toFloat()) { value ->
                    val faded = if (fresh < FADE) value * fresh++ / FADE else value
                    if (next >= position && next < position + RING) ring[(next % RING).toInt()] += faded.toInt()
                    next++
                }
            }
        }
    }

    companion object {
        const val RATE = 48_000

        /** 2.7 s. The reader is [LAG_NANOS] behind. */
        private const val RING = 1 shl 17

        /** Blocks may arrive this late and still be heard in time. */
        const val LAG_NANOS = 500_000_000L

        private const val NOWHERE = Long.MIN_VALUE / 2

        /** 300 ms: the microphone was off. */
        private const val GAP = RATE * 3 / 10

        /** 20 ms, less than anyone notices. */
        private const val SLACK = RATE / 50L

        /** 5 ms, against the click at the beginning. */
        private const val FADE = RATE / 200

        private const val KNEE = 26_000
        private const val ROOM = 6_700.0
    }
}

/** Sound at a multiple of its rate, without the hiss that repeating or connecting the samples would add. */
internal class Upsampler(
    val factor: Int,
) {
    /** For each sample in between, how much the last [TAPS] original ones count. */
    private val kernel =
        Array(factor) { phase ->
            val length = factor * TAPS
            val weights =
                DoubleArray(TAPS) { tap ->
                    val at = tap * factor + phase
                    val x = PI * (at - length / 2) / factor
                    (if (x == 0.0) 1.0 else sin(x) / x) * (.5 - .5 * cos(2 * PI * at / length))
                }
            FloatArray(TAPS) { (weights[it] / weights.sum()).toFloat() }
        }
    private val past = FloatArray(TAPS)
    private var at = 0

    fun clear() = past.fill(0f)

    inline fun push(
        sample: Float,
        out: (Float) -> Unit,
    ) {
        if (factor == 1) return out(sample)
        remember(sample)
        for (phase in 0 until factor) out(between(phase))
    }

    fun remember(sample: Float) {
        at = (at + 1) % TAPS
        past[at] = sample
    }

    fun between(phase: Int): Float {
        val weights = kernel[phase]
        var sum = 0f
        for (tap in 0 until TAPS) sum += weights[tap] * past[(at - tap + TAPS) % TAPS]
        return sum
    }

    private companion object {
        const val TAPS = 16
    }
}
