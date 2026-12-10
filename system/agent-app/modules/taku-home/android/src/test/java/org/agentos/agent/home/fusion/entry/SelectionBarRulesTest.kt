// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import androidx.compose.ui.unit.dp
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test

/** The text-menu entry (contract §3.5, §2.4 选中动作条, frame c1). */
class SelectionBarRulesTest {
  @Test fun noTextOrOnlyBlanksOpensNothing() {
    assertNull(SelectionBarRules.intake(null, false))
    assertNull(SelectionBarRules.intake("", false))
    assertNull(SelectionBarRules.intake(" \n\t ", true))
  }

  @Test fun oneCharacterAndExactly8000AreKeptWhole() {
    val one = SelectionBarRules.intake("字", false)!!
    assertEquals("字", one.text)
    assertFalse(one.cut)
    val full = SelectionBarRules.intake("a".repeat(8000), true)!!
    assertEquals(8000, full.text.length)
    assertFalse(full.cut)
    assertTrue(full.readOnly)
  }

  @Test fun longerSelectionsAreCutAt8000CodePointsWithoutSplittingAPair() {
    val emoji = "😀"                                            // two chars, one code point
    val picked = SelectionBarRules.intake(emoji.repeat(9000), false)!!
    assertTrue(picked.cut)
    assertEquals(8000, picked.codePoints)
    assertEquals(8000, picked.text.codePointCount(0, picked.text.length))
    assertTrue(picked.text.endsWith(emoji))
  }

  @Test fun theQuoteLabelSaysWhenTheSelectionIsLongerThanAQuote() {
    assertFalse(SelectionBarRules.intake("a".repeat(2000), false)!!.quoteCut)
    assertTrue(SelectionBarRules.intake("a".repeat(2001), false)!!.quoteCut)
  }

  @Test fun geometryIsTheContractsAndFrameC1s() {
    // Frame c1 (412 × 917): bar at x 365, y 322, 42 × 140; three 42 × 44 buttons from y 326.
    assertEquals(321, SelectionBarRules.barTop(917))
    assertEquals(Math.round(2424 * 0.35f), SelectionBarRules.barTop(2424))
    assertEquals(140.dp, SelectionBarRules.barHeight)
    assertEquals(listOf(SelectionBarRules.Action.Save, SelectionBarRules.Action.Translate, SelectionBarRules.Action.Ask), SelectionBarRules.ORDER)
  }

  @Test fun timingsAreTheContracts() {
    assertEquals(8_000L, SelectionBarRules.IDLE_MS)
    assertEquals(2_000, SelectionBarRules.QUOTE_LIMIT)
    assertEquals(8_000, SelectionBarRules.MAX_TEXT)
  }

  @Test fun theBarAndItsAskAreLegalOnlyForTheTextMenu() {
    // R1: the bar appears only for UserSelectionMenu; 问 Taku opens the ask bar with the same cause.
    for (cause in FusionSurfaces.Cause.values()) {
      assertEquals(cause == FusionSurfaces.Cause.UserSelectionMenu, FusionSurfaces.allowed(FusionSurfaces.Surface.SelectionBar, cause))
    }
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.AskBar, FusionSurfaces.Cause.UserSelectionMenu))
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.ShareCard, FusionSurfaces.Cause.UserShare))
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.AskBar, FusionSurfaces.Cause.UserShare))
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.Hint, FusionSurfaces.Cause.UserActionResult))
  }

  @Test fun theAskTargetCarriesTheSelectionWithinTheInvocationBudget() {
    val target = FusionTarget.Selection("Chrome", "字".repeat(3000), readOnly = true)
    val json = target.toJson()
    assertEquals(FusionTarget.SELECTION_LIMIT, json.getString("text").length)
    assertTrue(json.toString().toByteArray().size <= 2048)
    assertEquals(target.copy(text = "字".repeat(FusionTarget.SELECTION_LIMIT)), FusionTarget.fromJson(json))
  }

  @Test fun aFullStoreAndATooLargeItemHaveTheirOwnWords() {
    assertEquals(SelectionBarRules.SaveFailure.Full, SelectionBarRules.saveFailure("SAVED_FULL"))
    assertEquals(SelectionBarRules.SaveFailure.TooLarge, SelectionBarRules.saveFailure("SAVED_TOO_LARGE"))
    assertEquals(SelectionBarRules.SaveFailure.Other, SelectionBarRules.saveFailure("SAVED_STORE_FAILED"))
    assertEquals(SelectionBarRules.SaveFailure.Other, SelectionBarRules.saveFailure(null))
  }

  @Test fun theOwnTickGivesWayToTheNotchOnceFm1IsInstalled() {
    FusionNotch.resetForTest()
    assertTrue(SelectionBarRules.ownTick(FusionNotch.state()))      // no NotchPart: the surface ticks itself
    assertTrue(SelectionBarRules.ownTick(null))
    FusionNotch.impl = object : FusionNotch.Impl {
      override fun hint(text: String, cause: FusionSurfaces.Cause, plain: Boolean, permission: Boolean) {}
      override fun state(): JSONObject = JSONObject().put("installed", true).put("presentation", "idle")
    }
    try {
      assertFalse(SelectionBarRules.ownTick(FusionNotch.state()))   // FM-1 here: FusionNotch.hint says it
    } finally {
      FusionNotch.resetForTest()
    }
  }
}
