package org.agentos.agent.bridge.regions

import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

/** Only this normalized request, signed together with the program, may select facts or effects.
 * Neither a hit returned from JS nor a value in the bus can supply an intent or redirect a write. */
internal object RegionInputSpec {
  private val sampledOnly = setOf("storage", "memory")
  private val device = sampledOnly + setOf("nextAlarm", "network", "powerSave", "dark", "timezone", "headphones", "bluetoothAudio")
  private val hit = Regex("[A-Za-z0-9_.:/-]{1,96}")
  private val component = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*/\.?[A-Za-z_][A-Za-z0-9_.$]*""")
  // Leave room in RegionWire for persisted state, the event and the device envelope.
  private const val TOPIC_BYTES = 24 * 1024

  fun outputTopic(name: String): String {
    require(RegionIdentity.valid(name)) { "INVALID_ACTION_OWNER" }
    return "region.$name"
  }

  private fun exact(input: JSONObject, vararg fields: String) {
    require(input.keys().asSequence().all { it in fields }) { "UNKNOWN_INPUT_FIELD" }
  }

  fun normalize(input: JSONObject): JSONObject {
    exact(input, "clock", "battery", "topics", "actions", "device")
    val out = JSONObject()
    if (input.has("clock")) {
      val clock = input.opt("clock")
      require(clock == "minute" || clock == "day") { "INVALID_CLOCK" }
      out.put("clock", clock)
    }
    if (input.has("battery")) {
      val battery = input.opt("battery")
      require(battery is Boolean) { "INVALID_BATTERY" }
      if (battery) out.put("battery", true)
    }
    if (input.has("device")) {
      val array = requireNotNull(input.optJSONArray("device")) { "INVALID_DEVICE_FACTS" }
      val names = sortedSetOf<String>()
      for (i in 0 until array.length()) {
        val name = array.opt(i)
        require(name is String && name in device && names.add(name)) { "INVALID_DEVICE_FACT" }
      }
      if (names.isNotEmpty()) out.put("device", JSONArray(names))
    }
    if (input.has("topics")) {
      val array = requireNotNull(input.optJSONArray("topics")) { "INVALID_TOPICS" }
      require(array.length() <= 8) { "TOO_MANY_INPUT_TOPICS" }
      val names = sortedSetOf<String>()
      for (i in 0 until array.length()) {
        val topic = array.opt(i)
        require(topic is String && LiveDataBus.TOPIC.matches(topic) && names.add(topic)) { "INVALID_TOPIC" }
      }
      if (names.isNotEmpty()) out.put("topics", JSONArray(names))
    }
    if (input.has("actions")) {
      val actions = requireNotNull(input.optJSONObject("actions")) { "INVALID_ACTIONS" }
      require(actions.length() <= 12) { "TOO_MANY_INPUT_ACTIONS" }
      val normalized = JSONObject()
      for (id in actions.keys().asSequence().sorted()) {
        require(hit.matches(id)) { "INVALID_ACTION_ID" }
        val entry = requireNotNull(actions.optJSONObject(id)) { "INVALID_ACTION" }
        normalized.put(id, normalizeAction(entry))
      }
      if (normalized.length() != 0) out.put("actions", normalized)
    }
    require(out.toString().toByteArray().size <= 8192) { "INPUTS_TOO_LARGE" }
    return out
  }

  // JSONTokener must receive a quoted JSON string for a string-valued publication.
  fun jsonValue(value: Any): String = JSONArray().put(value).toString().let { it.substring(1, it.lastIndex) }

  /** Verify the winning local value, not just acceptance by a method. An intervening
   * newer write from the broker or expiry must never be reported as the program's value. */
  fun publish(
    ownerName: String,
    action: JSONObject,
    set: (String, String, Long) -> String?,
    get: (String) -> JSONObject?,
  ): JSONObject {
    val topic = outputTopic(ownerName)
    val json = jsonValue(action.get("value"))
    val ttl = action.getLong("ttlMs")
    val failure = set(topic, json, ttl)
    if (failure != null) return JSONObject().put("ok", false).put("code", failure)
    val entry = get(topic)
    if (entry == null || entry.optString("source") != "app" ||
      jsonValue(entry.get("value")) != json || entry.optLong("ttlMs") != ttl) {
      return JSONObject().put("ok", false).put("code", "PUBLICATION_NOT_CURRENT")
    }
    return JSONObject().put("ok", true).put("effect", "published").put("topic", topic).put("at", entry.getLong("at"))
  }

  private fun normalizeAction(action: JSONObject): JSONObject {
    val type = action.opt("type")
    val out = JSONObject().put("type", type)
    return when (type) {
      "launch" -> {
        exact(action, "type", "key")
        val key = action.opt("key")
        require(key is String && key.length <= 384 && component.matches(key)) { "INVALID_APP_KEY" }
        out.put("key", key)
      }
      "publish" -> {
        exact(action, "type", "value", "ttlMs")
        require(!action.isNull("value")) { "INVALID_PUBLICATION" }
        val value = action.get("value")
        require(jsonValue(value).toByteArray().size <= 1024) { "PUBLICATION_TOO_LARGE" }
        val ttl = if (action.has("ttlMs")) action.opt("ttlMs") else 60_000L
        require(ttl is Int || ttl is Long) { "INVALID_PUBLICATION_TTL" }
        val millis = (ttl as Number).toLong()
        require(millis in 1..LiveDataBus.MAX_TTL_MS) { "INVALID_PUBLICATION_TTL" }
        out.put("value", value).put("ttlMs", millis)
      }
      else -> throw IllegalArgumentException("INVALID_ACTION_TYPE")
    }
  }

  data class Facts(val data: JSONObject, val fingerprint: String, val expiresAt: Long?)
  private val emptyFingerprint = sha256Hex("{}".toByteArray())
  fun empty() = Facts(JSONObject(), emptyFingerprint, null)
  fun hasFacts(config: JSONObject): Boolean =
    config.has("topics") || config.has("clock") || config.has("device") || config.optBoolean("battery")

  fun deviceKeys(config: JSONObject): Set<String> {
    val keys = config.optJSONArray("device") ?: return emptySet()
    return (0 until keys.length()).map { keys.getString(it) }.toSet()
  }

  // Capacity is sampled on evaluation. Never turn RAM fluctuations into a trigger when
  // an unrelated topic changes or when starting the evaluator changes memory pressure.
  fun watchConfig(config: JSONObject): JSONObject {
    val keys = deviceKeys(config)
    if (keys.none { it in sampledOnly }) return config
    val watched = keys - sampledOnly
    return JSONObject().apply {
      for (key in config.keys()) if (key != "device") put(key, config.get(key))
      if (watched.isNotEmpty()) put("device", JSONArray(watched))
    }
  }

  fun storage(available: Long, free: Long, total: Long): JSONObject? {
    if (total <= 0 || available !in 0L..free || free > total) return null
    return JSONObject().put("availableBytes", available).put("freeBytes", free).put("totalBytes", total)
  }

  fun memory(available: Long, total: Long, low: Boolean): JSONObject? {
    if (total <= 0 || available !in 0L..total) return null
    return JSONObject().put("availableBytes", available).put("totalBytes", total).put("lowMemory", low)
  }

  // Accept only connected output classes reported by AudioManager. Bluetooth speakers must
  // not be described as headphones when Android only knows their generic transport.
  fun audioClass(outputs: Set<Int>, bluetooth: Boolean): Boolean = outputs.any { type ->
    when (type) {
      android.media.AudioDeviceInfo.TYPE_BLE_HEADSET -> true
      android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
      android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
      android.media.AudioDeviceInfo.TYPE_BLE_BROADCAST,
      android.media.AudioDeviceInfo.TYPE_HEARING_AID -> bluetooth
      android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
      android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
      android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> !bluetooth
      else -> false
    }
  }

  /**
   * The bus merges both actual writers and removes expired entries. Select only declared topics.
   * Don't hash the bus sequence/current time into the fingerprint. Unrelated publications must not
   * trigger an evaluation. Oversized entries are explicit unavailability, not bad program code.
   */
  fun project(
    config: JSONObject, entries: JSONObject?, battery: JSONObject?, now: Long, zone: TimeZone,
    readDevice: (String) -> Any? = { null },
  ): Facts {
    val data = JSONObject()
    val errors = JSONObject()
    var expires: Long? = null
    val topics = config.optJSONArray("topics")
    if (topics != null) {
      val selected = JSONObject()
      var remaining = TOPIC_BYTES
      for (i in 0 until topics.length()) {
        val name = topics.getString(i)
        val item = entries?.optJSONObject(name)
        selected.put(name, JSONObject.NULL)
        if (entries == null) errors.put(name, "UNAVAILABLE")
        if (item == null) continue
        val ttl = item.optLong("ttlMs")
        if (ttl > 0) {
          val at = item.optLong("at")
          val until = if (at > Long.MAX_VALUE - ttl) Long.MAX_VALUE else at + ttl
          if (until <= now) continue
          expires = minOf(expires ?: until, until)
        }
        val cost = item.toString().toByteArray().size
        if (cost > remaining) errors.put(name, "INPUT_TOPIC_BUDGET")
        else {
          remaining -= cost
          selected.put(name, item)
        }
      }
      data.put("topics", selected)
      if (errors.length() != 0) data.put("errors", errors)
    }
    if (config.has("device")) {
      val sampled = JSONObject()
      val missing = JSONObject()
      for (name in deviceKeys(config)) {
        // JSON null is a valid observation (e.g. no next alarm). Kotlin null indicates
        // the service did not provide a usable answer, distinguishable from false.
        val value = try {
          if (name == "timezone") zone.id else readDevice(name)
        } catch (_: Exception) { null }
        if (value === null) missing.put(name, "UNAVAILABLE")
        sampled.put(name, value ?: JSONObject.NULL)
      }
      data.put("device", sampled)
      if (missing.length() != 0) data.put("deviceErrors", missing)
    }
    if (config.optBoolean("battery")) data.put("battery", battery ?: JSONObject.NULL)
    if (!config.has("clock")) return Facts(data, sha256Hex(data.toString().toByteArray()), expires)
    val offset = zone.getOffset(now)
    val period = if (config.getString("clock") == "day") 86_400_000L else 60_000L
    data.put("timezone", zone.id).put("utcOffsetMinutes", offset / 60_000)
    val fingerprint = data.toString() + ":" + Math.floorDiv(now + offset, period)
    data.put("now", now)
    return Facts(data, sha256Hex(fingerprint.toByteArray()), expires)
  }
}
