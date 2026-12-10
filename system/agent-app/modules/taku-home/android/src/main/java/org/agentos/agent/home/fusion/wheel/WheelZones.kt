// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.fusion.core.FusionSeams

/**
 * The wheel's side of `FusionSeams.holdZones` (FM-0): `AssistantSession.moveHold` asks [key] for every move of a
 * held finger and publishes the answer as `holdKey`; `releaseHold` hands a release that still has a `holdKey` to
 * [release]. Both run on the main thread and do no I/O: a key is plain geometry on the layout this gesture was
 * given, and an action only talks to the session ([run]).
 *
 * The arcs keep everything they had: a hold that never rises to the keys never gets a `holdKey`, so releasing still
 * sends, and Cancel and Keep talking still answer first ([WheelActions.decide]).
 */
internal class WheelZones(
  private val controller: WheelController,
  /** The session whose gesture is moving; the app has one. */
  private val session: () -> AssistantSession?,
  private val run: (WheelAction, AssistantSession) -> String,
) : FusionSeams.HoldZones {
  override fun key(x: Float, y: Float, width: Float, height: Float): String? {
    val current = session() ?: return null
    return controller.keyAt(current.wheelGesture(), x, y, width, height)
  }

  override fun release(key: String, session: AssistantSession): Boolean {
    val gestureId = session.gesture.id
    val action = controller.release(key, gestureId, session.gesture.zone) ?: return false
    controller.released(gestureId, action, run(action, session))
    return true
  }
}
