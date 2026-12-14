// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.content.Context
import org.agentos.agent.bridge.liveshell.notif.LiveNotifications
import org.agentos.agent.bridge.liveshell.notif.NotificationBridgeCore
import org.json.JSONArray
import org.json.JSONObject

/** One invocation ranks a snapshot of the live notification listener. IDs only index that snapshot. */
internal class NotificationOrder(private val core: NotificationBridgeCore) : AtomicBinding {
  constructor(context: Context) : this(LiveNotifications.core(context))

  override val name = "notifications.order"

  override fun capture(): InputFrame {
    val (epoch, facts) = core.captureOrder()
    val items = JSONArray()
    facts.forEachIndexed { id, item ->
      items.put(JSONObject().put("id", id).put("time", item.time).put("ongoing", item.ongoing)
        .put("clearable", item.clearable).put("category", item.category ?: JSONObject.NULL))
    }
    return InputFrame(epoch, JSONObject().put("items", items))
  }

  override fun validate(frame: InputFrame, output: JSONObject): JSONObject {
    val canonical = JSONArray()
    core.projectOrder(frame.epoch, permutation(frame, output)).forEach { canonical.put(it) }
    return JSONObject().put("order", canonical)
  }

  override fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean {
    // JSONObject is mutable. Re-read into a private list and validate it before entering the core.
    val ids = validated?.let { permutation(frame, it) }
    return core.publishOrder(frame.epoch, ids, accept)
  }

  override fun prepare(frame: InputFrame, validated: JSONObject): PreparedProjection =
    checkNotNull(core.prepareOrder(frame.epoch, permutation(frame, validated))) { "INPUT_CHANGED" }

  override fun prepareReset(): PreparedProjection = core.prepareOrderReset()

  override fun effective(frame: InputFrame): JSONObject? = core.readOrder(frame.epoch)?.let {
    JSONObject().put("order", JSONArray(it))
  }

  override fun listen(changed: () -> Unit) = core.listenOrderInputs(changed)
  override fun reset() = core.resetOrder()

  private fun permutation(frame: InputFrame, output: JSONObject): List<Int> {
    val size = frame.facts.getJSONArray("items").length()
    val ids = output.optJSONArray("order")
    require(output.length() == 1 && ids != null && ids.length() == size && size <= core.maxRecords) { INVALID }
    val seen = BooleanArray(size)
    return List(size) { i ->
      // getInt would silently coerce numeric strings, fractions and overflowing integers.
      val raw = ids.opt(i)
      val id = when (raw) {
        is Int -> raw
        is Long -> if (raw in 0L until size.toLong()) raw.toInt() else -1
        else -> -1
      }
      require(id in seen.indices && !seen[id]) { INVALID }
      seen[id] = true
      id
    }
  }

  private companion object {
    const val INVALID = "NOTIF_ORDER_INVALID"
  }
}
