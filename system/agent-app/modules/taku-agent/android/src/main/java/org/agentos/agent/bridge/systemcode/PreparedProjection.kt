// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONObject

/**
 * The same monitor guards the service's ordinary reads and its final installation.
 * The locked part may only check local state and assign prepared values. No callbacks,
 * I/O, JavaScript or calls to other owners. Revalidation failures leave every owner as-is.
 */
internal interface PreparedProjection {
  val monitor: Any
  fun validLocked(): Boolean
  fun installLocked()
  fun notifyChanged()

  fun commit(accept: () -> Boolean): Boolean {
    synchronized(monitor) {
      if (!validLocked() || !accept()) return false
      installLocked()
    }
    notifyChanged()
    return true
  }
}

internal interface AtomicBinding : SystemBinding {
  fun prepare(frame: InputFrame, validated: JSONObject): PreparedProjection
  fun prepareReset(): PreparedProjection
}

/** A linked function is one signed program, including its complete, ordered write set.
 * Only data already exposed by its individual members is visible to the function.
 * Its input is a vector. Never substitute the maximum or sum of member epochs.
 */
internal class ProjectionGroup(bindings: List<AtomicBinding>) : SystemBinding {
  private val members = bindings.sortedBy { it.name }
  val targets = members.map { it.name }
  init {
    require(members.size in 2..8 && targets.distinct().size == targets.size &&
      targets.all { TARGET.matches(it) }) { "INVALID_TARGETS" }
  }
  override val name = targets.joinToString("+")
  private var vector: List<Long>? = null
  private var generation = 0L

  override fun capture(): InputFrame {
    val frames = members.associate { it.name to it.capture() }
    val next = frames.values.map { it.epoch }
    val stamp = synchronized(this) {
      if (vector != next) { vector = next; generation++ }
      generation
    }
    val facts = JSONObject()
    frames.forEach { (key, frame) -> facts.put(key, frame.facts) }
    return InputFrame(stamp, facts, frames)
  }

  override fun validate(frame: InputFrame, output: JSONObject): JSONObject {
    require(output.length() == members.size && targets.all { output.optJSONObject(it) != null }) { "INCOMPLETE_OUTPUT" }
    val result = JSONObject()
    for (owner in members) {
      val value = owner.validate(frame.children.getValue(owner.name), output.getJSONObject(owner.name))
      result.put(owner.name, value)
    }
    return result
  }

  private fun publishAll(changes: List<PreparedProjection>, accept: () -> Boolean): Boolean {
    // Same order for install and reset. The last lock is held until *all* assignments are done.
    fun lock(index: Int): Boolean {
      if (index < changes.size) return synchronized(changes[index].monitor) { lock(index + 1) }
      if (!changes.all { it.validLocked() } || !accept()) return false
      changes.forEach { it.installLocked() }
      return true
    }
    if (!lock(0)) return false
    // A failing observer cannot stop another service from seeing or announcing the new decision.
    changes.forEach { try { it.notifyChanged() } catch (_: Exception) { /* State is already visible. */ } }
    return true
  }

  override fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean {
    requireNotNull(validated) { "INCOMPLETE_OUTPUT" }
    val changes = members.map { owner ->
      owner.prepare(frame.children.getValue(owner.name), validated.getJSONObject(owner.name))
    }
    return publishAll(changes, accept)
  }

  override fun effective(frame: InputFrame): JSONObject? {
    val result = JSONObject()
    for (owner in members) {
      result.put(owner.name, owner.effective(frame.children.getValue(owner.name)) ?: return null)
    }
    // No external calls or Binder permission checks inside the installation locks. A second
    // epoch check rejects a member which advanced while the other owner was being read.
    return result.takeIf { runCatching { capture().epoch }.getOrNull() == frame.epoch }
  }

  override fun agrees(expected: JSONObject, actual: JSONObject): Boolean = members.all {
    it.agrees(expected.getJSONObject(it.name), actual.getJSONObject(it.name))
  }

  override fun listen(changed: () -> Unit): () -> Unit {
    val stops = mutableListOf<() -> Unit>()
    try { members.forEach { stops += it.listen(changed) } }
    catch (failure: Exception) {
      stops.asReversed().forEach { runCatching { it() } }
      throw failure
    }
    return { stops.asReversed().forEach { runCatching { it() } } }
  }

  override fun reset() {
    check(publishAll(members.map { it.prepareReset() }) { true }) { "GROUP_RESET_FAILED" }
  }

  companion object {
    private val TARGET = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")
  }
}
