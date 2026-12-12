package org.agentos.agent.bridge.livemorph

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import org.agentos.agent.bridge.liveshell.data.LiveData
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONObject

/** A delayed signal is valid only for the matching, unexpired transition in the delivered bus document. */
internal object LiveMorphSignalGate {
  fun matches(op: String, signal: JSONObject, bus: JSONObject, now: Long): Boolean {
    if (bus.optString("schema") != LiveDataBus.SCHEMA || !LiveDataBus.validScene(bus)) return false
    val stamp = bus.optJSONObject("morph")
    // Pre-generation brokers publish neither the stamp nor the request fields.
    if (stamp == null) {
      if (signal.has("generation") || signal.has("sceneId")) return false
      val scene = bus.optJSONObject("topics")?.optJSONObject(LiveDataBus.SCENE)?.optJSONObject("value")
      return if (op == "clear") scene == null else scene != null && scene.optLong("until") > now &&
        scene.optString("hash") == signal.optString("hash") && scene.optLong("at") == signal.optLong("at")
    }
    val id = stamp.optString("sceneId")
    val generation = stamp.optLong("generation")
    if (id.isEmpty() || generation < 1 || stamp.optString("op") != op ||
      signal.optString("sceneId") != id || signal.optLong("generation") != generation) return false
    if (op == "clear") return true
    val topics = bus.optJSONObject("topics") ?: return false
    val active = topics.optJSONObject(LiveDataBus.SCENE)?.optJSONObject("value") ?: return false
    return op == "show" && active.optLong("until") > now && active.optString("sceneId") == id &&
      active.optLong("generation") == generation && topics.optJSONObject(LiveDataBus.CONTEXT)?.optJSONObject("value") != null
  }
}

/**
 * DUMP-guarded broadcast. Re-read the atomically renamed file under the serial worker so a late
 * clear cannot erase a newer scene. The receipt confirms local notification handling, never presentation.
 */
class LiveMorphReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ACTION) return
    val op = intent.getStringExtra(EXTRA_OP) ?: return
    if (op != OP_SHOW && op != OP_CLEAR) return
    val raw = intent.getStringExtra(EXTRA_MORPH) ?: return
    if (raw.length > LiveMorphIslandPayloads.MAX_JSON_CHARS) return
    val pending = goAsync()
    val app = context.applicationContext
    worker.execute {
      try {
        apply(app, op, JSONObject(raw))
      } catch (e: Exception) {
        Log.w(TAG, "livemorph: signal unavailable: ${e.javaClass.simpleName}")
      } finally {
        pending.finish()
      }
    }
  }

  private fun apply(context: Context, op: String, signal: JSONObject) {
    val directory = File(context.filesDir, LiveDataBus.DIRECTORY)
    val source = File(directory, LiveDataBus.BROKER_FILE)
    if (!source.isFile || source.length() > (1L shl 20)) return
    val bus = JSONObject(source.readText())
    val now = System.currentTimeMillis()
    if (!LiveMorphSignalGate.matches(op, signal, bus, now)) return
    val stamp = bus.optJSONObject("morph")
    val island = LiveMorphIsland(context)
    val outcome = if (op == OP_CLEAR) {
      if (island.cancel()) "cleared" else "cancel_failed"
    } else {
      val data = if (stamp == null) signal else {
        val topics = bus.getJSONObject("topics")
        topics.getJSONObject(LiveDataBus.SCENE).getJSONObject("value")
          .put("context", topics.getJSONObject(LiveDataBus.CONTEXT).getJSONObject("value"))
      }
      val morph = LiveMorphIslandPayloads.parse(data.toString(), now) ?: return
      LiveData.get(context).preview(emptyMap(), 0)
      LiveMorphIsland(context, preview = true).cancel()
      island.post(morph, now) ?: "posted"
    }
    if (stamp != null) {
      val tmp = File(directory, ".island-receipt.tmp")
      tmp.writeText(stamp.put("result", outcome).put("at", now).toString())
      if (!tmp.renameTo(File(directory, "island-receipt.json"))) Log.w(TAG, "could not acknowledge island signal")
    }
    if (outcome == "posted") island.expand()
  }

  companion object {
    const val ACTION = "org.agentos.agent.livemorph.ISLAND"
    const val EXTRA_OP = "op"
    const val EXTRA_MORPH = "morph"
    const val OP_SHOW = "show"
    const val OP_CLEAR = "clear"
    private const val TAG = "LiveMorph"
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "livemorph-island") }
  }
}
