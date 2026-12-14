// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Only anonymous features and positions cross IPC. The remote service owns membership,
 * live objects and user actions. Replacing the peer invalidates all previous positions. */
internal abstract class RemoteOrderBinding(
  private val clocks: List<String>,
  private val flags: List<String>,
  private val unavailable: String,
  private val invalid: String,
  private val minimum: Int = 1,
  private val timeLimit: Long = Long.MAX_VALUE,
) : AtomicBinding {
  private var peer: Any? = null
  private var epoch = 0L
  private var snapshot: String? = null
  private var size = 0
  private var order: List<Int>? = null
  private val listeners = CopyOnWriteArrayList<() -> Unit>()

  fun receive(identity: Any, facts: JSONObject): Long {
    val items = facts.optJSONArray("items")
    require(facts.length() == 1 && items != null && items.length() in minimum..128) { "INVALID_ARGUMENTS" }
    val safe = JSONArray()
    for (i in 0 until items.length()) {
      val row = items.optJSONObject(i)
      require(row != null && row.length() == 1 + clocks.size + flags.size && row.opt("id") == i) { "INVALID_ARGUMENTS" }
      val copy = JSONObject().put("id", i)
      for (key in clocks) {
        val value = row.opt(key)
        require((value is Long || value is Int) && (value as Number).toLong() in 0L..timeLimit) { "INVALID_ARGUMENTS" }
        copy.put(key, value)
      }
      for (key in flags) {
        val value = row.opt(key)
        require(value is Boolean) { "INVALID_ARGUMENTS" }
        copy.put(key, value)
      }
      safe.put(copy)
    }
    val next = JSONObject().put("items", safe).toString()
    val generation = synchronized(this) {
      if (identity === peer && snapshot == next) return epoch
      peer = identity
      snapshot = next
      order = null
      size = items.length()
      ++epoch
    }
    listeners.forEach { it() }
    return generation
  }

  fun disconnect(identity: Any) {
    synchronized(this) {
      if (peer !== identity) return
      peer = null
      snapshot = null
      order = null
      size = 0
      epoch++
    }
    listeners.forEach { it() }
  }

  override fun capture(): InputFrame {
    val (generation, value) = synchronized(this) { epoch to checkNotNull(snapshot) { unavailable } }
    return InputFrame(generation, JSONObject(value))
  }

  private fun permutation(frame: InputFrame, output: JSONObject): List<Int> {
    val count = frame.facts.getJSONArray("items").length()
    val ids = output.optJSONArray("order")
    require(output.length() == 1 && ids != null && ids.length() == count) { invalid }
    val seen = BooleanArray(count)
    return List(count) { index ->
      val id = ids.opt(index)
      require(id is Int && id in seen.indices && !seen[id]) { invalid }
      seen[id] = true
      id
    }
  }

  private fun result(ids: List<Int>) = JSONObject().put("order", JSONArray(ids))

  override fun validate(frame: InputFrame, output: JSONObject) = result(permutation(frame, output))

  override fun prepare(frame: InputFrame, validated: JSONObject): PreparedProjection =
    Decision(frame.epoch, permutation(frame, validated))

  override fun prepareReset(): PreparedProjection = Decision(null, null)

  private inner class Decision(
    val generation: Long?, val chosen: List<Int>?,
  ) : PreparedProjection {
    override val monitor get() = this@RemoteOrderBinding
    override fun validLocked() = generation == null || (peer != null && generation == epoch)
    override fun installLocked() { order = chosen }
    override fun notifyChanged() = Unit
  }

  override fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean =
    (validated?.let { prepare(frame, it) } ?: prepareReset()).commit(accept)

  override fun effective(frame: InputFrame): JSONObject? {
    val ids = synchronized(this) {
      if (frame.epoch != epoch || peer == null) return null
      order ?: (0 until size).toList()
    }
    return result(ids)
  }

  override fun listen(changed: () -> Unit): () -> Unit {
    listeners.add(changed)
    return { listeners.remove(changed) }
  }

  override fun reset() { prepareReset().commit { true } }

}
