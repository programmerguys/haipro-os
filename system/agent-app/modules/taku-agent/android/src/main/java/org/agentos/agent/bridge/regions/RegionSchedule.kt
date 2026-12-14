package org.agentos.agent.bridge.regions

import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.json.JSONArray
import org.json.JSONObject

/** Only the signed program chooses a delivery mode. Its untrusted result cannot turn delivery on. */
internal object RegionSchedule {
  const val MINUTES = "minutes"
  const val SECONDS = "intervalSeconds"
  const val UNTIL = "until"
  const val MAX_WINDOW = 30 * 60_000L
  const val DELIVERY = "delivery"
  const val NONE = "none"
  const val ISLAND = "island"
  const val NOTIFICATION = "notification"
  const val MAX_AGE = 12 * 60 * 60 * 1000L

  fun normalize(raw: JSONObject, now: Long = System.currentTimeMillis()): JSONObject {
    if (!raw.has("samples")) return validated(raw, now)
    require(raw.has(SECONDS) && !raw.has(UNTIL)) { "INVALID_BACKGROUND" }
    val count = integer(raw.opt("samples"), "INVALID_BACKGROUND")
    val seconds = integer(raw.opt(SECONDS), "INVALID_BACKGROUND")
    require(count in 1L..64L && seconds in 5L..900L) { "INVALID_BACKGROUND" }
    // Anchor once before signing. A cold restore or an unrelated module change must never
    // start another sampling window. The exclusive end follows the final requested slot.
    val expanded = JSONObject(raw.toString()).apply {
      remove("samples")
      put(UNTIL, now + (count + 1) * seconds * 1000L)
    }
    return validated(expanded, now)
  }

  // Reopening an already expired signed revision must not break its foreground program.
  fun restored(raw: JSONObject): JSONObject = validated(raw, null)

  private fun validated(raw: JSONObject, now: Long?): JSONObject {
    if (raw.length() == 0) return JSONObject()
    if (raw.has(SECONDS)) {
      require(raw.keys().asSequence().all { it == SECONDS || it == UNTIL || it == DELIVERY }) { "INVALID_BACKGROUND" }
      val step = integer(raw.opt(SECONDS), "INVALID_BACKGROUND")
      val until = integer(raw.opt(UNTIL), "INVALID_BACKGROUND")
      require(step in 5L..900L && raw.opt(DELIVERY) == NONE && until > 0L) { "INVALID_BACKGROUND" }
      if (now != null) require(until > now && until - now <= minOf(MAX_WINDOW, 120_000L * step)) { "INVALID_BACKGROUND_WINDOW" }
      return JSONObject().put(SECONDS, step.toInt()).put(UNTIL, until).put(DELIVERY, NONE)
    }
    require(raw.keys().asSequence().all { it == MINUTES || it == DELIVERY }) { "INVALID_BACKGROUND" }
    val every = integer(raw.opt(MINUTES), "INVALID_BACKGROUND")
    val delivery = if (raw.has(DELIVERY)) raw.opt(DELIVERY) else NONE
    require(every in 15L..1440L && delivery in setOf(NONE, NOTIFICATION, ISLAND)) { "INVALID_BACKGROUND" }
    return JSONObject().put(MINUTES, every.toInt()).put(DELIVERY, delivery)
  }

  /** The scheduler record is a receipt, never a grant. Require the signed period and delivery. */
  fun matches(record: JSONObject, signed: JSONObject?): Boolean {
    val stored = record.optJSONObject("config") ?: return false
    if (signed == null || signed.length() == 0) return false
    return runCatching {
      val expected = restored(signed)
      val actual = restored(stored)
      if (expected.has(SECONDS)) actual.getInt(SECONDS) == expected.getInt(SECONDS) &&
        actual.getLong(UNTIL) == expected.getLong(UNTIL)
      else actual.getInt(MINUTES) == expected.getInt(MINUTES) && actual.getString(DELIVERY) == expected.getString(DELIVERY)
    }.getOrDefault(false)
  }

  // Wall-clock slots run backwards from the exclusive endpoint. Skip elapsed slots on restore.
  fun begin(record: JSONObject, now: Long) {
    val spec = record.getJSONObject("config")
    if (!spec.has(SECONDS) || record.has("startedAt")) return
    val step = spec.getLong(SECONDS) * 1000L
    val end = spec.getLong(UNTIL)
    val remaining = (end - now - 1).coerceIn(0L, MAX_WINDOW)
    record.put("startedAt", now).put("samples", 0).put("missed", 0)
      .put("nextAt", end - (remaining / step) * step)
  }

  fun expired(record: JSONObject, now: Long): Boolean {
    val end = record.optJSONObject("config")?.optLong(UNTIL) ?: return false
    return end > 0 && (now >= end || end - now > MAX_WINDOW || now < record.optLong("startedAt"))
  }

  // Reserve slots before execution. A killed, cancelled or failed evaluation counts as missed.
  // Only a real completed evaluation can credit one sample, regardless of how many slots elapsed.
  fun claim(record: JSONObject, now: Long): Boolean {
    val spec = record.getJSONObject("config")
    val next = record.getLong("nextAt")
    val last = minOf(now, spec.getLong(UNTIL) - 1L)
    if (last < next) return false
    val step = spec.getLong(SECONDS) * 1000L
    val count = 1L + (last - next) / step
    record.put("nextAt", next + count * step).put("missed", record.optLong("missed") + count)
      .put("lastSlotAt", next + (count - 1) * step)
    return true
  }

  fun complete(record: JSONObject, actual: Long, reserved: Boolean) {
    val times = record.optJSONArray("sampleTimes") ?: JSONArray()
    if (times.length() >= 64) times.remove(0)
    record.put("samples", record.optLong("samples") + 1).put("lastSampleAt", actual)
      .put("sampleTimes", times.put(actual))
    if (reserved) record.put("missed", record.optLong("missed") - 1)
      .put("lateByMs", maxOf(0L, actual - record.getLong("lastSlotAt")))
  }

  private fun integer(value: Any?, code: String): Long {
    require(value is Number) { code }
    val number = value.toLong()
    require(number in 0L..9007199254740991L && value.toDouble() == number.toDouble()) { code }
    return number
  }

  /** Use a stable namespace inside this app. The scheduler also checks the exact service and target. */
  fun jobId(target: String): Int = 0x5a000000 or sha256Hex(target.toByteArray()).take(6).toInt(16)

  fun notice(output: JSONObject, delivery: String, now: Long): RegionNotice? {
    if (delivery == NONE || output.isNull("notice")) return null
    val obj = requireNotNull(output.optJSONObject("notice")) { "INVALID_NOTICE" }
    require(obj.keys().asSequence().all { it in setOf("title", "text", "compact", "expiresAt") }) { "INVALID_NOTICE" }
    val deadline = if (obj.has("expiresAt")) integer(obj.opt("expiresAt"), "INVALID_NOTICE") else null
    require(deadline != null || delivery == NOTIFICATION) { "INVALID_NOTICE" }
    if (deadline != null && deadline <= now) return null
    require(deadline == null || deadline - now <= MAX_AGE) { "INVALID_NOTICE" }
    fun label(key: String, max: Int, default: String? = null): String {
      val raw = if (obj.has(key)) obj.opt(key) as? String else default
      val text = requireNotNull(raw) { "INVALID_NOTICE" }.trim()
      require(text.codePointCount(0, text.length) <= max &&
        text.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) { "INVALID_NOTICE" }
      return text
    }
    val title = label("title", 80)
    require(title.isNotEmpty()) { "INVALID_NOTICE" }
    val end = title.offsetByCodePoints(0, minOf(16, title.codePointCount(0, title.length)))
    val compact = label("compact", 16, title.substring(0, end))
    require(compact.isNotEmpty()) { "INVALID_NOTICE" }
    return RegionNotice(title, label("text", 240, ""), compact, deadline)
  }

  fun validTap(record: JSONObject, revision: String?, token: String?, now: Long): Boolean =
    !revision.isNullOrEmpty() && !token.isNullOrEmpty() &&
      revision == record.optString("revision") && token == record.optString("token") &&
      record.has("postedAt") && now in record.optLong("postedAt") until record.optLong("deadline")

  fun validRun(record: JSONObject, revision: String, generation: String): Boolean =
    revision.isNotEmpty() && generation.isNotEmpty() && revision == record.optString("revision") &&
      generation == record.optString("generation")
}

/** Only a digest and the route receipt are persisted. Never store a copy of user-visible text. */
internal data class RegionNotice(
  val title: String, val text: String, val compact: String, val expiresAt: Long?,
) {
  fun digest(island: Boolean) = sha256Hex(listOf(title, text, if (island) compact else "").joinToString("\u0000").toByteArray())

  // Do not restart an ongoing activity's lifetime on refresh, even if a program uses now + delta.
  fun deadline(now: Long, previous: Long): Long {
    val desired = expiresAt ?: now + 60 * 60_000L
    return if (previous > now) minOf(previous, desired) else desired
  }

  fun payload(start: Long, end: Long): JSONObject {
    val slot = JSONObject().put("type", "text").put("text", compact)
    val expanded = JSONObject().put("template", "basic").put("title", title)
    if (text.isNotEmpty()) expanded.put("body", text)
    return JSONObject().put("version", 2).put("tap", "open").put("alert", false)
      .put("timeoutS", ((end - start + 999L) / 1000).coerceIn(1L, 43200L))
      .put("compact", JSONObject().put("b", slot)).put("expanded", expanded)
  }
}
