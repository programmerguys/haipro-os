// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.agentos.agent.bridge.regions.RegionSlots
import org.json.JSONObject

/**
 * Each service may have only one writer, whether independent or linked. A temporary reservation
 * includes preflight, durable promotion and recovery, even if its Binder caller already timed out.
 * The authenticated last-good programs, not a second on-disk index, own the durable reservations.
 */
internal class ProgramClaims {
  private val owner = mutableMapOf<String, String>()
  private val unavailable = mutableSetOf<String>()

  @Synchronized fun reserve(name: String) {
    val keys = name.split('+')
    check(keys.none(unavailable::contains)) { "OWNER_RECOVERY_REQUIRED" }
    check(keys.all { owner[it] == null || owner[it] == name }) { "OWNER_IN_USE" }
    for (key in keys) owner[key] = name
  }

  @Synchronized fun release(name: String) {
    for (key in name.split('+')) if (owner[key] == name) owner.remove(key)
  }

  @Synchronized fun holds(name: String) = owner[name.substringBefore('+')] == name
  @Synchronized fun writerFor(member: String): String? = owner[member]
  @Synchronized fun linked() = owner.values.distinct().filter { '+' in it }.sorted()
  @Synchronized fun unavailable() = unavailable.sorted()

  companion object {
    /** Reserve every valid write set before starting *any* owner. An interrupted trial is
     * never promoted here. Disabled/reset slots cannot retain a reservation across a restart. */
    fun recover(root: File, targets: Set<String>): Pair<ProgramClaims, List<String>> {
      val claims = ProgramClaims()
      val live = mutableListOf<String>()
      // Android's app data prefix can itself be a legitimate filesystem alias. Resolve the
      // trusted parent once and still reject links at every writer-controlled path below it.
      val base = root.canonicalFile
      val dirs = if (base.exists()) checkNotNull(base.listFiles()) { "SLOT_STORE_UNAVAILABLE" } else emptyArray()
      for (dir in dirs.sortedBy { it.name }) {
        val keys = dir.name.split('+')
        if (keys.size !in 1..8 || keys != keys.distinct().sorted() || !targets.containsAll(keys)) continue
        val slots = File(dir, "slots")
        if (!File(slots, HotBundleSlotManager.STATE_FILE).isFile) continue
        try {
          check(dir.canonicalFile == dir.absoluteFile && slots.canonicalFile == slots.absoluteFile)
          val raw = RegionSlots(slots).recoveredProgram() ?: continue
          val record = JSONObject(raw)
          check(record.optString("schema") == "liveos.system-code/1" && record.optString("owner") == dir.name &&
            record.opt("source") is String) { "DOMAIN_MISMATCH" }
          if (record.getString("source").isEmpty()) continue
          claims.reserve(dir.name)
          live.add(dir.name)
        } catch (_: Exception) {
          // Unreadable keys and overlapping restored sets isolate their affected services.
          // Never clear an existing program or block unrelated healthy domains.
          claims.unavailable.addAll(keys)
        }
      }
      for (name in live.toList()) {
        val members = name.split('+')
        if (members.any(claims.unavailable::contains)) {
          claims.unavailable.addAll(members)
          claims.release(name)
          live.remove(name)
        }
      }
      return claims to live
    }
  }
}
