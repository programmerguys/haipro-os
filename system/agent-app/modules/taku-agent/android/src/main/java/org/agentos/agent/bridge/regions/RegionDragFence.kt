// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

/** This admission record lives in the host, never in Hermes. A caller cannot recycle a
 * session by supplying the same text to a different version, target, mount, or gesture. */
internal data class RegionDragKey(
  val target: String, val version: String, val view: Long, val epoch: Long, val hit: String, val generation: Long,
)

internal class RegionDragFence {
  companion object {
    const val MAX_SAMPLES = 768
    const val MAX_AGE_MS = 12_000L
    const val MAX_IDLE_MS = 2_500L
  }

  private var identity: RegionDragKey? = null
  private var source: String? = null
  private var started = 0L
  private var last = 0L
  private var count = 0
  private var active = false
  private var closed = false

  /** true asks for a fresh worker. Rotate normally *before* the remote hard deadline. */
  @Synchronized fun begin(key: RegionDragKey, program: String, now: Long): Boolean {
    check(!closed && !active) { "REGION_CANCELLED" }
    check(key.version.isNotEmpty() && (identity == null || key == identity && source == program)) { "STALE_VIEW" }
    val rotate = count == 0 || count >= MAX_SAMPLES || now - last >= MAX_IDLE_MS - 750 ||
      now - started >= MAX_AGE_MS - 2000
    if (rotate) {
      identity = key
      source = program
      count = 0
      started = now
    }
    count++
    last = now
    active = true
    return rotate
  }

  @Synchronized fun finish() {
    check(!closed && active) { "REGION_CANCELLED" }
    active = false
  }

  @Synchronized fun close() {
    closed = true
    active = false
    source = null
    identity = null
  }
}

/** Each fresh response Binder pins its own START/COMPLETE pair; this also pins all
 * synchronous callbacks for the lifetime of the isolated service instance. */
internal class RegionPeer {
  private var uid = -1
  private var pid = -1
  @Synchronized fun accepts(isolated: Boolean, caller: Int, process: Int): Boolean {
    if (!isolated || caller <= 0 || process <= 0) return false
    if (uid == -1) {
      uid = caller
      pid = process
    }
    return uid == caller && pid == process
  }
}

/** A late alarm for a completed sample must not terminate the next one; a firing alarm
 * irrevocably closes the lease before requesting process termination. */
internal class RegionDeadline(private val birth: Long) {
  data class Ticket(val serial: Long, val delay: Long)
  private var seq = 0L
  private var dead = false
  private var calls = 0
  private var limit = birth + RegionDragFence.MAX_AGE_MS

  @Synchronized fun admit(now: Long): Boolean {
    if (dead || now >= limit || calls >= RegionDragFence.MAX_SAMPLES) return false
    calls++
    return true
  }

  @Synchronized fun arm(now: Long, ms: Long): Ticket {
    check(!dead && now < limit)
    limit = minOf(birth + RegionDragFence.MAX_AGE_MS, now + ms)
    return Ticket(++seq, limit - now)
  }

  @Synchronized fun expire(ticket: Ticket): Boolean {
    if (dead || ticket.serial != seq) return false
    dead = true
    return true
  }
}
