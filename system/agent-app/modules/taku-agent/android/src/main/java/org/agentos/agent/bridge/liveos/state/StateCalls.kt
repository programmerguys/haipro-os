// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import com.haipro.live.state.AgentCells
import com.haipro.live.state.Envelope
import com.haipro.live.state.StateCells
import com.haipro.live.state.StateException
import org.json.JSONArray
import org.json.JSONObject

/**
 * The five `state.*` Live-OS calls over one [StateCells] (spec §3.4). JSON in, JSON out; a failure throws a
 * [StateException] whose message is its code, which LiveOsHost turns into `{"ok":false,"code":…}`.
 *
 * - `state.put {key, version, json, prev?:{version, json}}` → `{ok, version, trial}`: writes `json` as `version`,
 *   or `prev` while this generation is still in its trial (spec §3.3 rule 2; JS owns the codecs, so it sends the
 *   previous-version encoding itself). `version` is the major version actually written.
 * - `state.get {key, maxVersion}` → `{ok, found:true, version, epoch, writtenAt, json}` or
 *   `{ok, found:false, reason, parkedVersion?}`: a value above `maxVersion` is parked in the quarantine, never
 *   deleted (rule 3). TTL and migrations are the reader's (JS) business.
 * - `state.remove {key, maxVersion}`, `state.keys {prefix}`, `state.dump {}`.
 *
 * Every call except dump stays in memory (the mmap'd log), so it may run synchronously on the JS thread.
 */
class StateCalls(private val cells: () -> StateCells) {
  fun put(argsJson: String): String {
    val args = parse(argsJson)
    val key = key(args)
    val version = version(args, "version")
    val json = string(args, "json")
    val prev = args.optJSONObject("prev")
    val prevVersion = prev?.let { version(it, "version") } ?: -1
    val prevJson = prev?.let { string(it, "json") }
    val limit = AgentCells.maxBytesFor(key)
    val payload = json.toByteArray(Charsets.UTF_8)
    val prevPayload = prevJson?.toByteArray(Charsets.UTF_8)
    if (payload.size > limit || (prevPayload != null && prevPayload.size > limit)) throw StateException(StateException.VALUE_TOO_LARGE)
    val store = cells()
    val written = store.putRaw(key, version, payload, prevVersion, prevPayload)
    return JSONObject().put("ok", true).put("version", written).put("trial", written != version).toString()
  }

  fun get(argsJson: String): String {
    val args = parse(argsJson)
    val raw = cells().getRaw(key(args), version(args, "maxVersion"))
    val out = JSONObject().put("ok", true).put("found", raw.found)
    if (raw.found) {
      out.put("version", raw.version).put("epoch", raw.epoch).put("writtenAt", raw.writtenAtMs)
        .put("json", String(raw.payload, Charsets.UTF_8))
    } else {
      out.put("reason", raw.reason)
    }
    if (raw.parkedVersion >= 0) out.put("parkedVersion", raw.parkedVersion)
    return out.toString()
  }

  fun remove(argsJson: String): String {
    val args = parse(argsJson)
    cells().removeRaw(key(args), version(args, "maxVersion"))
    return OK
  }

  fun keys(argsJson: String): String {
    val args = parse(argsJson)
    val prefix = args.optString("prefix", "")
    if (prefix.length > StateCells.MAX_CELL_KEY_BYTES) throw StateException(BAD_ARGS)
    return JSONObject().put("ok", true).put("keys", JSONArray(cells().keys(prefix))).toString()
  }

  /** Everything stored, parked values included; can be large (up to the 4 MB log), so JS calls it async. */
  fun dump(@Suppress("UNUSED_PARAMETER") argsJson: String): String {
    val store = cells()
    val entries = JSONArray()
    for (entry in store.dump()) {
      val item = JSONObject().put("key", entry.key)
      val e = entry.envelope
      if (e == null) {
        item.put("torn", true)
      } else {
        item.put("version", e.version).put("epoch", e.epoch).put("writtenAt", e.writtenAtMs).put("legacy", e.legacy)
          .put("json", String(e.payload, Charsets.UTF_8))
      }
      entries.put(item)
    }
    val log = store.log()
    return JSONObject().put("ok", true).put("unit", store.unit()).put("file", AgentCells.FILE).put("trial", store.inTrial())
      .put("parked", store.parkedCount()).put("usedBytes", log.usedBytes()).put("capacity", log.capacity())
      .put("droppedOnOpen", log.droppedOnOpen()).put("cells", entries).toString()
  }

  private fun parse(argsJson: String): JSONObject = try {
    JSONObject(argsJson)
  } catch (_: Exception) {
    throw StateException(BAD_ARGS)
  }

  private fun key(args: JSONObject): String {
    val key = args.opt("key") as? String ?: throw StateException(BAD_ARGS)
    if (key.isEmpty()) throw StateException(StateException.KEY_INVALID)
    return key
  }

  private fun version(args: JSONObject, name: String): Int {
    val value = args.opt(name) as? Number ?: throw StateException(BAD_ARGS)
    val d = value.toDouble()
    if (d != Math.floor(d) || d < 0 || d > Envelope.MAX_VERSION) throw StateException(StateException.BAD_VERSION)
    return d.toInt()
  }

  private fun string(args: JSONObject, name: String): String = args.opt(name) as? String ?: throw StateException(BAD_ARGS)

  companion object {
    const val BAD_ARGS = "STATE_BAD_ARGS"
    private const val OK = """{"ok":true}"""
  }
}
