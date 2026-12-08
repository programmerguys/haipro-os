package org.agentos.agent.bridge

import android.content.Intent
import org.json.JSONObject

/**
 * Pure state for the HaiPro Connect Quick Settings tile, kept free of framework calls so the
 * subtitle rule and the launch target are unit-tested without a device.
 *
 * Counts come from the gateway's read-only `remote/nodes` action (the same authority the Connect
 * screen reads): `readyDevices` counts configured nodes whose credentials are ready, and
 * `onlineDevices` counts those with an active Connect relay session or a passing poll check.
 */
internal object TakuConnectTile {
  const val CONNECT_URI = "taku-agent://connect"

  /** What the tile shows: online/ready counts when the gateway answered, or nulls when unreadable. */
  data class Display(val readyDevices: Int?, val onlineDevices: Int?) {
    val active: Boolean get() = (onlineDevices ?: 0) > 0 || (readyDevices ?: 0) > 0
  }

  /** Summarizes a `remote/nodes` gateway envelope, degrading to nulls when it is unusable. */
  fun display(envelope: String?): Display = try {
    val response = JSONObject(envelope.orEmpty())
    if (!response.optBoolean("ok")) {
      Display(null, null)
    } else {
      val nodes = response.optJSONObject("result")?.optJSONArray("nodes")
      if (nodes == null) {
        Display(null, null)
      } else {
        var ready = 0
        var online = 0
        for (i in 0 until nodes.length()) {
          val node = nodes.optJSONObject(i) ?: continue
          if (node.optString("id", "").trim().isEmpty()) continue
          if (node.has("enabled") && node.opt("enabled") != true) continue
          if (node.opt("secretReady") == false) continue
          val transport = node.optString("transport", "direct")
          val connect = node.optJSONObject("connect")
          if (transport == "connect" && connect?.opt("accountTokenReady") == false) continue
          ready += 1
          val sessionActive = connect?.optJSONObject("session")?.optBoolean("active") == true
          val pollOk = node.optJSONObject("poll")?.opt("ok") == true
          if (sessionActive || pollOk) online += 1
        }
        Display(ready, online)
      }
    }
  } catch (_: Exception) {
    Display(null, null)
  }

  /** The activity the tile opens: this app's own deep link to the Connect orbit, in a new task. */
  data class Launch(val action: String, val uri: String, val packageName: String, val flags: Int)

  fun launch(packageName: String): Launch = Launch(
    Intent.ACTION_VIEW,
    CONNECT_URI,
    packageName,
    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
  )
}
