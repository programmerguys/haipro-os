// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.fleet

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.agentos.agent.home.HomeActivity
import org.agentos.agent.home.fusion.core.FusionSeams

/**
 * Tapping the fleet widget opens Taku, the standalone Agent (there is no -1 page with a run strip any more). The
 * widget's PendingIntent starts HomeActivity with [EXTRA_OPEN_STRIP] (the extra keeps its name, so widgets already
 * placed keep working); FleetPart's [FusionSeams.homeIntent] turns that into [FusionSeams.HomeRequest.OpenAgent] and
 * Home opens StandaloneAgent (FM-0 seam).
 */
object FleetIntents {
  const val ACTION = "org.agentos.agent.home.fusion.fleet.OPEN"
  const val EXTRA_OPEN_STRIP = "org.agentos.agent.home.fusion.fleet.OPEN_STRIP"
  private const val REQUEST = 0x6b

  fun intent(context: Context): Intent = Intent(context, HomeActivity::class.java)
    .setAction(ACTION)
    .putExtra(EXTRA_OPEN_STRIP, true)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

  fun open(context: Context): PendingIntent =
    PendingIntent.getActivity(context, REQUEST, intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

  /** FleetPart's part of [FusionSeams.homeIntent]: the widget's intent, taken once (the extra is removed). */
  fun request(intent: Intent): FusionSeams.HomeRequest? {
    if (!intent.getBooleanExtra(EXTRA_OPEN_STRIP, false)) return null
    intent.removeExtra(EXTRA_OPEN_STRIP)
    return OPEN
  }

  /** What a widget tap asks Home for: the standalone Agent. */
  val OPEN: FusionSeams.HomeRequest = FusionSeams.HomeRequest.OpenAgent
}
