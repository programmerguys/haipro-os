// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import androidx.compose.ui.geometry.Offset
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.agentos.agent.home.assistant.VoiceGesture
import org.agentos.agent.home.fusion.core.FusionTokens
import org.agentos.agent.home.ui.assistant.VoiceArcs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-6A local DoD: the wheel's geometry is the design board's, and a key never answers where an arc can. */
class VoiceWheelTest {
  /** The design board (`docs/fusion/board/src/board.src.js` `ARC`, `keyPos`), in its own numbers. */
  private val boardCx = 206.0
  private val boardCy = 917.0 + 274.35
  private val boardR2 = 563.7
  private val boardStep = 8.13
  private fun boardKey(index: Int): Pair<Double, Double> {
    val a = Math.toRadians(-90.0 + (index - 2) * boardStep)
    return (boardCx + boardR2 * cos(a)) to (boardCy + boardR2 * sin(a))
  }

  /** Hold surfaces: the board at 1×, a Pixel 9 (1080 × 2424), a wide tall panel. */
  private val surfaces = listOf(412f to 917f, 1080f to 2424f, 1440f to 3120f)

  @Test fun theFiveKeyCentresAreTheBoardsKeyPos() {
    for (index in 0 until VoiceWheel.KEYS) {
      val (x, y) = VoiceWheel.boardKey(index)
      val (bx, by) = boardKey(index)
      assertEquals("key $index x", bx, x.toDouble(), 0.01)
      assertEquals("key $index y", by, y.toDouble(), 0.01)
    }
    // And the board at 1× is the board: px == dp.
    val wheel = VoiceWheel(412f, 917f)
    for (index in 0 until VoiceWheel.KEYS) {
      assertEquals(boardKey(index).first, wheel.keyX(index).toDouble(), 0.01)
      assertEquals(boardKey(index).second, wheel.keyY(index).toDouble(), 0.01)
    }
  }

  @Test fun theKeyCentresMatchTheReferenceFrameE2() {
    // The reference frames' manifest, frame e2, anchors.wheelKey: the 64 dp boxes as measured from the board's DOM.
    // The board writes each key's left / top with one decimal, so a box is within 0.1 dp of keyPos (the audit
    // tolerance is 1 dp). The fourth is the selected key, drawn at 1.06 around the same centre.
    val boxes = listOf(Triple(16.19, 618.19, 64.0), Triple(94.3, 601.3, 64.0), Triple(174.0, 595.59, 64.0),
      Triple(251.77, 599.38, 67.84), Triple(331.8, 618.19, 64.0))
    boxes.forEachIndexed { index, (left, top, side) ->
      val (x, y) = VoiceWheel.boardKey(index)
      assertEquals("key $index centre x", left + side / 2, x.toDouble(), 0.1)
      assertEquals("key $index centre y", top + side / 2, y.toDouble(), 0.1)
    }
    assertEquals(67.84, VoiceWheel.KEY * FusionTokens.Size.Wheel.selectedScale.toDouble(), 0.001)
  }

  @Test fun theWheelScalesWithTheWidthAndHangsFromTheBottomEdgeLikeTheArcs() {
    for ((width, height) in surfaces) {
      val wheel = VoiceWheel(width, height)
      val arcs = VoiceArcs(width, height, 2.625f)
      assertEquals(arcs.center.x, wheel.centerX, 0.001f)
      assertEquals(arcs.center.y, wheel.centerY, 0.01f)
      assertEquals(arcs.radius, VoiceWheel.ARC_RADIUS * wheel.unit, 0.01f)
      for (index in 0 until VoiceWheel.KEYS) {
        val (bx, by) = boardKey(index)
        assertEquals(bx * wheel.unit, wheel.keyX(index).toDouble(), 0.02 * wheel.unit)
        // Bottom-anchored: the same distance above the bottom edge as on the 917 dp board.
        assertEquals((by - 917.0) * wheel.unit, (wheel.keyY(index) - height).toDouble(), 0.02 * wheel.unit)
      }
    }
  }

  @Test fun theTokensAreTheContractsNumbers() {
    assertEquals(412f, VoiceWheel.FRAME_WIDTH, 0f)
    assertEquals(917f, VoiceWheel.FRAME_HEIGHT, 0f)
    assertEquals(274.35f, VoiceWheel.CENTER_BELOW, 0f)
    assertEquals(483.7f, VoiceWheel.ARC_RADIUS, 0f)
    assertEquals(563.7f, VoiceWheel.RADIUS, 0f)
    assertEquals(8.13f, VoiceWheel.STEP_DEGREES, 0f)
    assertEquals(64f, VoiceWheel.KEY, 0f)
    assertEquals(42f, VoiceWheel.HIT_RADIUS, 0f)
    assertEquals(5, FusionTokens.Size.Wheel.keys)
    assertEquals(5, VoiceWheel.KEYS)
    listOf(-106.26f, -98.13f, -90f, -81.87f, -73.74f).forEachIndexed { index, degrees -> assertEquals(degrees, VoiceWheel.angle(index), 0.0001f) }
  }

  /**
   * The rule written a second time, the other way round: in board dp and polar coordinates, with doubles. Null
   * when the point is too close to an edge of a region for a float and a double to have to agree.
   */
  private fun reference(xDp: Double, yDp: Double): Int? {
    val dx = xDp - boardCx
    val dy = yDp - boardCy
    val fromCentre = hypot(dx, dy)
    val arcsEnd = 483.7 + 48.0
    if (abs(fromCentre - arcsEnd) < EDGE) return null
    if (fromCentre <= arcsEnd) return VoiceWheel.NONE
    val direction = Math.toDegrees(atan2(dy, dx))
    val nearest = Math.round((direction + 90.0) / boardStep).toInt() + 2
    var best = VoiceWheel.NONE
    var bestDistance = Double.MAX_VALUE
    var runnerUp = Double.MAX_VALUE
    for (index in (nearest - 1)..(nearest + 1)) {
      if (index !in 0 until 5) continue
      val (kx, ky) = boardKey(index)
      val distance = hypot(xDp - kx, yDp - ky)
      if (abs(distance - 42.0) < EDGE) return null
      if (distance > 42.0) continue
      if (distance < bestDistance) { runnerUp = bestDistance; bestDistance = distance; best = index } else if (distance < runnerUp) runnerUp = distance
    }
    if (best != VoiceWheel.NONE && runnerUp - bestDistance < EDGE) return null
    return best
  }

  @Test fun aHundredThousandRandomPointsHitWhatTheReferenceSays() {
    val random = Random(20261210L)
    for ((width, height) in surfaces) {
      val wheel = VoiceWheel(width, height)
      val unit = wheel.unit.toDouble()
      var compared = 0
      var hits = 0
      val perKey = IntArray(VoiceWheel.KEYS)
      repeat(100_000) { n ->
        // Half over the whole surface, half in the band the keys live in, so every region gets thousands of points.
        val x = random.nextFloat() * width
        val y = if (n % 2 == 0) random.nextFloat() * height else height - (360f - random.nextFloat() * 160f) * wheel.unit
        val expected = reference(x / unit, (y - height) / unit + 917.0) ?: return@repeat
        compared++
        val got = wheel.keyAt(x, y)
        assertEquals("($x, $y) on $width×$height", expected, got)
        if (got != VoiceWheel.NONE) { hits++; perKey[got]++ }
      }
      assertTrue("compared $compared", compared > 99_000)
      assertTrue("hits $hits", hits > 5_000)
      for (index in 0 until VoiceWheel.KEYS) assertTrue("key $index got ${perKey[index]} points", perKey[index] > 500)
    }
  }

  @Test fun aKeyNeverAnswersWhereAnArcDoes() {
    // The arcs' zone is the real one: VoiceArcs.zone with the slop AssistantSession.moveHold passes.
    val random = Random(7L)
    for ((width, height) in surfaces) {
      val wheel = VoiceWheel(width, height)
      val arcs = VoiceArcs(width, height, 2.625f)
      val slop = width * 16f / 412f
      var onArc = 0
      var onKey = 0
      repeat(100_000) {
        val x = random.nextFloat() * width
        val y = height - random.nextFloat() * 420f * wheel.unit
        val zone = arcs.zone(Offset(x, y), slop)
        val key = wheel.keyAt(x, y)
        if (zone != VoiceGesture.Zone.None) { onArc++; assertEquals("an arc and a key both answer ($x, $y)", VoiceWheel.NONE, key) }
        if (key != VoiceWheel.NONE) onKey++
      }
      assertTrue("arc points $onArc", onArc > 10_000)
      assertTrue("key points $onKey", onKey > 5_000)
    }
    // The constant behind it is the arcs' own reach: half their 64 dp stroke plus moveHold's 16 dp slop.
    val arcs = VoiceArcs(412f, 917f, 1f)
    assertEquals(VoiceWheel.ARC_REACH, arcs.stroke / 2f + 412f * 16f / 412f, 0.001f)
  }

  @Test fun theArcsReachEndsExactlyWhereTheDrawnKeysBeginAndTheDrawnShapesAreSixteenApart() {
    // Nearest point of a key's face to the centre, and the farthest point the arcs answer at.
    assertEquals(VoiceWheel.ARC_RADIUS + VoiceWheel.ARC_REACH, VoiceWheel.RADIUS - VoiceWheel.KEY / 2f, 0.001f)
    // Drawn: the 64 dp rim stroke of an arc ends at 483.7 + 32; a key's face begins at 563.7 − 32.
    val arcOuter = VoiceWheel.ARC_RADIUS + FusionTokens.Size.Arc.rimStroke.value / 2f
    assertEquals(16f, VoiceWheel.RADIUS - VoiceWheel.KEY / 2f - arcOuter, 0.001f)
  }

  @Test fun everyKeyAnswersOnItsWholeFaceAndTenDpAroundItExceptTowardsTheArcs() {
    for ((width, height) in surfaces) {
      val wheel = VoiceWheel(width, height)
      val u = wheel.unit
      for (index in 0 until VoiceWheel.KEYS) {
        val cx = wheel.keyX(index)
        val cy = wheel.keyY(index)
        assertEquals(index, wheel.keyAt(cx, cy))
        // Unit vector from the shared centre out through this key.
        val ox = (cx - wheel.centerX) / hypot(cx - wheel.centerX, cy - wheel.centerY)
        val oy = (cy - wheel.centerY) / hypot(cx - wheel.centerX, cy - wheel.centerY)
        for (step in 0 until 72) {
          val a = Math.toRadians(step * 5.0)
          val dx = cos(a).toFloat()
          val dy = sin(a).toFloat()
          // The face: 32 dp, tested just inside its edge.
          assertEquals("face of key $index at ${step * 5}°", index, wheel.keyAt(cx + dx * 31.5f * u, cy + dy * 31.5f * u))
          // Outside the 42 dp hit disc, away from the neighbours: nothing.
          if (abs(dx * -oy + dy * ox) < 0.3f && dx * ox + dy * oy > 0f) assertEquals(VoiceWheel.NONE, wheel.keyAt(cx + dx * 43f * u, cy + dy * 43f * u))
        }
        // Straight out (away from the arcs) the key forgives 10 dp; straight in it ends with its face.
        assertEquals(index, wheel.keyAt(cx + ox * 41f * u, cy + oy * 41f * u))
        assertEquals(VoiceWheel.NONE, wheel.keyAt(cx - ox * 33f * u, cy - oy * 33f * u))
      }
    }
  }

  @Test fun neighbouringKeysSplitTheirOverlapDownTheMiddle() {
    val wheel = VoiceWheel(1080f, 2424f)
    for (index in 0 until VoiceWheel.KEYS - 1) {
      val ax = wheel.keyX(index); val ay = wheel.keyY(index)
      val bx = wheel.keyX(index + 1); val by = wheel.keyY(index + 1)
      // Centres are 79.9 dp apart, so the 42 dp discs overlap by about 4 dp.
      assertEquals(79.92, hypot(bx - ax, by - ay) / wheel.unit.toDouble(), 0.02)
      val mx = (ax + bx) / 2f; val my = (ay + by) / 2f
      val tx = (bx - ax) / hypot(bx - ax, by - ay); val ty = (by - ay) / hypot(bx - ax, by - ay)
      assertEquals(index, wheel.keyAt(mx - tx * wheel.unit, my - ty * wheel.unit))
      assertEquals(index + 1, wheel.keyAt(mx + tx * wheel.unit, my + ty * wheel.unit))
    }
  }

  @Test fun aHoldThatNeverRisesToTheKeysNeverTouchesOne() {
    for ((width, height) in surfaces) {
      val wheel = VoiceWheel(width, height)
      // The finger starts on the navigation handle and may wander anywhere at or below the arcs.
      var y = height
      while (y > height - 220f * wheel.unit) {
        var x = 0f
        while (x <= width) { assertEquals(VoiceWheel.NONE, wheel.keyAt(x, y)); x += width / 64f }
        y -= 4f * wheel.unit
      }
      // Straight up the middle, between the arcs: nothing until the middle key's face.
      val top = wheel.keyY(2) + wheel.keyRadius
      y = height
      while (y > top + wheel.unit) { assertEquals(VoiceWheel.NONE, wheel.keyAt(width / 2f, y)); y -= wheel.unit }
      assertEquals(2, wheel.keyAt(width / 2f, top - wheel.unit))
    }
  }

  @Test fun pointsThatAreNotNumbersHitNothing() {
    val wheel = VoiceWheel(1080f, 2424f)
    assertEquals(VoiceWheel.NONE, wheel.keyAt(Float.NaN, 100f))
    assertEquals(VoiceWheel.NONE, wheel.keyAt(100f, Float.POSITIVE_INFINITY))
    assertEquals(VoiceWheel.NONE, wheel.keyAt(-1e9f, -1e9f))
  }

  private companion object {
    /**
     * Points within this many board dp of a region's edge are left out of the float-against-double comparison (the
     * arcs' edge also carries the wheel's 0.05 px rounding guard).
     */
    const val EDGE = 0.1
  }
}
