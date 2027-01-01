package org.agentos.agent.live.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class SoundMixerTest {
    private val start = 5_000_000_000L
    private val mixer = SoundMixer(start)

    private fun at(millis: Int) = start + millis * 1_000_000L

    /** [millis] of a tone that began with the recording. */
    private fun tone(
        rate: Int,
        from: Int,
        millis: Int,
        hertz: Int = 440,
        loud: Int = 8_000,
    ) = pcm(rate * millis / 1_000) { (loud * sin(2 * PI * hertz * (from * rate / 1_000 + it) / rate)).toInt() }

    private fun pcm(
        count: Int,
        sample: (Int) -> Int,
    ): ByteBuffer {
        val buffer = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { buffer.putShort(2 * it, sample(it).toShort()) }
        return buffer
    }

    private fun SoundMixer.Source.hears(
        from: Int,
        until: Int,
        block: Int = 10,
        late: (Int) -> Int = { 0 },
    ) {
        for (time in from until until step block) tone(48_000, time, block).let { write(it, it.limit(), at(time + block + late(time))) }
    }

    private fun read(millis: Int) = mixer.read(millis * 48)

    private fun ShortArray.part(
        from: Int,
        until: Int,
    ) = copyOfRange(from * 48, until * 48)

    private fun ShortArray.loudness() = sqrt(sumOf { it.toDouble() * it } / size)

    private fun ShortArray.loudest() = maxOf { abs(it.toInt()) }

    /** The largest step between two samples. A tone of 440 Hz moves by a few hundred, a click by thousands. */
    private fun ShortArray.step() = (1 until size).maxOf { abs(this[it] - this[it - 1]) }

    @Test
    fun `sound is where it was heard and everything else is silence`() {
        mixer.Source(48_000).hears(300, 500)
        val heard = read(1_000)
        assertEquals(48_000L, mixer.position)
        assertEquals(0, heard.part(0, 299).loudest())
        assertEquals(8_000 / sqrt(2.0), heard.part(310, 490).loudness(), 100.0)
        assertEquals(0, heard.part(501, 1_000).loudest())
    }

    @Test
    fun `a microphone at another rate sounds the same`() {
        for (rate in listOf(16_000, 24_000)) {
            val mixer = SoundMixer(start)
            val source = mixer.Source(rate)
            for (time in 0 until 500 step 40) tone(rate, time, 40).let { source.write(it, it.limit(), at(time + 40)) }
            val heard = mixer.read(500 * 48)
            assertEquals("$rate", 8_000 / sqrt(2.0), heard.part(50, 450).loudness(), 100.0)
            // Repeated samples would jump three times as far.
            assertTrue("$rate: ${heard.step()}", heard.step() < 8_000 * 2 * PI * 440 / 48_000 * 1.2)
        }
    }

    @Test
    fun `blocks that arrive unevenly leave no gap`() {
        val late = listOf(0, 18, 9, 3, 25, 1)
        mixer.Source(48_000).hears(0, 2_500) { late[it / 10 % late.size] }
        val heard = read(2_500).part(20, 2_480)
        assertTrue("${heard.step()}", heard.step() < 600)
        assertEquals(8_000 / sqrt(2.0), heard.loudness(), 100.0)
    }

    @Test
    fun `sound stays in step with a microphone that runs slow`() {
        // Every second is 10 ms short, as if the recorder had lost some.
        val source = mixer.Source(48_000)
        var now = 0.0
        repeat(1_000) {
            now += 10.1
            tone(48_000, it * 10, 10).let { pcm -> source.write(pcm, pcm.limit(), start + (now * 1_000_000).toLong()) }
            if (it % 10 == 9 && now > 600) mixer.read(((now - 500) * 48).toInt() - mixer.position.toInt())
        }
        val rest = mixer.read((600 * 48))
        // The last block ended at the very end: 500 ms ahead of the reader, give or take what is tolerated.
        val end = rest.indexOfLast { abs(it.toInt()) > 1_000 } / 48
        assertTrue("$end", end in 400..520)
    }

    @Test
    fun `a pause is kept as long as it was`() {
        val source = mixer.Source(48_000)
        source.hears(0, 500)
        source.hears(1_200, 1_500)
        val heard = read(2_000)
        assertEquals(0, heard.part(501, 1_199).loudest())
        assertTrue(heard.part(1_210, 1_490).loudness() > 5_000)
        assertEquals(0, heard.part(1_501, 2_000).loudest())
    }

    @Test
    fun `two voices at once do not crackle`() {
        val one = mixer.Source(48_000)
        val other = mixer.Source(48_000)
        for (time in 0 until 1_000 step 10) {
            for ((source, hertz) in listOf(one to 440, other to 441)) {
                tone(48_000, time, 10, hertz, 30_000).let { source.write(it, it.limit(), at(time + 10)) }
            }
        }
        val heard = read(1_000)
        assertTrue(heard.loudest() in 26_000..32_767)
        // Cutting off at the limit, or turning over, would jump.
        assertTrue("${heard.step()}", heard.step() < 4_000)
    }

    @Test
    fun `what comes after its time was handed out is left out`() {
        val source = mixer.Source(48_000)
        read(1_000)
        source.hears(0, 500)
        assertEquals(0, read(1_000).loudest())
    }
}
