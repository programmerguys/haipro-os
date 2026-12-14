package org.agentos.agent.bridge.surface

import org.junit.Assert.*
import org.junit.Test

class AnchorGeometryTest {
  private val origin = AnchorBox(50f, 20f, 100f, 40f)
  private val target = AnchorBox(10f, 130f, 200f, 80f)

  private fun scene(box: AnchorBox, revision: String? = "a", width: Int = 360) =
    AnchorScene(width, 600, revision).apply { record("opaque", box) }

  @Test fun firstFrameHasOriginalBoundsAndFinalFrameHasNoResidualTransform() {
    val delta = target.startingAt(origin)
    assertEquals(AnchorDelta(-10f, -130f, 0.5f, 0.5f), delta)
    assertEquals(origin, target.transformed(delta))
    assertEquals(target, target.transformed(delta.remaining(0f)))
    assertEquals(AnchorDelta(), scene(origin).match(scene(origin), reload = true)["opaque"])
  }

  @Test fun wideToNarrowContentUsesSharedEdgeAndRevealWithoutStretchingText() {
    val wide = AnchorBox(20f, 82f, 320f, 60f)
    val narrow = AnchorBox(260f, 20f, 80f, 40f)
    val back = scene(narrow).match(scene(wide), reload = true).getValue("opaque")
    assertEquals(AnchorDelta(0f, 72f, reveal = true), back)
    assertEquals(AnchorDelta(0f, -72f, reveal = true), wide.contentStart(narrow))
    assertEquals(AnchorDelta(40f, 0f), narrow.contentStart(narrow.copy(x = 300f)))
    val slightlyBigger = narrow.contentStart(narrow.copy(w = 84f, h = 42f))
    assertTrue(slightlyBigger.scaled)
    assertFalse(slightlyBigger.reveal)
    assertEquals(slightlyBigger.sx, slightlyBigger.sy, 0f)
  }

  @Test fun retargetAtTheVisibleFrameWithoutVisitingEitherPreviousEndpoint() {
    val step = target.startingAt(origin)
    val halfway = target.transformed(step.remaining(0.5f))
    assertEquals(AnchorBox(30f, 75f, 150f, 60f), halfway)
    assertEquals(halfway, origin.transformed(origin.startingAt(halfway)))
  }

  @Test fun duplicateHiddenOrUnmeasuredWrappersNeverAttachToAnotherProjection() {
    val old = scene(origin)
    old.record("opaque", null)
    old.record("opaque", target)
    assertTrue(scene(target).match(old, true).isEmpty())
    assertTrue(old.match(scene(origin), true).isEmpty())
    for (box in listOf(origin.copy(x = -100f), origin.copy(y = 600f), origin.copy(w = 0f),
        origin.copy(x = Float.NaN), origin.copy(h = Float.POSITIVE_INFINITY))) {
      assertTrue(scene(box).match(scene(target), true).isEmpty())
    }
    assertEquals(1, scene(origin.copy(y = -39f)).match(scene(target), true).size)
  }

  @Test fun dataOnlyChangesDoNotCompensateAgainAndViewportChangesDiscardStalePositions() {
    assertTrue(scene(target).match(scene(origin), reload = false).isEmpty())
    assertTrue(scene(target, null).match(scene(origin), reload = false).isEmpty())
    assertTrue(scene(target, "b").match(scene(origin, null), reload = false).isEmpty())
    assertEquals(1, scene(target, "b").match(scene(origin), reload = false).size)
    assertTrue(scene(target, "b", 410).match(scene(origin), reload = true).isEmpty())
  }

  @Test fun anExpandingLabelWaitsUntilItsNewWidthClearsTheMovingNeighbour() {
    val old = AnchorScene(400, 800, "old")
    old.record("day", AnchorBox(16f, 68f, 230f, 32f))
    old.record("level", AnchorBox(280f, 64f, 104f, 40f))
    val next = AnchorScene(400, 800, "new")
    val title = AnchorBox(16f, 64f, 368f, 32f)
    val bar = AnchorBox(16f, 108f, 368f, 56f)
    next.record("day", title)
    next.record("level", bar)
    val tracks = next.match(old, reload = true)
    val level = tracks.getValue("level")
    assertTrue(tracks.getValue("day").opacity(1f) > 0f)
    assertEquals(0f, level.opacity(1f), 0f)
    assertEquals(1f, level.opacity(0f), 0f)
    for (i in 0..100) {
      val t = i / 100f
      val a = title.transformed(tracks.getValue("day").remaining(t))
      val b = bar.transformed(level.remaining(t))
      if (a.intersects(b)) assertEquals(0f, level.opacity(t), 0f)
    }
  }
}
