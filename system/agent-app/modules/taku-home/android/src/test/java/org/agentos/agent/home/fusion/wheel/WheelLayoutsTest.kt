// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.PolicySlot
import com.haipro.live.policy.PortSpec
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A [FusionPolicy] whose wheel ports hold the given tables (null: the built-in one), as a pushed table would. */
internal fun wheelPolicy(layout: String? = null, params: String? = null): FusionPolicy = FusionPolicy { id ->
  val table = when (id) {
    FusionPolicy.WHEEL_LAYOUT -> layout
    FusionPolicy.WHEEL_PARAMS -> params
    else -> null
  }
  PolicySlot.fixed(PortSpec.parse(Builtins.port(id)), table?.toByteArray(Charsets.UTF_8) ?: Builtins.table(id))
}

internal fun layoutTable(rows: String, fallback: String = "none"): String =
  """{"schema":"haipro.policy/1","id":"fusion.wheel.layout","kind":"decision","port":{"id":"fusion.wheel.layout","abi":1},""" +
    """"decision":{"rows":[$rows],"default":"$fallback"}}"""

internal fun paramsTable(params: String): String =
  """{"schema":"haipro.policy/1","id":"fusion.wheel.params","kind":"params","port":{"id":"fusion.wheel.params","abi":1},"params":{$params}}"""

/** FM-6A local DoD: every combination of the built-in layout table, and tables that can only turn the wheel off. */
class WheelLayoutsTest {
  private val builtin = FusionPolicy.builtin()
  private val five = listOf(WheelKey.Ask, WheelKey.Shot, WheelKey.Rec, WheelKey.Save, WheelKey.Translate)

  @Test fun theBuiltInTableAnswersEveryCombination() {
    val surfaces = listOf("home", "app", "lock", "")
    val packages = listOf(null, "com.android.chrome", "org.mozilla.firefox", "com.quark.browser", "com.google.android.gm",
      "com.tencent.androidqqmail", "com.tencent.mm", "org.agentos.agent", "  ")
    val flags = listOf(null, true, false)
    var cases = 0
    for (surface in surfaces) for (pkg in packages) for (field in flags) for (selection in flags) {
      cases++
      val layout = WheelLayouts.resolve(WheelWhere(surface, pkg, field, selection), builtin)
      // The contract's rule, written out: only inside an app; browsers and mail apps have their own name.
      val expected = when {
        surface != "app" -> null
        pkg in setOf("com.android.chrome", "org.mozilla.firefox", "com.quark.browser") -> "web"
        pkg in setOf("com.google.android.gm", "com.tencent.androidqqmail") -> "mail"
        else -> "base"
      }
      val label = "surface=$surface package=$pkg field=$field selection=$selection"
      if (expected == null) assertNull(label, layout)
      else {
        assertEquals(label, expected, layout!!.name)
        assertEquals(label, five, layout.keys)
        assertEquals(label, if (expected == "mail") "reply" else "summary", layout.recDefault)
        assertEquals(label, 400L, layout.recommendWaitMs)
      }
    }
    assertEquals(4 * 9 * 3 * 3, cases)
  }

  @Test fun theDesktopGetsOnlyTheTwoArcs() {
    assertNull(WheelLayouts.resolve(WheelWhere(WheelLayouts.SURFACE_HOME), builtin))
    assertNull(WheelLayouts.resolve(WheelWhere(WheelLayouts.SURFACE_HOME, "com.android.chrome", true, true), builtin))
  }

  @Test fun appClassComesFromTheTwoPackageLists() {
    val browsers = "com.android.chrome, org.mozilla.firefox ,,"
    val mail = "com.google.android.gm"
    assertEquals("browser", WheelLayouts.appClass("com.android.chrome", browsers, mail))
    assertEquals("browser", WheelLayouts.appClass(" org.mozilla.firefox ", browsers, mail))
    assertEquals("mail", WheelLayouts.appClass("com.google.android.gm", browsers, mail))
    assertEquals("other", WheelLayouts.appClass("com.android.chrome.beta", browsers, mail))
    assertNull(WheelLayouts.appClass(null, browsers, mail))
    assertNull(WheelLayouts.appClass("", browsers, mail))
    // What Home does not know is left out of the inputs, so a row that asks for it does not match.
    assertEquals(mapOf("surface" to "app"), WheelLayouts.inputs(WheelWhere("app"), browsers, mail))
    assertEquals(mapOf("surface" to "app", "appClass" to "other", "hasField" to true, "hasSelection" to false),
      WheelLayouts.inputs(WheelWhere("app", "x.y", true, false), browsers, mail))
  }

  @Test fun keyListsMustBeFiveDistinctKnownKeys() {
    assertEquals(five, WheelLayouts.parseKeys("ask,shot,rec,save,tr"))
    assertEquals(five.reversed(), WheelLayouts.parseKeys(" tr , save,rec ,shot,ask"))
    for (bad in listOf("", "ask", "ask,shot,rec,save", "ask,shot,rec,save,tr,ask", "ask,ask,rec,save,tr", "ask,shot,rec,save,translate",
      "ask,shot,rec,save,", "ASK,shot,rec,save,tr", "ask;shot;rec;save;tr")) assertNull(bad, WheelLayouts.parseKeys(bad))
  }

  @Test fun theCircuitBreakerTableTurnsTheWheelOffEverywhere() {
    val off = wheelPolicy(layout = layoutTable(""))
    for (pkg in listOf(null, "com.android.chrome", "com.google.android.gm", "com.tencent.mm"))
      assertNull(WheelLayouts.resolve(WheelWhere("app", pkg), off))
  }

  @Test fun aPushedTableCanReorderTheKeysAndChangeTheDefaults() {
    val pushed = wheelPolicy(params = paramsTable(""""base":"tr,save,rec,shot,ask","baseRec":"explain","recommendWaitMs":900"""))
    val layout = WheelLayouts.resolve(WheelWhere("app", "com.tencent.mm"), pushed)!!
    assertEquals("base", layout.name)
    assertEquals(five.reversed(), layout.keys)
    assertEquals("explain", layout.recDefault)
    assertEquals(900L, layout.recommendWaitMs)
    // The other layouts keep their built-in values.
    assertEquals(five, WheelLayouts.resolve(WheelWhere("app", "com.android.chrome"), pushed)!!.keys)
  }

  @Test fun aBrokenTableCanOnlyTurnTheWheelOffNeverMisplaceAKey() {
    for (keys in listOf("ask,shot,rec,save", "ask,shot,rec,rec,tr", "ask,shot,rec,save,nope", "")) {
      val pushed = wheelPolicy(params = paramsTable(""""base":"$keys""""))
      assertNull(keys, WheelLayouts.resolve(WheelWhere("app", "com.tencent.mm"), pushed))
      // A layout the broken key list does not belong to is untouched.
      assertEquals("web", WheelLayouts.resolve(WheelWhere("app", "com.android.chrome"), pushed)!!.name)
    }
  }

  @Test fun anItemThisBuildCannotDrawFallsBackToSummary() {
    val pushed = wheelPolicy(params = paramsTable(""""mailRec":"schedule","webRec":" reply """"))
    assertEquals("summary", WheelLayouts.resolve(WheelWhere("app", "com.google.android.gm"), pushed)!!.recDefault)
    assertEquals("reply", WheelLayouts.resolve(WheelWhere("app", "com.android.chrome"), pushed)!!.recDefault)
  }

  @Test fun aTableMayPutAWheelOnTheDesktopButOnlyATable() {
    // Policy decides where the wheel is; the built-in answer for the desktop is none.
    val everywhere = wheelPolicy(layout = layoutTable("""{"if":{"surface":"home"},"out":"base"}""", fallback = "none"))
    assertEquals("base", WheelLayouts.resolve(WheelWhere("home"), everywhere)!!.name)
    assertNull(WheelLayouts.resolve(WheelWhere("app"), everywhere))
  }

  @Test fun theKnownItemsAreTheOnesWithCaptionsAndInstructions() {
    assertEquals(listOf("summary", "reply", "explain"), WheelLayouts.ITEMS)
    assertEquals(setOf("base", "web", "mail"), WheelLayouts.NAMES)
    assertEquals(listOf("ask", "shot", "rec", "save", "tr"), WheelKey.values().map { it.id })
    assertEquals(WheelKey.Translate, WheelKey.of("tr"))
    assertNull(WheelKey.of("translate"))
    assertNull(WheelKey.of(null))
  }
}
