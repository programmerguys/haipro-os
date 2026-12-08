package org.agentos.agent.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceMirrorGeometryTest {
  @Test
  fun mapToFrameHandlesFitCenterMarginsAndPixels() {
    val center = WorkspaceMirrorGeometry.mapToFrame(1080, 1280, 720, 1280, 540f, 640f)
    assertNotNull(center)
    assertEquals(360f, center!!.x, 0.01f)
    assertEquals(640f, center.y, 0.01f)

    // Pillarboxed side margins return null.
    assertNull(WorkspaceMirrorGeometry.mapToFrame(1080, 1280, 720, 1280, 100f, 640f))
    assertNull(WorkspaceMirrorGeometry.mapToFrame(1080, 1280, 720, 1280, 950f, 640f))
    // Invalid dimensions return null.
    assertNull(WorkspaceMirrorGeometry.mapToFrame(0, 1280, 720, 1280, 100f, 640f))
  }

  @Test
  fun classifyGestureSeparatesTapAndSwipe() {
    val tap = WorkspaceMirrorGeometry.classifyGesture(
      WorkspaceMirrorGeometry.FramePoint(100f, 200f),
      WorkspaceMirrorGeometry.FramePoint(104f, 203f),
      120L,
    )
    assertEquals("tap", tap["type"])
    assertEquals(104, tap["x"])
    assertEquals(203, tap["y"])

    val swipe = WorkspaceMirrorGeometry.classifyGesture(
      WorkspaceMirrorGeometry.FramePoint(100f, 600f),
      WorkspaceMirrorGeometry.FramePoint(100f, 200f),
      50L,
    )
    assertEquals("swipe", swipe["type"])
    assertEquals(100, swipe["fromX"])
    assertEquals(600, swipe["fromY"])
    assertEquals(100, swipe["toX"])
    assertEquals(200, swipe["toY"])
    assertEquals(150, swipe["durationMs"])
  }
}
