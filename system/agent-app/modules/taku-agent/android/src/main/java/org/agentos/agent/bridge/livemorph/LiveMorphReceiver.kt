package org.agentos.agent.bridge.livemorph

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * The broker's `livemorph` island signal (LiveMorphSignals.java: `am broadcast --async -a ACTION -n
 * org.agentos.agent/…LiveMorphReceiver --es op show|clear --es morph <json>`): shows a Proactive scene on SystemUI's
 * camera-cutout island ([LiveMorphIsland]) or takes it down.
 *
 * Exported only behind `android.permission.DUMP` (AndroidManifest.xml): root, shell and the platform hold it, an
 * ordinary app cannot send this. It only ever posts or cancels this package's own island activity, with every field
 * bounded by [LiveMorphIslandPayloads]; anything else in the intent is ignored.
 */
class LiveMorphReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ACTION) return
    val island = LiveMorphIsland(context)
    when (intent.getStringExtra(EXTRA_OP)) {
      OP_CLEAR -> island.cancel()
      OP_SHOW -> {
        val now = System.currentTimeMillis()
        val morph = LiveMorphIslandPayloads.parse(intent.getStringExtra(EXTRA_MORPH), now)
        if (morph == null) {
          Log.w(TAG, "livemorph: ignored a scene that is not one this island shows")
          return
        }
        val refused = island.post(morph, now)
        if (refused != null) {
          Log.w(TAG, "livemorph: island not posted: $refused")
          return
        }
        // SystemUI hears the notification asynchronously: expanding the card waits for it, off the main thread.
        val pending = goAsync()
        Thread({
          try { island.expand() } catch (e: Exception) { Log.w(TAG, "livemorph: expand failed: ${e.javaClass.simpleName}") } finally { pending.finish() }
        }, "livemorph-island").start()
      }
      else -> Log.w(TAG, "livemorph: unknown op")
    }
  }

  companion object {
    const val ACTION = "org.agentos.agent.livemorph.ISLAND"
    const val EXTRA_OP = "op"
    const val EXTRA_MORPH = "morph"
    const val OP_SHOW = "show"
    const val OP_CLEAR = "clear"
    private const val TAG = "LiveMorph"
  }
}
