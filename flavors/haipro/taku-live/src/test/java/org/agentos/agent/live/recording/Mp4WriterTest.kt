package org.agentos.agent.live.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class Mp4WriterTest {
    private class Tape : Container<String> {
        val events = mutableListOf<String>()

        override fun add(format: String): Int = events.count { it.startsWith("add") }.also { events += "add $format" }

        override fun start() {
            events += "start"
        }

        override fun write(
            track: Int,
            data: ByteBuffer,
            size: Int,
            micros: Long,
            key: Boolean,
        ) {
            assertEquals(size, data.remaining())
            events += "$track@$micros:${data.get(data.position())}" + if (key) " key" else ""
        }

        override fun end(
            track: Int,
            micros: Long,
        ) {
            events += "$track ends@$micros"
        }

        override fun stop() {
            events += "stop"
        }

        override fun release() {
            events += "release"
        }
    }

    private val tape = Tape()
    private val writer = Mp4Writer(tape)

    private fun Mp4Writer<String>.picture(
        micros: Long,
        key: Boolean = false,
        content: Byte = 1,
    ) = sample(Track.PICTURE, ByteBuffer.wrap(byteArrayOf(9, content)).apply { position(1) }, micros, key)

    private fun Mp4Writer<String>.sound(micros: Long) = sample(Track.SOUND, ByteBuffer.wrap(byteArrayOf(2)), micros, true)

    @Test
    fun `waits for both tracks and then writes what came before`() {
        writer.format(Track.SOUND, "aac")
        writer.sound(0)
        val reused = ByteBuffer.wrap(byteArrayOf(7))
        writer.sample(Track.PICTURE, reused, 5, true)
        reused.put(0, 8)
        assertTrue(tape.events.isEmpty())
        writer.format(Track.PICTURE, "avc")
        writer.sound(21_333)
        assertTrue(writer.close(40_000))
        assertEquals(listOf("add avc", "add aac", "start", "1@0:2 key", "0@5:7 key", "1@21333:2 key", "0 ends@40000", "stop", "release"), tape.events)
        assertEquals(3L, writer.bytes)
    }

    @Test
    fun `begins with a complete picture and never goes back in time`() {
        writer.format(Track.PICTURE, "avc")
        writer.format(Track.SOUND, "aac")
        writer.picture(1)
        writer.picture(-30, key = true)
        writer.picture(-10)
        writer.picture(500)
        writer.picture(400)
        writer.close(100)
        assertEquals(listOf("0@0:1 key", "0@1:1", "0@500:1", "0@501:1", "0 ends@502", "stop", "release"), tape.events.drop(3))
    }

    @Test
    fun `goes on without the sound when its encoder fails`() {
        writer.sound(0)
        writer.format(Track.PICTURE, "avc")
        writer.picture(0, key = true)
        writer.without(Track.SOUND)
        writer.sound(10)
        assertTrue(writer.close(20))
        assertEquals(listOf("add avc", "start", "0@0:1 key", "0 ends@20", "stop", "release"), tape.events)
    }

    @Test
    fun `without a picture there is no film`() {
        writer.format(Track.PICTURE, "avc")
        writer.format(Track.SOUND, "aac")
        writer.sound(0)
        assertFalse(writer.close(20))
        assertEquals("release", tape.events.last())
        assertFalse("stop" in tape.events)

        val none = Tape()
        assertFalse(Mp4Writer(none).close(0))
        assertEquals(listOf("release"), none.events)
    }
}
