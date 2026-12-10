// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.fleet

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle

/**
 * The Mac Agent fleet home-screen widget (Fusion FM-6B, contract §3.8; reference frame e3). A standard AppWidget:
 * the system asks for a first drawing ([onUpdate], also after a reboot) and a new one when the owner resizes it
 * ([onAppWidgetOptionsChanged]); every other redraw comes from FleetPart when the fleet changes. There is no
 * periodic update (`updatePeriodMillis` 0). Drawing never runs on the main thread: [goAsync] and a worker.
 *
 * Declared disabled in the manifest; FleetPart enables it once a Mac is configured, so a phone without one never
 * sees it in the widget picker. Placing it stays the owner's (or the Agent's, through HomeLayoutProvider) choice.
 */
class FleetWidgetProvider : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = later(context, ids)

  override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = later(context, intArrayOf(id))

  private fun later(context: Context, ids: IntArray) {
    val pending = goAsync()
    val app = context.applicationContext
    FleetWidgets.worker.execute {
      try { FleetWidgets.draw(app, ids) } finally { pending.finish() }
    }
  }
}
