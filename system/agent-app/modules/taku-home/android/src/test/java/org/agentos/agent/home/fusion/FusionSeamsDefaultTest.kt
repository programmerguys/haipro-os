// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FM-0's zero-behaviour proof on the Home side: every seam starts null (each call site then does exactly what it
 * did before), and the facade is inert until FM-1 installs the notch.
 */
class FusionSeamsDefaultTest {
  @Test fun allNineSeamsAreUnsetByDefault() {
    assertNull(FusionSeams.reveal)
    assertNull(FusionSeams.assist)
    assertNull(FusionSeams.invocationExtra)
    assertNull(FusionSeams.overlayTarget)
    assertNull(FusionSeams.accessory)
    assertNull(FusionSeams.holdZones)
    assertNull(FusionSeams.holdOverlay)
    assertNull(FusionSeams.homeIntent)
    assertTrue(FusionSeams.agent.isEmpty())
  }

  @Test fun theSeamObjectHasExactlyTheNineContractSeams() {
    val seams = FusionSeams::class.java.declaredFields.map { it.name }.filter { it != "INSTANCE" && !it.startsWith("$") }.sorted()
    assertEquals(listOf("accessory", "agent", "assist", "holdOverlay", "holdZones", "homeIntent", "invocationExtra",
      "overlayTarget", "reveal"), seams)
  }

  @Test fun theFieldResolverAndTheNotchStartEmpty() {
    assertNull(FusionInvocation.fieldResolver)
    assertNull(FusionNotch.impl)
    assertFalse(FusionNotch.state().getBoolean("installed"))
    // Inert, but still guarded by R1: a hint for a legal cause is a no-op, an illegal one throws.
    FusionNotch.hint("已存入收藏", FusionSurfaces.Cause.UserActionResult)
    try {
      FusionNotch.hint("x", FusionSurfaces.Cause.TaskNeeds)
      throw AssertionError("a hint for TaskNeeds must be refused")
    } catch (expected: IllegalStateException) {
      assertEquals(true, expected.message!!.startsWith("FUSION_SURFACE_CAUSE"))
    }
  }
}
