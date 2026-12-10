// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.content.Context
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONObject

/**
 * Fusion FM-1, the notch's three states (contract §3.2), loaded by name by [FusionHost] (`notch.NotchPart`). It
 * starts the [FusionNotchController] and plugs into three FM-0 seams:
 *
 * - [FusionNotch.impl]: other parts' one-line hints, and the notch's state.
 * - [FusionSeams.reveal]: when a conversation the user left ends its turn, a question still opens the card (today's
 *   behaviour); a reply or a failure stays quiet and the notch lights instead — unless the admission table would not
 *   light a result at all (its circuit breaker: an all-`none` table), in which case the card opens as before.
 * - [FusionSeams.installAgent] `notch`: `fusion/state` → `notch`, `fusion/act {part: "notch", …}` ([NotchAgentPort]).
 */
object NotchPart : FusionHost.Part {
  @Volatile internal var controller: FusionNotchController? = null
    private set

  override fun install(context: Context) {
    val app = context.applicationContext
    val running = FusionNotchController(app)
    controller = running
    FusionNotch.impl = object : FusionNotch.Impl {
      override fun hint(text: String, cause: FusionSurfaces.Cause, plain: Boolean, permission: Boolean) = running.hint(text, cause, plain, permission)
      override fun state(): JSONObject = running.describe()
    }
    FusionSeams.reveal = FusionSeams.RevealGate { _, needsUser, failed -> reveal(needsUser, failed) { FusionHost.policy.decide(FusionPolicy.NOTCH_ADMISSION, it) } }
    FusionSeams.installAgent("notch", NotchAgentPort(running))
    running.start()
  }

  /**
   * The reveal rule, pure for its test: a question keeps today's card; a reply or failure is quiet when the table
   * would light it (or hint it) for a task of that kind finished outside the chat on a visible screen.
   */
  fun reveal(needsUser: Boolean, failed: Boolean, admit: (Map<String, Any>) -> String): FusionSeams.Reveal {
    if (needsUser) return FusionSeams.Reveal.Card
    val out = runCatching {
      admit(mapOf("kind" to if (failed) "failed" else "done", "inChat" to false, "ageMs" to 0L, "outsideChat" to false,
        "ack" to false, "tracked" to false, "short" to false, "budgetLeft" to FusionNotchReducer.UNLIMITED.toLong(),
        "locked" to false, "immersive" to false, "cardOpen" to false, "hidden" to false))
    }.getOrDefault("none")
    return if (out == "lit" || out == "hint" || out == "flash") FusionSeams.Reveal.Quiet else FusionSeams.Reveal.Card
  }
}
