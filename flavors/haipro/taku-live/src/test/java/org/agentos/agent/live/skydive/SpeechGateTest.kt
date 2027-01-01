package org.agentos.agent.live.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class SpeechGateTest {
    private var interrupts = 0
    private val gate = SpeechGate().also { it.onInterrupt = { interrupts++ } }
    private var clock = 0

    /** Feeds WebRTC's 10 ms buffers and returns whether every one of them left silent. */
    private fun feed(
        ms: Int,
        amplitude: Double,
        hertz: Double = 180.0,
        sample: (Int) -> Double = { amplitude * sin(2 * PI * hertz * it / 48_000) },
    ): Boolean {
        var silent = true
        repeat(ms / 10) {
            val buffer = ByteBuffer.allocateDirect(960)
            for (i in 0 until 480) {
                val value = sample(clock++).toInt()
                buffer.put(i * 2, value.toByte())
                buffer.put(i * 2 + 1, (value shr 8).toByte())
            }
            gate.filter(buffer, 960)
            silent = silent && (0 until 960).all { buffer.get(it) == 0.toByte() }
        }
        return silent
    }

    @Test fun nothingIsChangedWhileThePhoneIsQuiet() {
        val buffer = ByteBuffer.allocateDirect(960).put(10, 7)
        gate.filter(buffer, 960)
        assertEquals(7.toByte(), buffer.get(10))
        feed(1_000, 8_000.0)
        assertEquals(0, interrupts)
    }

    @Test fun theUploadIsSilentWhileThePhoneSpeaksEvenWhenTheUserTalks() {
        gate.speaking = true
        assertTrue(feed(1_200, 300.0))
        assertTrue(feed(1_000, 8_000.0))
        assertEquals(1, interrupts)
    }

    @Test fun talkingOverTheEchoInterruptsOnceAndOnlyWhenItLasts() {
        gate.speaking = true
        feed(1_200, 400.0)
        feed(200, 8_000.0)
        assertEquals("a knock or a cough", 0, interrupts)
        feed(600, 400.0)
        feed(400, 8_000.0)
        assertEquals(1, interrupts)
        feed(2_000, 8_000.0)
        assertEquals(1, interrupts)
    }

    @Test fun theEchoOfTheReplyDoesNotInterruptIt() {
        gate.speaking = true
        feed(10_000, 0.0) { 2_500 * sin(2 * PI * 200 * it / 48_000) * (0.6 + 0.4 * sin(2 * PI * 4 * it / 48_000)) }
        assertEquals(0, interrupts)
    }

    @Test fun loudBurstsOfEchoDoNotInterrupt() {
        // As measured on the phone: up to 280 ms at full level, more at the start while the canceller adapts.
        gate.speaking = true
        feed(600, 9_000.0)
        repeat(20) {
            feed(280, 8_000.0)
            feed(240, 200.0)
        }
        assertEquals(0, interrupts)
    }

    @Test fun aSentenceWithShortGapsInterrupts() {
        gate.speaking = true
        feed(1_200, 500.0)
        repeat(3) {
            feed(200, 5_000.0)
            feed(40, 200.0)
        }
        assertEquals(1, interrupts)
    }

    @Test fun hissAndHumAreNotAVoice() {
        val random = Random(1)
        gate.speaking = true
        feed(1_200, 100.0)
        feed(1_000, 0.0) { random.nextDouble(-9_000.0, 9_000.0) }
        feed(1_000, 9_000.0, hertz = 50.0)
        assertEquals(0, interrupts)
    }

    @Test fun itMeasuresTheSameAtTheRateOfTheOtherBackend() {
        val slow = SpeechGate(16_000).also { it.onInterrupt = { interrupts++ } }
        slow.speaking = true
        var at = 0
        fun feed(ms: Int, hertz: Double, amplitude: Double) = repeat(ms / 10) {
            val buffer = ByteBuffer.allocate(320)
            for (i in 0 until 160) (amplitude * sin(2 * PI * hertz * at++ / 16_000)).toInt().let {
                buffer.put(i * 2, it.toByte())
                buffer.put(i * 2 + 1, (it shr 8).toByte())
            }
            slow.filter(buffer, 320)
        }
        feed(1_200, 180.0, 300.0)
        feed(1_000, 50.0, 8_000.0)
        assertEquals("a hum", 0, interrupts)
        feed(4_000, 180.0, 300.0)
        feed(600, 180.0, 8_000.0)
        assertEquals(1, interrupts)
    }

    @Test fun everyReplyMeasuresItsOwnEcho() {
        gate.speaking = true
        feed(1_200, 400.0)
        feed(400, 8_000.0)
        gate.speaking = false
        assertTrue("the user is heard again", !feed(100, 8_000.0))
        gate.speaking = true
        feed(1_200, 400.0)
        feed(400, 8_000.0)
        assertEquals(2, interrupts)
    }
}
