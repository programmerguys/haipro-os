// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionSurfaces.Cause
import org.agentos.agent.home.fusion.core.FusionSurfaces.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Red line R1 (contract §2.8): the surface × cause matrix, every one of the 56 pairs (15 legal). */
class FusionSurfacesTest {
  private val legal = mapOf(
    Surface.Hint to setOf(Cause.UserActionResult, Cause.TaskFailureOutsideChat),
    Surface.NeedsCard to setOf(Cause.TaskNeeds),
    Surface.ReplyCard to setOf(Cause.UserTouch, Cause.UserKey, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.AskBar to setOf(Cause.UserKey, Cause.UserTouch, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.DraftCard to setOf(Cause.UserActionResult),
    Surface.SelectionBar to setOf(Cause.UserSelectionMenu),
    Surface.ShareCard to setOf(Cause.UserShare),
    Surface.Wheel to setOf(Cause.UserTouch),
  )

  @Test fun theMatrixIsExactlyTheContractTable() {
    assertEquals(8, Surface.values().size)
    assertEquals(7, Cause.values().size)
    var allowed = 0
    for (surface in Surface.values()) for (cause in Cause.values()) {
      val expected = legal.getValue(surface).contains(cause)
      assertEquals("$surface × $cause", expected, FusionSurfaces.allowed(surface, cause))
      if (expected) allowed++
    }
    assertEquals(15, allowed)
  }

  @Test fun showRunsLegalPairsAndThrowsForEveryOtherPair() {
    for (surface in Surface.values()) for (cause in Cause.values()) {
      var ran = false
      if (legal.getValue(surface).contains(cause)) {
        assertEquals(7, FusionSurfaces.show(surface, cause) { ran = true; 7 })
        assertTrue(ran)
      } else {
        try {
          FusionSurfaces.show(surface, cause) { ran = true }
          fail("$surface × $cause must throw")
        } catch (expected: IllegalStateException) {
          assertTrue(expected.message!!.startsWith("FUSION_SURFACE_CAUSE"))
        }
        assertEquals("$surface × $cause ran its block", false, ran)
      }
    }
  }

  @Test fun nothingAppearsOnItsOwnForADoneTask() {
    // R3: no cause stands for "a task finished"; a finished task can never open a card by itself.
    assertTrue(Cause.values().none { it.name.contains("Done") || it.name.contains("Complete") })
  }
}
