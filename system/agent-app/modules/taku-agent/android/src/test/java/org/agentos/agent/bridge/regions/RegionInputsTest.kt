package org.agentos.agent.bridge.regions

import android.media.AudioDeviceInfo
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class RegionInputsTest {
  private val utc = TimeZone.getTimeZone("UTC")
  private var now = 1_000L
  private val bus = LiveDataBus { now }
  private fun normalize(raw: String) = RegionInputs.normalize(JSONObject(raw))
  private fun facts(raw: String, battery: JSONObject? = null, zone: TimeZone = utc) =
    RegionInputSpec.project(normalize(raw), bus.snapshot().getJSONObject("topics"), battery, now, zone)

  private fun refuse(code: String, raw: String) {
    val failure = assertThrows(IllegalArgumentException::class.java) { normalize(raw) }
    assertEquals(code, failure.message)
  }

  @Test fun emptyConfigGivesNoImplicitInputs() {
    bus.set("weather", "29")
    val none = normalize("""{"topics":[],"battery":false,"actions":{}}""")
    assertEquals(0, none.length())
    assertEquals(0, facts("{}", JSONObject().put("percent", 25)).data.length())
  }

  @Test fun normalizeIsStableAndStrict() {
    val normalized = normalize("""{"battery":true,"topics":["weather","agenda.next"],"clock":"minute"}""")
    assertEquals("agenda.next", normalized.getJSONArray("topics").getString(0))
    assertEquals(normalized.toString(), RegionInputs.normalize(normalized).toString())
    refuse("UNKNOWN_INPUT_FIELD", """{"pendingIntent":"foo"}""")
    refuse("INVALID_BATTERY", """{"battery":"true"}""")
    refuse("INVALID_CLOCK", """{"clock":"millisecond"}""")
    refuse("INVALID_TOPICS", """{"topics":"*"}""")
    refuse("INVALID_TOPIC", """{"topics":["alpha","alpha"]}""")
    refuse("INVALID_TOPIC", """{"topics":["org.*"]}""")
    refuse("INVALID_TOPIC", """{"topics":[null]}""")
    refuse("TOO_MANY_INPUT_TOPICS", JSONObject().put("topics", JSONArray((0..8).map { "topic$it" })).toString())
  }

  @Test fun unrelatedWritesAndTimePassingDoNotRefreshFacts() {
    val config = """{"topics":["trip.gate"]}"""
    bus.set("trip.gate", """{"value":"C3"}""", 5000)
    val initial = facts(config)
    now += 300
    bus.set("trip.private", """"another trip"""")
    val later = facts(config)
    assertEquals(initial.fingerprint, later.fingerprint)
    assertEquals(1, later.data.getJSONObject("topics").length())
    assertFalse(later.data.toString().contains("another trip"))
    assertEquals(64, later.fingerprint.length)
    bus.set("trip.gate", """{"value":"C4"}""")
    assertNotEquals(later.fingerprint, facts(config).fingerprint)
    bus.set("trip.gate", null)
    val cleared = facts(config)
    assertTrue(cleared.data.getJSONObject("topics").isNull("trip.gate"))
    assertFalse(cleared.data.has("errors"))
  }

  @Test fun expiryRevealsOlderLiveValueAndRearmsForItsOwnExpiry() {
    val config = """{"topics":["x"]}"""
    val broker = """{"schema":"haipro.live-data/1","boot":"abc","seq":2,
      "topics":{"x":{"at":550,"value":"old","ttlMs":1000}}}"""
    assertTrue(bus.offerBroker(broker))
    bus.set("x", """"new"""", 200)
    val first = facts(config)
    assertEquals(1200L, first.expiresAt)
    now = 1200
    val next = facts(config)
    assertEquals("old", next.data.getJSONObject("topics").getJSONObject("x").getString("value"))
    assertEquals(1550L, next.expiresAt)
    assertNotEquals(first.fingerprint, next.fingerprint)
    now = 1550
    assertNull(facts(config).expiresAt)
    assertTrue(facts(config).data.getJSONObject("topics").isNull("x"))
  }

  @Test fun boundedUtf8ProjectionIncludesAReasonAndKeepsOtherInputs() {
    for (name in listOf("a", "b")) bus.set(name, RegionInputSpec.jsonValue("水".repeat(5900)))
    bus.set("c", "27")
    val result = facts("""{"topics":["a","b","c"]}""").data
    val topics = result.getJSONObject("topics")
    assertTrue(topics.has("a") && !topics.isNull("a"))
    assertTrue(topics.has("b") && topics.isNull("b"))
    assertEquals("INPUT_TOPIC_BUDGET", result.getJSONObject("errors").getString("b"))
    assertEquals(27, topics.getJSONObject("c").getInt("value"))
    assertTrue(result.toString().toByteArray().size < 26 * 1024)
    val unavailable = RegionInputSpec.project(normalize("""{"topics":["c"]}"""), null, null, now, utc)
    assertEquals("UNAVAILABLE", unavailable.data.getJSONObject("errors").getString("c"))
  }

  @Test fun minuteAndDayUseLocalBoundariesAndRespectTimezoneChanges() {
    val minute = """{"clock":"minute"}"""
    val day = """{"clock":"day"}"""
    val a = facts(minute)
    now = 59999
    assertEquals(a.fingerprint, facts(minute).fingerprint)
    now++
    assertNotEquals(a.fingerprint, facts(minute).fingerprint)
    val east = TimeZone.getTimeZone("Asia/Shanghai")
    assertNotEquals(facts(day).fingerprint, facts(day, zone = east).fingerprint)
    now = 16 * 60 * 60 * 1000L - 1
    val dusk = facts(day, zone = east)
    now++
    val midnight = facts(day, zone = east)
    assertNotEquals(dusk.fingerprint, midnight.fingerprint)
    assertEquals(480, midnight.data.getInt("utcOffsetMinutes"))
    assertEquals(now, midnight.data.getLong("now"))
  }

  @Test fun batteryOnlyChangesInvalidateSubscribedPrograms() {
    val config = """{"battery":true}"""
    val battery = JSONObject().put("percent", 82).put("charging", false)
    assertNotEquals(facts(config).fingerprint, facts(config, battery).fingerprint)
    assertTrue(facts(config).data.isNull("battery"))
    assertEquals(facts("{}").fingerprint, facts("{}", battery).fingerprint)
    val present = facts(config, battery).fingerprint
    assertNotEquals(present, facts(config, battery.put("charging", true)).fingerprint)
  }

  @Test fun deviceFactsAreClosedAndOptional() {
    assertEquals(0, normalize("""{"device":[]}""").length())
    refuse("INVALID_DEVICE_FACTS", """{"device":true}""")
    refuse("INVALID_DEVICE_FACT", """{"device":["ssid"]}""")
    refuse("INVALID_DEVICE_FACT", """{"device":["network","network"]}""")
    refuse("INVALID_DEVICE_FACT", """{"device":["location"]}""")
    val config = normalize("""{"device":["nextAlarm","dark","network","powerSave","timezone"]}""")
    assertTrue(RegionInputSpec.hasFacts(config))
    assertEquals("dark", config.getJSONArray("device").getString(0))
    val requested = mutableListOf<String>()
    val snapshot = RegionInputSpec.project(config, null, null, now, utc) { name ->
      requested.add(name)
      when (name) {
        "nextAlarm" -> JSONObject.NULL
        "dark" -> false
        "network" -> throw SecurityException()
        "powerSave" -> true
        else -> error("unexpected source")
      }
    }
    assertEquals(listOf("dark", "network", "nextAlarm", "powerSave"), requested)
    val data = snapshot.data.getJSONObject("device")
    assertFalse(data.getBoolean("dark"))
    assertTrue(data.getBoolean("powerSave"))
    assertEquals("UTC", data.getString("timezone"))
    assertTrue(data.has("nextAlarm") && data.isNull("nextAlarm"))
    assertTrue(data.has("network") && data.isNull("network"))
    assertEquals(1, snapshot.data.getJSONObject("deviceErrors").length())
    assertEquals("UNAVAILABLE", snapshot.data.getJSONObject("deviceErrors").getString("network"))
  }

  @Test fun capacityFactsUseLongByteCountsAndDistinguishZeroFromUnavailable() {
    val config = normalize("""{"device":["storage","memory"]}""")
    val total = 128L * 1024 * 1024 * 1024
    val facts = RegionInputSpec.project(config, null, null, now, utc) { name ->
      when (name) {
        "storage" -> RegionInputSpec.storage(0L, 1_234_567L, total)
        "memory" -> RegionInputSpec.memory(8_000_000_001L, 16_000_000_000L, false)
        else -> error("unrequested")
      }
    }
    val device = facts.data.getJSONObject("device")
    val storage = device.getJSONObject("storage")
    assertEquals(0L, storage.getLong("availableBytes"))
    assertEquals(1_234_567L, storage.getLong("freeBytes"))
    assertEquals(total, storage.getLong("totalBytes"))
    val memory = device.getJSONObject("memory")
    assertEquals(8_000_000_001L, memory.getLong("availableBytes"))
    assertEquals(16_000_000_000L, memory.getLong("totalBytes"))
    assertFalse(memory.getBoolean("lowMemory"))
    assertNull(RegionInputSpec.storage(-1L, 1L, total))
    assertNull(RegionInputSpec.memory(1L, 0L, true))
    assertTrue(RegionInputSpec.memory(0L, total, true)!!.getBoolean("lowMemory"))
  }

  @Test fun capacitySamplesDoNotRegisterWatchersOrPolluteOtherSubscriptions() {
    val only = normalize("""{"device":["storage","memory"]}""")
    assertTrue(RegionInputSpec.hasFacts(only))
    assertFalse(RegionInputSpec.hasFacts(RegionInputSpec.watchConfig(only)))
    val mixed = normalize("""{"device":["memory","dark","storage"],"clock":"minute","topics":["activity"]}""")
    val watched = RegionInputSpec.watchConfig(mixed)
    assertEquals(setOf("dark"), RegionInputSpec.deviceKeys(watched))
    assertEquals("minute", watched.getString("clock"))
    assertEquals("activity", watched.getJSONArray("topics").getString(0))
    assertEquals(setOf("dark", "memory", "storage"), RegionInputSpec.deviceKeys(mixed))
  }

  @Test fun systemChangeReevaluatesOnlyRequestedFacts() {
    val config = normalize("""{"device":["dark","nextAlarm"]}""")
    fun read(dark: Boolean, alarm: Long?) =
      RegionInputSpec.project(config, null, null, now, utc) { if (it == "dark") dark else alarm ?: JSONObject.NULL }
    val first = read(false, null)
    now += 90_000
    assertEquals(first.fingerprint, read(false, null).fingerprint)
    assertNotEquals(first.fingerprint, read(true, null).fingerprint)
    val next = read(false, 100_000L)
    assertNotEquals(first.fingerprint, next.fingerprint)
    assertEquals(100_000L, next.data.getJSONObject("device").getLong("nextAlarm"))
    assertFalse(next.data.has("deviceErrors"))
  }

  @Test fun bluetoothSpeakerDoesNotImplyHeadphonesOrAudioPlayback() {
    fun audio(type: Int, bluetooth: Boolean) = RegionInputSpec.audioClass(setOf(type), bluetooth)
    assertFalse(audio(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, false))
    assertTrue(audio(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, true))
    assertTrue(audio(AudioDeviceInfo.TYPE_BLE_HEADSET, false))
    assertTrue(audio(AudioDeviceInfo.TYPE_BLE_HEADSET, true))
    assertTrue(audio(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, false))
    assertFalse(audio(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, true))
    assertFalse(audio(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, false))
    assertFalse(audio(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, true))
  }

  @Test fun actionsDoNotAcceptAnIntentOrTopicOrShellCommand() {
    val launch = normalize("""{"actions":{"tap":{"type":"launch","key":"com.android.settings/.Settings"}}}""")
    assertEquals("launch", launch.getJSONObject("actions").getJSONObject("tap").getString("type"))
    refuse("INVALID_ACTION_TYPE", """{"actions":{"tap":{"type":"exec"}}}""")
    refuse("UNKNOWN_INPUT_FIELD", """{"actions":{"tap":{"type":"launch","key":"a/.A","extras":{}}}}""")
    refuse("INVALID_APP_KEY", """{"actions":{"tap":{"type":"launch","key":"intent://example"}}}""")
    refuse("UNKNOWN_INPUT_FIELD", """{"actions":{"tap":{"type":"publish","topic":"island","value":1}}}""")
    refuse("INVALID_PUBLICATION", """{"actions":{"tap":{"type":"publish","value":null}}}""")
    refuse("INVALID_PUBLICATION_TTL", """{"actions":{"tap":{"type":"publish","value":1,"ttlMs":-1}}}""")
    refuse("INVALID_PUBLICATION_TTL", """{"actions":{"tap":{"type":"publish","value":1,"ttlMs":0.1}}}""")
    refuse("PUBLICATION_TOO_LARGE", """{"actions":{"tap":{"type":"publish","value":"${"水".repeat(512)}"}}}""")
  }

  @Test fun publicationIsRoutedByTheHostAndPreservesJsonType() {
    val action = normalize("""{"actions":{"tap":{"type":"publish","value":"true"}}}""")
      .getJSONObject("actions").getJSONObject("tap")
    val receipt = RegionInputSpec.publish("cap.private", action, bus::set) { topic ->
      bus.snapshot().getJSONObject("topics").optJSONObject(topic)
    }
    assertTrue(receipt.getBoolean("ok"))
    assertEquals("region.cap.private", receipt.getString("topic"))
    val x = bus.snapshot().getJSONObject("topics").getJSONObject("region.cap.private")
    assertEquals("true", x.get("value"))
    assertEquals(60_000L, x.getLong("ttlMs"))
    for (owner in listOf("feed","home","feed.end","chat")) assertEquals("region.$owner", RegionInputSpec.outputTopic(owner))
    for (owner in listOf("", "cap.", "cap.a.b", "../feed", "cap.island/another", "cap." + "x".repeat(49))) {
      assertThrows(IllegalArgumentException::class.java) { RegionInputSpec.outputTopic(owner) }
    }
  }

  @Test fun aMissingOrSupersededWriteIsNotReportedAsDeliveredOrRetried() {
    val action = JSONObject("""{"type":"publish","value":1,"ttlMs":200}""")
    var count = 0
    val failed = RegionInputSpec.publish("home", action, { _,_,_ -> count++; "TOO_MANY_TOPICS" }) { error("no write") }
    assertFalse(failed.getBoolean("ok"))
    assertEquals(1, count)
    assertEquals("TOO_MANY_TOPICS", failed.getString("code"))
    val replaced = RegionInputSpec.publish("home", action, bus::set) {
      JSONObject("""{"source":"broker","value":1,"ttlMs":200}""")
    }
    assertFalse(replaced.getBoolean("ok"))
    assertEquals("PUBLICATION_NOT_CURRENT", replaced.getString("code"))
  }
}
