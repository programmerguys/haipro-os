// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import android.content.Context
import org.agentos.agent.home.fusion.core.FusionAppearance
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionTarget
import org.agentos.agent.home.fusion.core.FusionTokens
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TestObjectPart : FusionHost.Part {
  override fun install(context: Context) { runs++ }
  companion object { var runs = 0 }
}

object TestThrowingPart : FusionHost.Part {
  override fun install(context: Context) = throw IllegalStateException("boom")
}

class FusionHostTest {
  private val logged = ArrayList<String>()

  @Before fun setUp() {
    FusionHost.resetForTest()
    FusionHost.log = { message, _ -> logged += message }
    TestObjectPart.runs = 0
  }

  @After fun tearDown() = FusionHost.resetForTest()

  /** Resolves `<part>` to this test's classes, everything else to "not in the APK". */
  private fun resolveTo(map: Map<String, Class<*>>) {
    FusionHost.resolve = { name -> map[name.removePrefix("org.agentos.agent.home.fusion.")] }
  }

  @Test fun thePartNamesAreTheContract() {
    assertEquals(listOf("notch.NotchPart", "ask.AskPart", "field.FieldPart", "entry.EntryPart", "wheel.WheelPart", "fleet.FleetPart"),
      FusionHost.PARTS)
  }

  @Test fun withNoPartInTheApkNothingLoadsAndNothingIsLogged() {
    // No part class in the APK (FM-0 alone). Resolved through an empty map, not the real APK: once a part PR ships
    // its part (FM-4's entry.EntryPart is the first), the real lookup finds it.
    resolveTo(emptyMap())
    assertEquals(emptyList<String>(), FusionHost.runParts(FusionHost.PARTS) { error("never") })
    assertTrue(logged.isEmpty())
    assertEquals(-1L, FusionHost.feed.value.seq)
  }

  @Test fun partsLoadByNameAndAFailingOneDoesNotStopTheOthers() {
    resolveTo(mapOf("a.Throwing" to TestThrowingPart::class.java, "b.Object" to TestObjectPart::class.java,
      "c.Wrong" to String::class.java))
    // The parts never get a Context here (android.jar is stubs on the JVM): the runner hands each loaded part to [run].
    val done = FusionHost.runParts(listOf("a.Throwing", "c.Wrong", "b.Object", "d.Missing")) { part ->
      if (part === TestThrowingPart) throw IllegalStateException("boom")
      TestObjectPart.runs++
    }
    assertEquals(listOf("b.Object"), done)
    assertEquals(1, TestObjectPart.runs)
    assertEquals(2, logged.size)
    assertTrue(logged[0], logged[0].contains("a.Throwing failed"))
    assertTrue(logged[1], logged[1].contains("c.Wrong unavailable"))
  }

  @Test fun builtInAdmissionTableAnswersTheAppendixBExamples() {
    val policy = FusionPolicy.builtin()
    fun admit(vararg pairs: Pair<String, Any>) = policy.decide(FusionPolicy.NOTCH_ADMISSION, mapOf(*pairs))
    val base = arrayOf("inChat" to false, "outsideChat" to true, "ack" to false, "tracked" to false, "short" to false,
      "budgetLeft" to 2L, "locked" to false, "immersive" to false, "cardOpen" to false, "hidden" to false, "ageMs" to 0L)
    fun with(vararg extra: Pair<String, Any>) = admit(*(base.toMap() + extra.toMap()).toList().toTypedArray())
    assertEquals("needs", with("kind" to "needs"))
    assertEquals("needsQuiet", with("kind" to "needs", "locked" to true))
    assertEquals("needsQuiet", with("kind" to "needs", "budgetLeft" to 0L))
    assertEquals("none", with("kind" to "needs", "hidden" to true))
    assertEquals("hint", with("kind" to "failed"))
    assertEquals("flash", with("kind" to "failed", "budgetLeft" to 0L))
    assertEquals("none", with("kind" to "done", "locked" to true))
    assertEquals("hint", with("kind" to "done", "ack" to true, "short" to true))
    assertEquals("lit", with("kind" to "done"))
    assertEquals("none", with("kind" to "running", "ageMs" to 19_999L))
    assertEquals("line", with("kind" to "running", "ageMs" to 20_000L))
    assertEquals("line", with("kind" to "running", "tracked" to true))
    assertEquals("none", with("kind" to "running", "immersive" to true, "ageMs" to 60_000L))
    assertEquals("none", with("kind" to "stopped"))
  }

  @Test fun builtInParamsAreTheContractDefaults() {
    val policy = FusionPolicy.builtin()
    val notch = policy.params(FusionPolicy.NOTCH_PARAMS)
    assertEquals(10_000.0, notch.number("doneLitMs"), 0.0)
    assertEquals(3_600_000.0, notch.number("doneDeferMaxMs"), 0.0)
    assertEquals(2.0, notch.number("hourLimit"), 0.0)
    assertEquals("auto", notch.text("trustedOverlay"))
    assertEquals(300.0, policy.params(FusionPolicy.SIDEKEY_PARAMS).number("holdDecideMs"), 0.0)
    assertEquals("paste", policy.params(FusionPolicy.FIELD_PARAMS).text("insertMode"))
    assertEquals("excluded", policy.decide(FusionPolicy.FIELD_ELIGIBILITY, mapOf("password" to true, "inputClass" to "text")))
    assertEquals("writable", policy.decide(FusionPolicy.FIELD_ELIGIBILITY, mapOf("inputClass" to "text", "variation" to "normal")))
    assertEquals("readonly", policy.decide(FusionPolicy.FIELD_ELIGIBILITY, mapOf("inputClass" to "unknown")))
    assertEquals("none", policy.decide(FusionPolicy.WHEEL_LAYOUT, mapOf("surface" to "home")))
    assertEquals("web", policy.decide(FusionPolicy.WHEEL_LAYOUT, mapOf("surface" to "app", "appClass" to "browser")))
    assertEquals("base", policy.decide(FusionPolicy.WHEEL_LAYOUT, mapOf("surface" to "app", "appClass" to "other")))
    for (id in FusionPolicy.PORTS) policy.slot(id)
  }

  @Test fun appearanceFollowsTheSystemOverAppsAndTheChatOnTheMinusOnePage() {
    val policy = FusionPolicy.builtin()
    assertEquals(FusionAppearance.Theme.Dark, FusionAppearance.resolve(FusionAppearance.Surface.OverApp, true, false, policy))
    assertEquals(FusionAppearance.Theme.Light, FusionAppearance.resolve(FusionAppearance.Surface.OverApp, false, true, policy))
    assertEquals(FusionAppearance.Theme.Dark, FusionAppearance.resolve(FusionAppearance.Surface.MinusOne, false, true, policy))
    assertEquals(FusionAppearance.Theme.Dark, FusionAppearance.resolve(FusionAppearance.Surface.Notch, false, false, policy))
    assertEquals(FusionAppearance.Theme.Light, FusionAppearance.resolve(FusionAppearance.Surface.OverApp, true, true, overApp = "light"))
  }

  @Test fun motionHonoursReducedMotion() {
    assertTrue(FusionMotion.reduced(0f, true))
    assertTrue(FusionMotion.reduced(1f, false))
    assertFalse(FusionMotion.reduced(1f, true))
    val bar = FusionMotion.barRise(reduced = false)
    assertEquals(300, bar.durationMs)
    assertEquals(24, bar.distanceDp)
    assertEquals(210, FusionMotion.exit(bar, reduced = false).durationMs)
    val reduced = FusionMotion.sheetRise(reduced = true)
    assertEquals(120, reduced.durationMs)
    assertEquals(0, reduced.distanceDp)
    assertEquals(550 to 0, FusionMotion.flash(reduced = true))
    assertEquals(550 to 450, FusionMotion.flash(reduced = false))
    assertFalse(FusionMotion.lineSweeps(reduced = true))
    assertEquals(0xFFFF5A1F.toInt(), FusionTokens.LightArgb.brand)
  }

  @Test fun targetsSerializeFlatAndWithinTheInvocationBudget() {
    val selection = FusionTarget.Selection("微信", "长".repeat(5000), readOnly = true).toJson()
    assertEquals("selection", selection.getString("type"))
    assertTrue(selection.toString().toByteArray(Charsets.UTF_8).size <= 2048)
    for (target in listOf(FusionTarget.Screen("Chrome", "Title", 1200, true), FusionTarget.Field("飞书", "com.ss.android.lark", "群聊", "消息", true),
        FusionTarget.Share("link", "t", "s", 1))) {
      val json = target.toJson()
      for (key in json.keys()) {
        val v = json.get(key)
        assertTrue("$key is flat", v is String || v is Boolean || v is Int || v is Long)
      }
    }
  }

}
