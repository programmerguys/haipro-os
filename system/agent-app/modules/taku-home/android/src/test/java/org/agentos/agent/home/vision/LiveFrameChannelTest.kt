package org.agentos.agent.home.vision

import org.junit.Assert.*
import org.junit.Test

/** LiveTalk owns the attachment: frames follow the live engine session and stop with it. */
class LiveFrameChannelTest {
  @Test fun attachmentFollowsTheEngineSessionThatOwnsIt() {
    LiveFrameChannel.detach("old")
    LiveFrameChannel.attach("old") { _, _ -> "1" }
    assertTrue(LiveFrameChannel.attached)
    LiveFrameChannel.attach("new") { _, _ -> "2" }
    // A late release of the replaced engine session keeps the newer attachment.
    LiveFrameChannel.detach("old")
    assertTrue(LiveFrameChannel.attached)
    LiveFrameChannel.detach("new")
    assertFalse(LiveFrameChannel.attached)
    assertFalse(LiveFrameChannel.publish("camera", byteArrayOf(1, 2, 3)))
  }

  @Test fun paramsAreTheEngineFrameShape() {
    val params = LiveFrameChannel.params("engine-1", "screen", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
    assertEquals(setOf("sessionId", "source", "mimeType", "data"), params.keys().asSequence().toSet())
    assertEquals("engine-1", params.getString("sessionId"))
    assertEquals("image/jpeg", params.getString("mimeType"))
    assertEquals("/9j/", params.getString("data"))
    assertThrows(IllegalArgumentException::class.java) { LiveFrameChannel.params("e", "mic", byteArrayOf(1)) }
  }
}
