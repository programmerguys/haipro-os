// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.DecisionTable
import com.haipro.live.policy.ParamsView
import com.haipro.live.policy.PolicySlot
import com.haipro.live.policy.PortSpec
import java.util.concurrent.ConcurrentHashMap
import org.agentos.agent.bridge.liveos.policy.LivePolicy

/**
 * The `fusion.*` policy ports of this process (Fusion contract §3.1): behaviour that lives in tables, hot swapped
 * through the Live Policy Bus and reverted the same way. Each port's slot comes from [LivePolicy] (the process's
 * policy host once installed, else a fixed slot over the built-in table compiled into Builtins), so before any
 * Fusion table is pushed every answer is the built-in one. Pushing a table whose rows are empty and whose default is
 * `none` turns a Fusion behaviour off: that is each Fusion PR's circuit breaker.
 */
class FusionPolicy internal constructor(private val slotFor: (String) -> PolicySlot) {
  private val slots = ConcurrentHashMap<String, PolicySlot>()

  fun slot(id: String): PolicySlot {
    require(id in PORTS) { "not a Fusion port: $id" }
    return slots.getOrPut(id) { slotFor(id) }
  }

  /** First matching row's output (decision ports); inputs of the wrong type or missing make their condition false. */
  fun decide(id: String, inputs: Map<String, Any?>): String = DecisionTable(slot(id)).decide(inputs)

  fun params(id: String): ParamsView = ParamsView(slot(id))

  companion object {
    const val NOTCH_ADMISSION = "fusion.notch.admission"
    const val NOTCH_PARAMS = "fusion.notch.params"
    const val FIELD_ELIGIBILITY = "fusion.field.eligibility"
    const val FIELD_PARAMS = "fusion.field.params"
    const val ENTRY_PARAMS = "fusion.entry.params"
    const val WHEEL_LAYOUT = "fusion.wheel.layout"
    const val WHEEL_PARAMS = "fusion.wheel.params"
    const val SIDEKEY_PARAMS = "fusion.sidekey.params"
    const val APPEARANCE_PARAMS = "fusion.appearance.params"

    /** The ports this process hosts (`systemui.island.fusion.params` is SystemUI's, FM-C1). */
    val PORTS = listOf(NOTCH_ADMISSION, NOTCH_PARAMS, FIELD_ELIGIBILITY, FIELD_PARAMS, ENTRY_PARAMS, WHEEL_LAYOUT,
      WHEEL_PARAMS, SIDEKEY_PARAMS, APPEARANCE_PARAMS)

    /** The process's slots (policy host after install, built-in tables before). */
    fun live(): FusionPolicy = FusionPolicy { id -> LivePolicy.slot(PortSpec.parse(Builtins.port(id)), Builtins.table(id)) }

    /** Only the built-in tables (JVM tests, and what "no table pushed" means). */
    fun builtin(): FusionPolicy = FusionPolicy { id -> PolicySlot.fixed(PortSpec.parse(Builtins.port(id)), Builtins.table(id)) }
  }
}
