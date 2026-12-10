// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.content.Intent
import android.service.voice.VoiceInteractionSession
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import org.agentos.agent.home.assistant.AssistantSession
import org.json.JSONObject

/**
 * The nine places Fusion Mode plugs into the existing assistant (Fusion contract §3.1, FM-0). Each is called from
 * exactly one spot in a shared file; every one is null by default, and a null seam leaves that spot doing exactly
 * what it did before FM-0. The Fusion parts (FM-1 … FM-6) set them from their `install`.
 *
 * | Seam | Called from | Set by |
 * | --- | --- | --- |
 * | [reveal] | `AssistantSession` handoff REVEAL: Quiet = only clear the handoff, no card | FM-1 |
 * | [assist] | `SystemAssistantSession.onHandleAssist` (end) | FM-2 / FM-3 |
 * | [invocationExtra] | `SystemAssistantSession.deliverCapture`: the `fusion` key of `receive` | FM-2 |
 * | [overlayTarget] | `AssistantOverlayActivity.open` `"text"` branch | FM-2 / FM-4 |
 * | [accessory] | `Composer`: drawn instead of the screenshot chip when it returns true | FM-2 |
 * | [holdZones] | `AssistantSession.moveHold` / `releaseHold` | FM-6A |
 * | [holdOverlay] | `AssistantLayer`, after `VoiceHoldOverlay` | FM-6A |
 * | [homeIntent] | `HomeActivity.onCreate` / `onNewIntent`: true = consumed | FM-5 / FM-6B |
 * | [agent] | `HomeAssistantProvider` `fusion/state` / `fusion/act` | FM-1 … FM-6 |
 */
object FusionSeams {
  enum class Reveal { Card, Quiet }

  fun interface RevealGate { fun onReveal(threadId: String, needsUser: Boolean, failed: Boolean): Reveal }

  fun interface AssistSink { fun onAssist(invocationId: String?, state: VoiceInteractionSession.AssistState) }

  interface HoldZones {
    /** The Fusion key under the finger (screen px of the hold surface), or null for none. UI thread: no I/O. */
    fun key(x: Float, y: Float, width: Float, height: Float): String?
    /** Releases on [key]; true when it handled the release (the arcs then do nothing). */
    fun release(key: String, session: AssistantSession): Boolean
  }

  /** What `content://org.agentos.agent.home-assistant` `fusion/state` and `fusion/act` serve (Agent parity). */
  interface AgentPort {
    fun state(): JSONObject
    fun act(args: JSONObject): JSONObject
  }

  @Volatile var reveal: RevealGate? = null
  @Volatile var assist: AssistSink? = null
  @Volatile var invocationExtra: (() -> JSONObject?)? = null
  @Volatile var overlayTarget: ((Intent) -> Unit)? = null
  /** Draws an accessory in the composer in place of the screenshot chip; returns true when it drew. */
  @Volatile var accessory: (@Composable () -> Boolean)? = null
  @Volatile var holdZones: HoldZones? = null
  @Volatile var holdOverlay: (@Composable BoxScope.(holdKey: String?) -> Unit)? = null
  @Volatile var homeIntent: ((Intent) -> Boolean)? = null
  @Volatile var agent: AgentPort? = null

  /** Unit tests only: every seam back to null. */
  internal fun resetForTest() {
    reveal = null; assist = null; invocationExtra = null; overlayTarget = null; accessory = null
    holdZones = null; holdOverlay = null; homeIntent = null; agent = null
  }
}
