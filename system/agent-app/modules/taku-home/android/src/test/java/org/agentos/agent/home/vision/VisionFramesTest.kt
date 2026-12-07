package org.agentos.agent.home.vision

import org.agentos.agent.home.providerOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionFramesTest {
  @Test fun camera_frames_scale_down_to_640_wide_and_keep_even_sides() {
    assertEquals(640 to 480, VisionFrames.scaled(1280, 960, VisionFrames.CAMERA_WIDTH))
    assertEquals(640 to 852, VisionFrames.scaled(1080, 1440, VisionFrames.CAMERA_WIDTH))
    // Never scaled up.
    assertEquals(320 to 240, VisionFrames.scaled(320, 240, VisionFrames.CAMERA_WIDTH))
    assertEquals(720 to 1600, VisionFrames.scaled(1080, 2400, VisionFrames.SCREEN_WIDTH))
  }

  @Test fun camera_stream_is_the_smallest_size_that_still_covers_640() {
    val sizes = listOf(1920 to 1080, 640 to 480, 320 to 240, 1280 to 720)
    assertEquals(640 to 480, VisionFrames.cameraSize(sizes))
    assertEquals(320 to 240, VisionFrames.cameraSize(listOf(176 to 144, 320 to 240)))
    assertNull(VisionFrames.cameraSize(emptyList()))
  }

  @Test fun quality_steps_down_to_a_floor_then_gives_up() {
    assertEquals(50, VisionFrames.lowerQuality(65))
    assertEquals(VisionFrames.MIN_QUALITY, VisionFrames.lowerQuality(40))
    assertNull(VisionFrames.lowerQuality(VisionFrames.MIN_QUALITY))
    assertEquals(256 * 1024, VisionFrames.MAX_FRAME_BYTES)
  }

  @Test fun rotation_follows_the_camera2_jpeg_orientation_formula() {
    assertEquals(90, VisionFrames.cameraRotation(90, 0, front = false))
    assertEquals(270, VisionFrames.cameraRotation(270, 0, front = true))
    assertEquals(180, VisionFrames.cameraRotation(90, 90, front = false))
    assertEquals(180, VisionFrames.cameraRotation(270, 90, front = true))
  }

  @Test fun at_most_one_frame_per_interval() {
    val throttle = FrameThrottle(VisionFrames.SEND_INTERVAL_MS)
    assertTrue(throttle.allow(10_000))
    assertFalse(throttle.allow(10_999))
    assertTrue(throttle.allow(11_000))
    throttle.reset()
    assertTrue(throttle.allow(11_001))
  }

  @Test fun frame_params_carry_the_engine_session_source_and_jpeg() {
    val params = LiveFrameChannel.params("engine-7", "screen", byteArrayOf(1, 2, 3))
    assertEquals("engine-7", params.getString("sessionId"))
    assertEquals("screen", params.getString("source"))
    assertEquals("image/jpeg", params.getString("mimeType"))
    assertEquals("AQID", params.getString("data"))
    assertEquals(setOf("sessionId", "source", "mimeType", "data"), params.keys().asSequence().toSet())
  }

  @Test(expected = IllegalArgumentException::class) fun unknown_frame_sources_are_refused() {
    LiveFrameChannel.params("engine-7", "microphone", byteArrayOf())
  }

  @Test fun provider_reads_the_assistant_and_taku_audio_shapes() {
    assertEquals("fal-grok", providerOf(JSONObject().put("provider", "fal-grok")))
    assertEquals("gemini-live", providerOf(JSONObject().put("live", JSONObject().put("profileId", "gemini-live"))))
    assertNull(providerOf(JSONObject().put("provider", "openai")))
    assertNull(providerOf(null))
  }
}
