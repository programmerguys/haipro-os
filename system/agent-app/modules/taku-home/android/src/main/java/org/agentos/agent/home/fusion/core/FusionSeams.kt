// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.content.Intent
import android.service.voice.VoiceInteractionSession
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import java.util.concurrent.ConcurrentHashMap
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.json.JSONObject

/** A part's key in [FusionSeams.agent]. Top level, so the seam object holds nothing but the nine seams. */
private val FUSION_PART_NAME = Regex("[a-z][a-z0-9-]{0,31}")

/**
 * The nine places Fusion Mode plugs into the existing assistant (Fusion contract §3.1, FM-0). Each is called from
 * exactly one spot in a shared file; every one is unset by default (null, or for [agent] empty), and an unset seam
 * leaves that spot doing exactly what it did before FM-0. The Fusion parts (FM-1 … FM-6) set them from their
 * `install`. A seam with one owner is a single slot; a seam several parts feed ([agent]) is keyed by part.
 *
 * | Seam | Called from | Set by |
 * | --- | --- | --- |
 * | [reveal] | `AssistantSession` handoff REVEAL: Quiet = only clear the handoff, no card | FM-1 |
 * | [assist] | `SystemAssistantSession.onHandleAssist` (end) | FM-2 only (FM-3 plugs in via `FusionInvocation.fieldResolver`) |
 * | [invocationExtra] | `SystemAssistantSession.deliverCapture`: the `fusion` key of `receive` | FM-2 |
 * | [overlayTarget] | `AssistantOverlayActivity.open` `"text"` branch | FM-2 only (FM-4 writes `FusionTarget.EXTRA_TARGET`) |
 * | [accessory] | `TextComposer`, around the 32 dp field: drawn above it, in place of the screenshot chip | FM-2 |
 * | [holdZones] | `AssistantSession.moveHold` / `releaseHold` | FM-6A |
 * | [holdOverlay] | `AssistantLayer`, after `VoiceHoldOverlay` | FM-6A |
 * | [homeIntent] | `HomeActivity.onCreate` / `onNewIntent`: a [HomeRequest] = taken | FM-5 / FM-6B |
 * | [agent] | `HomeAssistantProvider` `fusion/state` (merged by part) / `fusion/act` (by `part`) | FM-1 … FM-6, one key each |
 */
object FusionSeams {
  enum class Reveal { Card, Quiet }

  fun interface RevealGate { fun onReveal(threadId: String, taskId: String?, turnId: String?, needsUser: Boolean, failed: Boolean): Reveal }

  fun interface AssistSink { fun onAssist(invocationId: String?, state: VoiceInteractionSession.AssistState) }

  interface HoldZones {
    /** The Fusion key under the finger (screen px of the hold surface), or null for none. UI thread: no I/O. */
    fun key(x: Float, y: Float, width: Float, height: Float): String?
    /** Releases on [key]; true when it handled the release (the arcs then do nothing). */
    fun release(key: String, session: AssistantSession): Boolean
  }

  /**
   * The composer's 32 dp field in its parent box, in px of that box (the `TextComposer` BoxScope): where an
   * accessory lines itself up. [alpha] is the field's own enter / leave fade, for the accessory to follow.
   */
  data class ComposerField(val left: Float, val top: Float, val width: Float, val height: Float, val alpha: Float)

  /**
   * FM-2's quote label. Drawn in the composer's parent box, outside the field's 32 dp rounded clip, so it can float
   * as its own capsule 8 dp above the field (reference frames a2 / b1).
   */
  interface ComposerAccessory {
    /** True when it has something to show now; the screenshot chip inside the field is then left out. No I/O. */
    @Composable fun active(): Boolean
    /** Draws in [scope] (the field's parent box) relative to [field]. Called only while [active] is true. */
    @Composable fun Draw(scope: BoxScope, field: ComposerField)
  }

  /** What [homeIntent] answers for an intent a part takes. Home does nothing else with that intent. */
  sealed interface HomeRequest {
    /** The part handled it on its own. */
    data object Consumed : HomeRequest

    /**
     * Home scrolls its pager to the -1 page (closing menus and folders as a Home press does), then publishes this on
     * [FusionHost.minusOneArrivals] for the page: [tab] is the -1 page tab to open (null: leave it), [expandStrip]
     * opens the run strip. The part should remove its extra from the intent, so a recreated Activity does not act on
     * it again.
     */
    data class MinusOne(val tab: String? = null, val expandStrip: Boolean = false) : HomeRequest
  }

  /** What `content://org.agentos.agent.home-assistant` `fusion/state` and `fusion/act` serve (Agent parity). */
  interface AgentPort {
    /** This part's state; `fusion/state` returns `{<part>: state(), …}`. */
    fun state(): JSONObject
    /** One action for this part; `fusion/act` sends here every call whose `part` is this part's name. */
    fun act(args: JSONObject): JSONObject
  }

  @Volatile var reveal: RevealGate? = null
  /** FM-2 only. FM-3 does not set this: it turns FM-2's facts into a field via `FusionInvocation.fieldResolver`. */
  @Volatile var assist: AssistSink? = null
  @Volatile var invocationExtra: (() -> JSONObject?)? = null
  /**
   * FM-2 only: reads the quote label's target off the overlay's intent ([FusionTarget.read], [FusionTarget.cause]).
   * Entry parts (FM-4) never set this; they [FusionTarget.write] the target into the intent they start.
   */
  @Volatile var overlayTarget: ((Intent) -> Unit)? = null
  @Volatile var accessory: ComposerAccessory? = null
  @Volatile var holdZones: HoldZones? = null
  @Volatile var holdOverlay: (@Composable BoxScope.(holdKey: String?) -> Unit)? = null
  /** The part's [HomeRequest] for an intent it takes, or null to leave the intent to Home's usual routing. */
  @Volatile var homeIntent: ((Intent) -> HomeRequest?)? = null
  /**
   * Agent ports by part name (`notch`, `ask`, `field`, `entry`, `wheel`, `fleet`, …): each part puts its own key
   * ([installAgent]), so a later part never replaces an earlier one.
   */
  val agent: MutableMap<String, AgentPort> = ConcurrentHashMap()

  /** Registers [port] under [part] (a lower-case name); a second install of the same part replaces its own port. */
  fun installAgent(part: String, port: AgentPort) {
    require(FUSION_PART_NAME.matches(part)) { "FUSION_PART_NAME: $part" }
    agent[part] = port
  }

  /** `fusion/state`: every installed part's state under its name. UNAVAILABLE while no part is installed. */
  fun agentState(): JSONObject {
    val ports = agent.toSortedMap()
    if (ports.isEmpty()) throw AssistantException("UNAVAILABLE", "Fusion Mode is not installed")
    val out = JSONObject()
    for ((part, port) in ports) out.put(part, port.state())
    return out
  }

  /** `fusion/act`: sends [args] to the part its `part` names. INVALID_ARGUMENT without one, UNAVAILABLE for a part not installed. */
  fun agentAct(args: JSONObject): JSONObject {
    if (agent.isEmpty()) throw AssistantException("UNAVAILABLE", "Fusion Mode is not installed")
    val part = args.opt("part") as? String
    if (part.isNullOrEmpty()) throw AssistantException("INVALID_ARGUMENT", "part is required")
    val port = agent[part] ?: throw AssistantException("UNAVAILABLE", "Fusion part $part is not installed")
    return port.act(args)
  }

  /** Unit tests only: every seam back to unset. */
  internal fun resetForTest() {
    reveal = null; assist = null; invocationExtra = null; overlayTarget = null; accessory = null
    holdZones = null; holdOverlay = null; homeIntent = null; agent.clear()
  }
}
