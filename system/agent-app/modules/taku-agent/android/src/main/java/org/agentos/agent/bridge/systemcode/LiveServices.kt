// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.agentos.agent.bridge.regions.RegionSlots
import org.agentos.agent.bridge.regions.RegionEvaluator
import org.agentos.agent.bridge.regions.RegionPublisher
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Code is owned by the same signed slots as systemcode. SQLite stores business facts only.
 * A single writer orders command trees and publications. The private agy path does not acquire
 * that writer, cannot emit service events, and never persists prompts or model output.
 */
internal class LiveServices(private val app: Context) {
  private val root = File(app.noBackupFilesDir, "live-services/v1").canonicalFile
  private val evaluator = RegionEvaluator(app)
  private val gate = ReentrantLock(true)
  private val programs = linkedMapOf<String, SystemProgram>()
  private val contracts = mutableMapOf<String, JSONObject>()
  @Volatile private var closed = false
  @Volatile private var contextProgram: SystemProgram? = null
  private val unavailable = mutableSetOf<String>()
  private var recovered = false
  private var database: SQLiteDatabase? = null
  private fun enabled() = !closed && HotBundleRuntime.regionsAllowed()

  private fun checkedDirectory(id: String): File {
    require(LiveBinding.handles(id)) { "INVALID_SERVICE" }
    val dir = File(root, id)
    val slots = File(dir, "slots")
    check(dir.canonicalFile == dir && slots.canonicalFile == slots) { "INVALID_SLOT_PATH" }
    return dir
  }

  private fun newProgram(id: String) = SystemProgram(LiveBinding(id), checkedDirectory(id), evaluator::evaluate,
    enabled = ::enabled, authorized = { RegionPublisher.permitted(app, it) })

  @Synchronized private fun contextOwner(): SystemProgram {
    check(!closed) { "RECOVERY_LOCKED" }
    return contextProgram ?: newProgram(LiveBinding.CONTEXT).also { contextProgram = it }
  }

  // Only the authenticated Assistant may supply a real turn. No active policy is the fast path.
  fun context(facts: JSONObject): JSONObject {
    val owner = contextProgram ?: run {
      check(checkedDirectory(LiveBinding.CONTEXT).isDirectory) { "NO_PROGRAM" }
      contextOwner().also { it.call("status", JSONObject()) }
    }
    val receipt = owner.invoke(facts)
    return JSONObject().put("revision", receipt.getString("revision"))
      .put("style", receipt.getJSONObject("output").getString("style"))
  }

  private fun store(): SQLiteDatabase {
    database?.let { return it }
    val db = SQLiteDatabase.openOrCreateDatabase(File(app.noBackupFilesDir, "service-state.db"), null)
    try {
      db.execSQL("CREATE TABLE IF NOT EXISTS facts (service TEXT PRIMARY KEY NOT NULL, body TEXT NOT NULL)")
      database = db
      return db
    } catch (failure: Exception) { db.close(); throw failure }
  }

  private fun state(id: String): JSONObject =
    store().rawQuery("SELECT body FROM facts WHERE service=?", arrayOf(id)).use {
      if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
    }

  private fun commit(changes: Map<String, JSONObject>, checkLive: () -> Unit) {
    val db = store()
    db.beginTransaction()
    try {
      for ((id, data) in changes) db.execSQL("INSERT OR REPLACE INTO facts(service,body) VALUES(?,?)", arrayOf(id, data.toString()))
      checkLive()
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  private fun owner(id: String): SystemProgram = programs.getOrPut(id) {
    check(id == LiveBinding.ROUTER || programs.keys.count(LiveBinding::service) < LiveBinding.LIMIT) { "SERVICE_LIMIT" }
    newProgram(id)
  }

  private fun refresh(id: String, status: JSONObject) {
    if (!LiveBinding.service(id)) return
    if (!status.optBoolean("active") || !status.optBoolean("ready")) {
      contracts.remove(id)
      return
    }
    val current = status.getString("revision")
    if (contracts[id]?.getString("revision") == current) return
    contracts.remove(id)
    val actual = owner(id).invoke(JSONObject().put("kind", "describe"))
    check(actual.getString("revision") == current) { "STALE_REVISION" }
    contracts[id] = actual.getJSONObject("output").put("revision", current)
  }

  private fun recover() {
    if (recovered) return
    val dirs = if (root.exists()) checkNotNull(root.listFiles()) { "SLOT_STORE_UNAVAILABLE" } else emptyArray()
    for (dir in dirs.sortedBy { it.name }) {
      val id = dir.name
      if (id == LiveBinding.CONTEXT || !LiveBinding.handles(id)) continue
      try {
        val slots = File(checkedDirectory(id), "slots")
        if (!File(slots, HotBundleSlotManager.STATE_FILE).isFile) continue
        val signed = RegionSlots(slots).recoveredProgram() ?: continue
        val code = JSONObject(signed)
        check(code.opt("owner") == id && code.opt("source") is String) { "DOMAIN_MISMATCH" }
        if (code.getString("source").isNotEmpty()) owner(id)
      } catch (_: Exception) {
        // Do not guess what a damaged program subscribed to or block recovery of a healthy owner.
        unavailable.add(id)
      }
    }
    recovered = true
  }

  private fun directory(): Map<String, JSONObject> {
    for ((id, program) in programs) if (LiveBinding.service(id)) {
      try {
        val status = program.call("status", JSONObject())
        check(!status.optBoolean("active") || status.optBoolean("ready")) { "NOT_AVAILABLE" }
        refresh(id, status)
        unavailable.remove(id)
      } catch (_: Exception) {
        contracts.remove(id)
        unavailable.add(id)
      }
    }
    return contracts.toSortedMap()
  }

  private fun invoke(id: String, args: JSONObject, checkLive: () -> Unit): JSONObject {
    require(LiveBinding.service(id)) { "INVALID_SERVICE" }
    val handler = programs[LiveBinding.ROUTER]
    val router = handler?.takeIf {
      val status = it.call("status", JSONObject())
      val active = status.getBoolean("active")
      check(!active || status.optBoolean("ready")) { "NOT_AVAILABLE" }
      active
    }
    val snapshot = directory()
    check(unavailable.isEmpty()) { "OWNER_RECOVERY_REQUIRED" }
    return LiveBatch(snapshot, ::state, { key, facts -> programs.getValue(key).invoke(facts) },
      router?.let { it::invoke }, checkLive).execute(id, args.getString("name"), args.opt("data") ?: JSONObject.NULL) {
      commit(it, checkLive)
    }
  }

  fun call(method: String, args: JSONObject, publisher: JSONObject?): JSONObject {
    val id = args.optString("target")
    val deadline = SystemClock.elapsedRealtime() + 12_000
    check(gate.tryLock(2, TimeUnit.SECONDS)) { "SERVICE_BUSY" }
    try {
      val checkLive = {
        check(enabled()) { "RECOVERY_LOCKED" }
        check(SystemClock.elapsedRealtime() < deadline) { "SERVICE_TIMEOUT" }
      }
      checkLive()
      if (id == LiveBinding.CONTEXT && method != "services") {
        return contextOwner().call(method, args, publisher)
      }
      recover()
      if (method == "services") return JSONObject().put("services", JSONObject(directory()))
        .put("recoveryRequired", JSONArray(unavailable.sorted()))
      require(LiveBinding.handles(id)) { "INVALID_SERVICE" }
      if (method == "invoke") return invoke(id, args, checkLive)
      if (method == "state") {
        require(LiveBinding.service(id)) { "INVALID_SERVICE" }
        return JSONObject().put("state", state(id))
      }
      require(method in setOf("status", "read", "snapshot", "verify", "apply", "probe", "reset", "undo")) { "UNKNOWN_METHOD" }
      // Inspect and preflight temporary names without retaining a writer. An inactive signed
      // tombstone still owns its revision and undo proof, but never uses a running service slot.
      val active = programs[id]
      if (active == null && method in setOf("status", "read") &&
        !File(checkedDirectory(id), "slots/" + HotBundleSlotManager.STATE_FILE).exists()) {
        return JSONObject().put("target", id).put("revision", "builtin").put("active", false)
          .put("ready", false).put("rollbacks", 0).apply { if (method == "read") put("source", "") }
      }
      if (active == null && LiveBinding.service(id) && method in setOf("apply", "undo")) {
        check(programs.keys.count(LiveBinding::service) < LiveBinding.LIMIT) { "SERVICE_LIMIT" }
      }
      val p = active ?: newProgram(id)
      try {
        val result = p.call(method, args, publisher)
        if (method !in setOf("snapshot", "probe")) {
          if (result.optBoolean("active")) programs[id] = p else programs.remove(id)
          refresh(id, result)
          if (!result.optBoolean("active") || result.optBoolean("ready")) unavailable.remove(id)
        }
        return result
      } finally {
        if (programs[id] !== p) p.retire()
      }
    } finally { gate.unlock() }
  }

  // Stop admission synchronously; the owning initializer drains resources away from the UI.
  fun stop() { closed = true }

  fun retire() {
    stop()
    synchronized(this) { contextProgram?.retire() }
    gate.lock()
    try {
      programs.values.forEach { it.retire() }
      database?.close()
      database = null
    } finally { gate.unlock() }
  }
}
