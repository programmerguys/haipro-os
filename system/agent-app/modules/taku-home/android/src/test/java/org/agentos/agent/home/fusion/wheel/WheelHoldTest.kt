// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import androidx.compose.ui.graphics.Color
import org.agentos.agent.home.assistant.VoiceGesture
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where the wheel appears, that it is decided once per gesture, and what a held finger and its release get. */
class WheelHoldTest {
  private val width = 1080f
  private val height = 2424f
  private val wheel = VoiceWheel(width, height)

  @Test fun onTheDesktopThereAreOnlyTheTwoArcs() {
    val rig = WheelRig(where = WheelWhere(WheelLayouts.SURFACE_HOME))
    val gesture = rig.gesture()
    assertNull(rig.controller.begin(gesture))
    assertNull(rig.controller.hold.value)
    // Not even over a key's place.
    for (index in 0 until VoiceWheel.KEYS) assertNull(rig.controller.keyAt(gesture, wheel.keyX(index), wheel.keyY(index), width, height))
  }

  @Test fun onlyAHeldSystemHoldWithNoOtherJobGetsAWheel() {
    assertNotNull(WheelRig().let { it.controller.begin(it.gesture()) })
    // Home's own bottom entry and an Agent-opened hold are not the navigation handle.
    assertNull(WheelRig().let { it.controller.begin(it.gesture(source = "desktop")) })
    assertNull(WheelRig().let { it.controller.begin(it.gesture(source = "agent")) })
    assertNull(WheelRig().let { it.controller.begin(it.gesture(source = "")) })
    // A hold over a scanned menu already has a job.
    assertNull(WheelRig().let { it.controller.begin(it.gesture(menu = true)) })
    // Nothing is held, or there is no gesture at all.
    assertNull(WheelRig().let { it.controller.begin(it.gesture(held = false)) })
    assertNull(WheelRig().let { it.controller.begin(it.gesture(id = "")) })
  }

  @Test fun theWheelIsASurfaceTheUsersTouchMayOpenAndNothingElse() {
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.Wheel, FusionSurfaces.Cause.UserTouch))
    for (cause in FusionSurfaces.Cause.values()) if (cause != FusionSurfaces.Cause.UserTouch)
      assertFalse("$cause", FusionSurfaces.allowed(FusionSurfaces.Surface.Wheel, cause))
  }

  @Test fun theLayoutIsReadOncePerGestureWhateverIsPushedMeanwhile() {
    val rig = WheelRig()
    val gesture = rig.gesture("gesture-0001")
    val first = rig.controller.begin(gesture)!!
    assertEquals(listOf("ask", "shot", "rec", "save", "tr"), first.layout.keys.map { it.id })
    // A table arrives while the finger is down: other keys, then no wheel at all, then the user "goes home".
    rig.policy = wheelPolicy(params = paramsTable(""""base":"tr,save,rec,shot,ask""""))
    assertSame(first, rig.controller.begin(gesture))
    assertEquals("ask", rig.controller.keyAt(gesture, wheel.keyX(0), wheel.keyY(0), width, height))
    rig.policy = wheelPolicy(layout = layoutTable(""))
    rig.where = WheelWhere(WheelLayouts.SURFACE_HOME)
    assertSame(first, rig.controller.begin(gesture))
    rig.controller.sync(gesture)
    assertSame(first, rig.controller.hold.value)
    assertEquals(1, rig.whereReads)
    // The next gesture reads the tables as they are then.
    rig.policy = wheelPolicy(params = paramsTable(""""base":"tr,save,rec,shot,ask""""))
    rig.where = WheelWhere(WheelLayouts.SURFACE_APP)
    val second = rig.controller.begin(rig.gesture("gesture-0002"))!!
    assertEquals(listOf("tr", "save", "rec", "shot", "ask"), second.layout.keys.map { it.id })
    assertEquals(2, rig.whereReads)
  }

  @Test fun noWheelIsAlsoDecidedOnce() {
    val rig = WheelRig(where = WheelWhere(WheelLayouts.SURFACE_HOME))
    val gesture = rig.gesture()
    assertNull(rig.controller.begin(gesture))
    rig.where = WheelWhere(WheelLayouts.SURFACE_APP)
    assertNull(rig.controller.begin(gesture))
    assertNull(rig.controller.keyAt(gesture, wheel.keyX(2), wheel.keyY(2), width, height))
    assertEquals(1, rig.whereReads)
  }

  @Test fun aPolicyReadThatThrowsMeansNoWheelNotABrokenHold() {
    val rig = WheelRig()
    rig.policy = FusionPolicy { throw IllegalStateException("slot unavailable") }
    val gesture = rig.gesture()
    assertNull(rig.controller.begin(gesture))
    assertNull(rig.controller.keyAt(gesture, wheel.keyX(2), wheel.keyY(2), width, height))
  }

  @Test fun aHeldFingerGetsTheKeyUnderItAndNothingOnTheArcsOrBelow() {
    val rig = WheelRig()
    val gesture = rig.gesture()
    val ids = listOf("ask", "shot", "rec", "save", "tr")
    for (index in 0 until VoiceWheel.KEYS) assertEquals(ids[index], rig.controller.keyAt(gesture, wheel.keyX(index), wheel.keyY(index), width, height))
    // The navigation handle, the gap between the arcs, the arcs themselves.
    assertNull(rig.controller.keyAt(gesture, width / 2f, height - 30f * wheel.unit, width, height))
    assertNull(rig.controller.keyAt(gesture, width / 2f, wheel.centerY - VoiceWheel.ARC_RADIUS * wheel.unit, width, height))
    assertNull(rig.controller.keyAt(gesture, wheel.keyX(3), wheel.keyY(3) + 70f * wheel.unit, width, height))
    // The first move of a gesture decides its wheel, even before the page drew anything.
    assertNotNull(rig.controller.hold.value)
    // Another surface size is its own geometry.
    val small = VoiceWheel(412f, 917f)
    assertEquals("save", rig.controller.keyAt(gesture, small.keyX(3), small.keyY(3), 412f, 917f))
  }

  @Test fun theKeysGoWhenTheFingerLifts() {
    val rig = WheelRig()
    val held = rig.gesture()
    rig.controller.sync(held)
    assertNotNull(rig.controller.hold.value)
    rig.controller.sync(held.copy(held = false))
    assertNull(rig.controller.hold.value)
    // The same gesture never gets its wheel back (it latched, or went to Live Talk).
    rig.controller.sync(held)
    assertNull(rig.controller.hold.value)
    assertNull(rig.controller.keyAt(held, wheel.keyX(2), wheel.keyY(2), width, height))
    // Ending some other gesture leaves a running wheel alone.
    rig.controller.sync(rig.gesture("gesture-0002"))
    rig.controller.end("gesture-0001")
    assertEquals("gesture-0002", rig.controller.hold.value!!.gestureId)
  }

  @Test fun aReleaseOnAKeyGivesItsActionOnceAndEndsTheWheel() {
    val rig = WheelRig()
    val gesture = rig.gesture()
    rig.controller.begin(gesture)
    val action = rig.controller.release("save", gesture.id, VoiceGesture.Zone.None)
    assertEquals(WheelAction.Save, action)
    assertNull(rig.controller.hold.value)
    // A second release of the same gesture has nothing left to run.
    assertNull(rig.controller.release("save", gesture.id, VoiceGesture.Zone.None))
    rig.now = 4_321
    rig.controller.released(gesture.id, action!!, "stopped")
    assertEquals(WheelController.Released(gesture.id, "save", null, "stopped", 4_321), rig.controller.lastReleased)
    rig.controller.released(gesture.id, WheelAction.Item("reply"), "sent")
    assertEquals(WheelController.Released(gesture.id, "rec", "reply", "sent", 4_321), rig.controller.lastReleased)
  }

  @Test fun cancelWinsOverAStaleKeyAndTheWheelIsStillOver() {
    for (zone in listOf(VoiceGesture.Zone.Cancel, VoiceGesture.Zone.KeepTalking)) {
      val rig = WheelRig()
      val gesture = rig.gesture()
      rig.controller.begin(gesture)
      assertNull(rig.controller.release("save", gesture.id, zone))
      assertNull(rig.controller.hold.value)
    }
    // A key remembered from another gesture is nobody's.
    val rig = WheelRig()
    rig.controller.begin(rig.gesture("gesture-0002"))
    assertNull(rig.controller.release("save", "gesture-0001", VoiceGesture.Zone.None))
    assertNotNull(rig.controller.hold.value)
  }

  @Test fun theRecommendedKeyRunsTheItemItShowsAtRelease() {
    val rig = WheelRig(facts = WheelFacts("Gmail", "Re: Friday", ""))
    val gesture = rig.gesture()
    rig.controller.begin(gesture)
    rig.advanceTo(1_200)
    rig.answers[0](org.json.JSONObject().put("item", "reply"))
    assertEquals(WheelAction.Item("reply"), rig.controller.release("rec", gesture.id, VoiceGesture.Zone.None))
    // And with no answer, its default.
    val quiet = WheelRig()
    quiet.controller.begin(gesture)
    assertEquals(WheelAction.Item("summary"), quiet.controller.release("rec", gesture.id, VoiceGesture.Zone.None))
  }

  @Test fun theKeysTakeTheAppearanceOfTheVeilTheyAreDrawnOn() {
    // Home's hold page fades to its canvas: #E3E3E3 today, #1A1A1C in the untuned dark palette.
    assertFalse(WheelStyle.isDark(Color(0xFFE3E3E3)))
    assertTrue(WheelStyle.isDark(Color(0xFF1A1A1C)))
    assertSame(WheelStyle.light, WheelStyle.forVeil(Color(0xFFE3E3E3)))
    assertSame(WheelStyle.dark, WheelStyle.forVeil(Color(0xFF0D0D0F)))
    // Contract §2.2, light: face white 86 %, rim white, on-face #1B1B1B, icon black 80 %, caption black 64 % → 92 %.
    with(WheelStyle.light) {
      assertEquals(Color(0xDBFFFFFF), key); assertEquals(Color(0xFFFFFFFF), rim); assertEquals(Color(0xFF1B1B1B), keyOn)
      assertEquals(Color(0xCC000000), icon); assertEquals(Color(0xFFFFFFFF), iconOn)
      assertEquals(Color(0xA3000000), label); assertEquals(Color(0xEB000000), labelOn)
      assertEquals(Color(0xFFFF5A1F), dot); assertEquals(Color(0xFFF1F1F3), dotRing)
      assertEquals(FusionTokens.LightShadow.card, shadow)
    }
    // Dark (a proposal): face white 10 %, rim white 18 %, on-face #F2F2F2 with #141416 on it.
    with(WheelStyle.dark) {
      assertEquals(Color(0x1AFFFFFF), key); assertEquals(Color(0x2EFFFFFF), rim); assertEquals(Color(0xFFF2F2F2), keyOn)
      assertEquals(Color(0xDBFFFFFF), icon); assertEquals(Color(0xFF141416), iconOn)
      assertEquals(Color(0xA3FFFFFF), label); assertEquals(Color(0xEBFFFFFF), labelOn)
      assertEquals(Color(0xFFFF5A1F), dot); assertEquals(Color(0xFF111113), dotRing)
      assertEquals(FusionTokens.DarkShadow.card, shadow)
    }
  }

  @Test fun theMotionIsTheContracts() {
    // §2.5: keys 300 ms on the spring curve, 30 ms apart, 120 ms after the arcs; selection 200 ms; exit at 0.7×.
    assertEquals(300, FusionTokens.Timing.keyAppear)
    assertEquals(30, FusionTokens.Timing.keyStagger)
    assertEquals(120L, WheelController.APPEAR_AFTER_MS)
    assertEquals(200, FusionTokens.Timing.selectColor)
    assertEquals(200, FusionTokens.Timing.selectScale)
    assertEquals(210, (FusionTokens.Timing.keyAppear * FusionTokens.Timing.exitFactor).toInt())
    assertEquals(1.06f, FusionTokens.Size.Wheel.selectedScale, 0f)
    assertEquals(0.92f, FusionTokens.Timing.actionBarFromScale, 0f)
    // The spring curve overshoots, the others do not.
    assertTrue(FusionTokens.Motion.spring.transform(0.6f) > 1f)
    assertTrue(FusionTokens.Motion.ease.transform(0.6f) <= 1f)
  }

  @Test fun everyKeyAndItemHasAnIconACaptionAndTheItemsAnInstruction() {
    for (key in WheelKey.values()) for (item in WheelLayouts.ITEMS + "unknown") {
      assertNotNull(WheelIcon.of(key, item))
      assertTrue(WheelWords.label(key, item) != 0)
    }
    assertEquals(WheelIcon.Window, WheelIcon.of(WheelKey.Ask, "summary"))
    assertEquals(WheelIcon.Scissors, WheelIcon.of(WheelKey.Shot, "summary"))
    assertEquals(WheelIcon.Bookmark, WheelIcon.of(WheelKey.Save, "summary"))
    assertEquals(WheelIcon.Translate, WheelIcon.of(WheelKey.Translate, "summary"))
    assertEquals(WheelIcon.ListBullet, WheelIcon.of(WheelKey.Rec, "summary"))
    assertEquals(WheelIcon.Pencil, WheelIcon.of(WheelKey.Rec, "reply"))
    assertEquals(WheelIcon.Lightbulb, WheelIcon.of(WheelKey.Rec, "explain"))
    for (item in WheelLayouts.ITEMS) assertNotNull(item, WheelWords.prompt(item))
    assertNull(WheelWords.prompt("schedule"))
    // Three items, three captions.
    assertEquals(3, WheelLayouts.ITEMS.map { WheelWords.label(WheelKey.Rec, it) }.toSet().size)
  }

  @Test fun everyIconsPathDataParsesAndStaysInsideItsViewport() {
    for (icon in WheelIcon.values()) {
      // The same parser the overlay draws with; a bad path would otherwise only show as a crash on the first hold.
      val nodes = androidx.compose.ui.graphics.vector.PathParser().parsePathString(icon.data).toNodes()
      assertTrue("$icon has ${nodes.size} nodes", nodes.size >= 4)
      assertTrue("$icon starts with a move", nodes.first() is androidx.compose.ui.graphics.vector.PathNode.MoveTo)
      val start = nodes.first() as androidx.compose.ui.graphics.vector.PathNode.MoveTo
      assertTrue("$icon starts inside its viewport", start.x in 0f..icon.viewport && start.y in 0f..icon.viewport)
      assertTrue("$icon", icon.viewport == 24f || icon == WheelIcon.Lightbulb && icon.viewport == 960f)
      assertEquals("$icon", icon == WheelIcon.Translate, icon.stroke > 0f)
    }
  }
}
