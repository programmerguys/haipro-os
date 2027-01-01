package org.agentos.agent.live.recording

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.time.LocalDateTime

class RecordingFileTest {
    private class Entry(
        val unpublishable: Boolean = false,
    ) : RecordingEntry {
        val events = mutableListOf<String>()
        override val path = "Movies/TakuLive/taku_live_20261217_200500.mp4"

        override fun publish() {
            events += "publish"
            if (unpublishable) throw IOException()
        }

        override fun discard() {
            events += "discard"
        }
    }

    private val states = mutableListOf<RecordingState>()
    private val file = RecordingFile(states::add) { 1_000 }

    @Test
    fun `a whole session is saved once`() {
        val entry = Entry()
        file.created(entry)
        file.running()
        file.saving()
        file.ended(playable = true)
        file.ended(playable = false, problem = "late")
        file.dropped()
        assertEquals(listOf(RecordingState.Running(1_000), RecordingState.Saving, RecordingState.Saved(entry.path)), states)
        assertEquals(listOf("publish"), entry.events)
    }

    @Test
    fun `what was filmed before a problem is kept and the reason told`() {
        val entry = Entry()
        file.created(entry)
        file.running()
        file.ended(playable = true, problem = "full")
        assertEquals(RecordingState.Saved(entry.path, "full"), states.last())
    }

    @Test
    fun `an unplayable file does not stay`() {
        val entry = Entry()
        file.created(entry)
        file.running()
        file.ended(playable = false, problem = "broken")
        assertEquals(RecordingState.Failed("broken"), states.last())
        assertEquals(listOf("discard"), entry.events)
    }

    @Test
    fun `a file that cannot be shown in the gallery does not stay`() {
        val entry = Entry(unpublishable = true)
        file.created(entry)
        file.running()
        file.saving()
        file.ended(playable = true)
        assertEquals(RecordingState.Failed("无法保存到相册"), states.last())
        assertEquals(listOf("publish", "discard"), entry.events)
    }

    @Test
    fun `no file is needed to fail`() {
        file.ended(playable = false, problem = "no space")
        assertEquals(listOf<RecordingState>(RecordingState.Failed("no space")), states)
    }

    @Test
    fun `a session that never began leaves nothing`() {
        val entry = Entry()
        file.created(entry)
        file.running()
        file.saving()
        file.dropped()
        assertEquals(RecordingState.Off, states.last())
        assertEquals(listOf("discard"), entry.events)
    }

    @Test
    fun `the name sorts by time`() {
        assertEquals("taku_live_20260102_030405.mp4", RecordingFile.name(LocalDateTime.of(2026, 1, 2, 3, 4, 5)))
    }
}
