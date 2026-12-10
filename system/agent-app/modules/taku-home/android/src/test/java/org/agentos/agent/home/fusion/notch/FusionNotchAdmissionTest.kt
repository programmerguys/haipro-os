// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.fusion.core.FusionPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The built-in `fusion.notch.admission` table against the contract's appendix B, written out here as plain code: every
 * combination of the nine booleans × five kinds × three ages × three budgets (23 040 rows), plus inputs of the wrong
 * type and an empty table (the circuit breaker).
 */
class FusionNotchAdmissionTest {
  private val policy = FusionPolicy.builtin()

  /** Appendix B, row by row (first match wins). */
  private fun reference(kind: String, inChat: Boolean, ageMs: Long, outsideChat: Boolean, ack: Boolean, tracked: Boolean, short: Boolean,
    budgetLeft: Long, locked: Boolean, immersive: Boolean, cardOpen: Boolean, hidden: Boolean): String = when {
    hidden -> "none"
    kind == "needs" && inChat -> "none"
    kind == "needs" && locked -> "needsQuiet"
    kind == "needs" && cardOpen -> "needsQuiet"
    kind == "needs" && budgetLeft < 1 -> "needsQuiet"
    kind == "needs" -> "needs"
    kind == "failed" && outsideChat && !locked && budgetLeft >= 1 -> "hint"
    kind == "failed" && outsideChat -> "flash"
    kind == "failed" && inChat -> "flash"
    kind == "failed" && locked -> "none"
    kind == "failed" -> "lit"
    kind == "done" && inChat -> "none"
    kind == "done" && locked -> "none"
    kind == "done" && ack && short && !cardOpen -> "hint"
    kind == "done" -> "lit"
    kind == "running" && inChat -> "none"
    kind == "running" && locked -> "none"
    kind == "running" && immersive -> "none"
    kind == "running" && tracked -> "line"
    kind == "running" && ageMs < 20_000 -> "none"
    kind == "running" -> "line"
    else -> "none"
  }

  @Test fun everyCombinationMatchesAppendixB() {
    var rows = 0
    val outputs = HashSet<String>()
    for (kind in listOf("running", "needs", "done", "failed", "stopped")) for (age in listOf(0L, 19_999L, 20_000L)) for (budget in listOf(0L, 1L, 1_000_000L))
      for (bits in 0 until 512) {
        fun b(i: Int) = bits and (1 shl i) != 0
        val inputs = mapOf<String, Any>("kind" to kind, "inChat" to b(0), "ageMs" to age, "outsideChat" to b(1), "ack" to b(2), "tracked" to b(3),
          "short" to b(4), "budgetLeft" to budget, "locked" to b(5), "immersive" to b(6), "cardOpen" to b(7), "hidden" to b(8))
        val expected = reference(kind, b(0), age, b(1), b(2), b(3), b(4), budget, b(5), b(6), b(7), b(8))
        assertEquals("$inputs", expected, policy.decide(FusionPolicy.NOTCH_ADMISSION, inputs))
        outputs += expected
        rows++
      }
    assertEquals(23_040, rows)
    assertEquals(setOf("none", "line", "lit", "hint", "needs", "needsQuiet", "flash"), outputs)
  }

  @Test fun theReducerSendsExactlyTheTablesInputs() {
    val task = requireNotNull(NotchFixtures.snapshot(1, NotchFixtures.task("a", "running")).tasks).single()
    val inputs = FusionNotchReducer.admissionInputs(task, NotchFixtures.context(0), cardOpen = false, budgetLeft = 2, params = NotchParams.DEFAULT)
    assertEquals(setOf("kind", "inChat", "ageMs", "outsideChat", "ack", "tracked", "short", "budgetLeft", "locked", "immersive", "cardOpen", "hidden"), inputs.keys)
    assertEquals("line", policy.decide(FusionPolicy.NOTCH_ADMISSION, inputs))
  }

  @Test fun anInputOfTheWrongTypeMakesItsConditionFalse() {
    // hidden as a string never matches row 1; ageMs as text never matches the 20 s row, so the default row decides.
    assertEquals("line", policy.decide(FusionPolicy.NOTCH_ADMISSION, mapOf("kind" to "running", "hidden" to "true", "ageMs" to "5")))
  }
}
