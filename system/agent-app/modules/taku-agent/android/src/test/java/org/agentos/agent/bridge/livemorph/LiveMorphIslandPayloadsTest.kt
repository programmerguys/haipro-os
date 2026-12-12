package org.agentos.agent.bridge.livemorph

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Proactive scene against the `taku.island.v2` rules SystemUI enforces (spec/taku-island-v2.schema.json): an
 * agent's context goes straight into the island, so no context — long, empty, hostile or stale — may produce a field
 * SystemUI rejects, and an unknown scene or oversized broadcast posts nothing.
 */
class LiveMorphIslandPayloadsTest {
  private val now = 1_800_000_000_000L
  private val top = setOf("version", "compact", "expanded", "tap", "cardPosition", "alert", "timeoutS", "staleAfterS")
  private val expandedKeys = setOf("template", "title", "body", "highlight", "actions", "tapAction", "accentColor")
  private val key = Regex("[a-z][a-z0-9_]{0,31}")
  private val color = Regex("#[0-9A-Fa-f]{6}")

  private fun morph(scene: String, context: JSONObject, title: String = "场景", until: Long = now + 3_600_000L) =
    LiveMorphIslandPayloads.parse(JSONObject().put("scene", scene).put("title", title).put("hash", "abc123").put("at", now)
      .put("until", until).put("context", context).toString(), now)!!

  private fun samples(): List<LiveMorphIslandPayloads.Morph> {
    val long = "很长的文字".repeat(600)
    return listOf(
      morph("flight", JSONObject().put("code", "NH968").put("from", "HND").put("to", "PVG").put("gate", "112").put("seat", "32A").put("boardsAt", now + 42 * 60_000L)),
      morph("flight", JSONObject().put("gate", "GATE-ABCDEFGHIJKLMNOP").put("boardsAt", now - 1)),
      morph("flight", JSONObject()),
      morph("focus", JSONObject().put("minutes", 25).put("endsAt", now + 25 * 60_000L).put("task", long)),
      morph("focus", JSONObject().put("minutes", 25)),
      morph("focus", JSONObject().put("minutes", -3).put("endsAt", "soon")),
      morph("morning", JSONObject().put("line", long), title = long),
      morph("evening", JSONObject()),
      morph("custom", JSONObject().put("line", "")),
    )
  }

  @Test fun everySceneStaysInsideThePublicProtocol() {
    for (m in samples()) for (alert in listOf(true, false)) {
      val payload = LiveMorphIslandPayloads.payload(m, now, alert)
      val name = "${m.scene}:${m.context}"
      assertTrue(name, payload.toString().toByteArray().size <= 8192)
      assertEquals(name, emptySet<String>(), payload.keySet() - top)
      assertEquals(2, payload.getInt("version"))
      assertTrue(payload.getInt("timeoutS") in 60..43_200)
      val expanded = payload.getJSONObject("expanded")
      assertEquals(name, emptySet<String>(), expanded.keySet() - expandedKeys)
      assertTrue(name, expanded.getString("template") in setOf("basic", "highlight"))
      assertTrue(name, expanded.getString("title").let { it.codePointCount(0, it.length) in 1..80 })
      assertTrue(name, expanded.getString("body").let { it.codePointCount(0, it.length) in 1..2000 })
      assertTrue(color.matches(expanded.getString("accentColor")))
      if (expanded.getString("template") == "highlight") {
        assertTrue(name, expanded.getJSONObject("highlight").getString("text").length in 1..12)
        assertTrue(expanded.getJSONObject("highlight").getString("label").length in 1..40)
      }
      val actions = (0 until expanded.getJSONArray("actions").length()).map { expanded.getJSONArray("actions").getString(it) } + expanded.getString("tapAction")
      for (action in actions) {
        assertTrue(key.matches(action))
        assertTrue("$name: $action in the actions Bundle", action in LiveMorphIslandPayloads.actions(m))
      }
      val compact = payload.getJSONObject("compact")
      for (slot in listOf("a", "b")) {
        val item = compact.getJSONObject(slot)
        assertTrue(item.getString("type") in setOf("icon", "text", "countdown"))
        item.optString("pic").ifEmpty { null }?.let { assertTrue(it in LiveMorphIslandPayloads.pics(m) && key.matches(it)) }
        if (item.getString("type") == "text") assertTrue(name, item.getString("text").codePointCount(0, item.getString("text").length) in 1..16)
        if (item.getString("type") == "countdown") assertTrue(name, item.getLong("endEpochMs") > now)
      }
    }
  }

  @Test fun theFlightCountsDownToBoardingAndTheFocusToItsEnd() {
    val flight = LiveMorphIslandPayloads.payload(samples()[0], now)
    assertEquals(now + 42 * 60_000L, flight.getJSONObject("compact").getJSONObject("b").getLong("endEpochMs"))
    assertEquals("112", flight.getJSONObject("expanded").getJSONObject("highlight").getString("text"))
    assertTrue(flight.getJSONObject("expanded").getString("body").contains("NH968 HND → PVG"))
    // Boarding already passed: the gate, not a countdown into the past.
    assertEquals("text", LiveMorphIslandPayloads.payload(samples()[1], now).getJSONObject("compact").getJSONObject("b").getString("type"))
    assertEquals(now + 25 * 60_000L, LiveMorphIslandPayloads.payload(samples()[3], now).getJSONObject("compact").getJSONObject("b").getLong("endEpochMs"))
    // minutes alone: counted from when the scene started.
    assertEquals(now + 25 * 60_000L, LiveMorphIslandPayloads.payload(samples()[4], now).getJSONObject("compact").getJSONObject("b").getLong("endEpochMs"))
    assertEquals("专注中", LiveMorphIslandPayloads.payload(samples()[5], now).getJSONObject("compact").getJSONObject("b").getString("text"))
  }

  @Test fun onlyKnownBoundedScenesAreShown() {
    assertNull(LiveMorphIslandPayloads.parse(null, now))
    assertNull(LiveMorphIslandPayloads.parse("not json", now))
    assertNull(LiveMorphIslandPayloads.parse("""{"scene":"party"}""", now))
    assertNull(LiveMorphIslandPayloads.parse("""{"scene":"focus","pad":"${"x".repeat(9000)}"}""", now))
    val bare = LiveMorphIslandPayloads.parse("""{"scene":"focus","hash":"../../x;rm"}""", now)
    assertNotNull(bare)
    assertEquals("专注模式", bare!!.title)
    assertEquals("xrm", bare.hash)
    assertEquals(now + LiveMorphIslandPayloads.DEFAULT_TIMEOUT_S * 1000L, bare.until)
    for (scene in LiveMorphIslandPayloads.SCENES) assertFalse(LiveMorphIslandPayloads.defaultTitle(scene).isBlank())
  }

  private fun JSONObject.keySet(): Set<String> = keys().asSequence().toSet()

  @Test fun delayedSignalsCannotReplaceOrClearANewerScene() {
    val stamp = JSONObject().put("sceneId", "s").put("generation", 5).put("op", "show")
    val scene = JSONObject(stamp.toString()).put("until", now + 1)
    val topics = JSONObject().put("morph.scene", JSONObject(stamp.toString()).put("value", scene))
      .put("morph.context", JSONObject(stamp.toString()).put("value", JSONObject()))
    val bus = JSONObject().put("schema", "haipro.live-data/1").put("topics", topics).put("morph", stamp)
    assertTrue(LiveMorphSignalGate.matches("show", stamp, bus, now))
    assertFalse(LiveMorphSignalGate.matches("show", stamp, bus, now + 1))
    assertFalse(LiveMorphSignalGate.matches("clear", stamp, bus, now))
    assertFalse(LiveMorphSignalGate.matches("clear", JSONObject(), bus, now))
    val tombstone = JSONObject().put("sceneId", "s").put("generation", 6).put("op", "clear")
    bus.put("morph", tombstone).put("topics", JSONObject())
    assertFalse(LiveMorphSignalGate.matches("show", stamp, bus, now))
    assertFalse(LiveMorphSignalGate.matches("clear", stamp, bus, now))
    assertTrue(LiveMorphSignalGate.matches("clear", tombstone, bus, now))
    assertNull(LiveMorphIslandPayloads.parse(JSONObject().put("scene", "flight").put("until", now - 1).toString(), now))
  }
}
