package org.agentos.agent.live.qwen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class SpeechTurnsTest {
    private val heard = mutableListOf<String>()
    private var blocks = 0
    private var clock = 0
    private val turns =
        SpeechTurns(
            object : SpeechTurns.Listener {
                override fun started() {
                    heard += "start"
                    blocks = 0
                }

                override fun audio(pcm: ByteArray) {
                    blocks++
                }

                override fun ended() {
                    heard += "end"
                }

                override fun dropped() {
                    heard += "drop"
                }
            },
        )

    private fun feed(
        ms: Int,
        sample: (Int) -> Double,
    ) = repeat(ms / 40) {
        val pcm = ByteArray(SpeechTurns.BLOCK_BYTES)
        for (i in 0 until SpeechTurns.BLOCK) {
            val value = sample(clock++).toInt().coerceIn(-32_768, 32_767)
            pcm[2 * i] = value.toByte()
            pcm[2 * i + 1] = (value shr 8).toByte()
        }
        turns.feed(pcm)
    }

    private fun voice(
        ms: Int,
        loud: Double = 4_000.0,
    ) = feed(ms) { loud * sin(2 * PI * 180 * it / SpeechTurns.RATE) }

    private val random = Random(1)

    private fun room(
        ms: Int,
        loud: Double = 60.0,
    ) = feed(ms) { random.nextDouble(-loud, loud) }

    @Test fun aSentenceStartsWithItsFirstSyllableAndEndsAfterAPause() {
        room(1_000)
        voice(1_000)
        assertEquals(listOf("start"), heard)
        room(600)
        assertEquals("a pause for thought", listOf("start"), heard)
        room(80)
        assertEquals(listOf("start", "end"), heard)
        assertTrue("from 320 ms before the voice to 640 ms after it, was ${blocks * 40} ms", blocks * 40 in 1_900..2_100)
    }

    @Test fun oneSentenceWithGapsStaysOne() {
        room(400)
        repeat(4) {
            voice(400)
            room(400)
        }
        room(400)
        assertEquals(listOf("start", "end"), heard)
    }

    @Test fun knocksHissAndHumAreNotSpeech() {
        room(400)
        repeat(5) {
            voice(120, 12_000.0)
            room(400)
        }
        feed(2_000) { random.nextDouble(-6_000.0, 6_000.0) }
        feed(2_000) { 6_000 * sin(2 * PI * 50 * it / SpeechTurns.RATE) }
        assertEquals(emptyList<String>(), heard)
    }

    @Test fun thePhonesOwnTouchIsNotSpeechButAVoiceDuringItIsHeardWhole() {
        room(400)
        turns.hold()
        voice(240, 12_000.0)
        room(800)
        assertEquals(emptyList<String>(), heard)
        turns.hold()
        voice(1_000)
        room(700)
        assertEquals(listOf("start", "end"), heard)
        assertTrue("was ${blocks * 40} ms", blocks * 40 >= 1_000 + 640)
    }

    @Test fun aSteadyNoiseRaisesTheBarAndAVoiceAboveItIsStillHeard() {
        val fan = { i: Int -> 700 * sin(2 * PI * 300 * i / SpeechTurns.RATE) }
        feed(12_000, fan)
        heard.clear()
        feed(6_000, fan)
        assertEquals(emptyList<String>(), heard)
        voice(600, 6_000.0)
        feed(800, fan)
        assertEquals(listOf("start", "end"), heard)
    }

    @Test fun switchingOffInTheMiddleDropsTheSentence() {
        voice(600)
        turns.reset()
        turns.reset()
        assertEquals(listOf("start", "drop"), heard)
        voice(600)
        room(800)
        assertEquals(listOf("start", "drop", "start", "end"), heard)
    }

    @Test fun musicDoesNotHoldTheLineForever() {
        // It swells and fades like singing, so the bar never rises to it.
        feed(62_000) { 5_000 * sin(2 * PI * 220 * it / SpeechTurns.RATE) * (0.55 + 0.45 * sin(2 * PI * 0.5 * it / SpeechTurns.RATE)) }
        assertTrue(heard.toString(), "end" in heard)
    }
}
