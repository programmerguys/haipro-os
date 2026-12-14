package org.agentos.agent.bridge.surface

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceInputTest {
  @Test fun handoffExpiresByMonotonicTimeAndRejectsOversizedRecords() {
    var time = 10L
    val slot = SurfaceHandoff { time }
    assertTrue(slot.put("test"))
    time += 5999
    assertEquals("test", slot.get())
    time++
    assertEquals(null, slot.get())
    assertTrue(slot.put("stale"))
    assertFalse(slot.put("a".repeat(4097)))
    assertEquals(null, slot.get())
  }

  @Test fun eachSessionOwnsExactlyOneLeaseUntilUpCancelOrDetach() {
    val a = SurfaceInput()
    val b = SurfaceInput()
    try {
      a.down()
      a.down()
      b.down()
      a.release()
      a.release()
      assertTrue(SurfaceInput.busy())
      b.release()
      assertFalse(SurfaceInput.busy())
      a.down()
      a.release()
      assertFalse(SurfaceInput.busy())
    } finally {
      a.release()
      b.release()
    }
  }
}
