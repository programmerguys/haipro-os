// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

/**
 * The `fusion/notch` state cell (spec/live-state/cells.json, `AgentCells.FUSION_NOTCH`): what the notch shows, so a
 * Home process restart continues instead of starting over (contract §1.4: a lit line keeps its deadline and is never
 * lit for another 10 s). Times in the cell are wall-clock ms; the reducer's are elapsed-realtime, converted here.
 * Pure, so the round trip is tested on the JVM.
 */
object NotchMemory {
  fun name(presentation: Presentation): String = when (presentation) {
    Presentation.Idle -> "idle"
    is Presentation.Line -> "line"
    is Presentation.Lit -> "lit"
    is Presentation.Hint -> "hint"
    is Presentation.Needs -> "needs"
    is Presentation.Card -> "card"
  }

  /** The cell value for [state] at ([nowElapsed], [nowWall]). */
  fun toCell(state: NotchState, nowElapsed: Long, nowWall: Long): Map<String, Any> {
    val out = LinkedHashMap<String, Any>()
    // A hint is not revived after a restart, but the lit line it covers is: that is what the cell keeps.
    val shown = (state.presentation as? Presentation.Hint)?.resume ?: state.presentation
    out["presentation"] = name(shown)
    FusionNotchReducer.islandTask(shown)?.let { out["taskId"] = it }
    when (val p = shown) {
      is Presentation.Lit -> {
        out["until"] = (nowWall + (p.untilElapsed - nowElapsed)).coerceAtLeast(0)
        out["firstLit"] = (nowWall - (nowElapsed - p.firstLitElapsed)).coerceAtLeast(0)
      }
      is Presentation.Hint -> out["until"] = (nowWall + (p.untilElapsed - nowElapsed)).coerceAtLeast(0)
      else -> Unit
    }
    out["lit"] = state.litOnce.takeLast(32)
    return out
  }

  /**
   * The reducer state to start from after a restart. A lit line still inside its deadline comes back with the same
   * deadline and first-light time; every task that lit is remembered (never lit again). Anything else starts idle: a
   * needs card is still up in SystemUI and is matched again from the next snapshot, a hint is not worth reviving.
   */
  fun restore(cell: Map<String, Any?>?, nowElapsed: Long, nowWall: Long): NotchState {
    if (cell == null) return NotchState()
    val lit = (cell["lit"] as? List<*>).orEmpty().filterIsInstance<String>().takeLast(32)
    val until = (cell["until"] as? Number)?.toLong()
    val first = (cell["firstLit"] as? Number)?.toLong()
    val task = cell["taskId"] as? String
    val presentation = if (cell["presentation"] == "lit" && task != null && until != null && until > nowWall) {
      Presentation.Lit(task, nowElapsed + (until - nowWall), nowElapsed - (nowWall - (first ?: nowWall)).coerceAtLeast(0))
    } else Presentation.Idle
    return NotchState(presentation = presentation, litOnce = lit, settled = lit.toSet())
  }
}
