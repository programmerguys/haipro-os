package org.agentos.agent.bridge.liveshell.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDataBusTest {
  private var now = 1_000L
  private val bus = LiveDataBus { now }

  private fun brokerDoc(seq: Long, boot: String = "b1", topics: String) =
    """{"schema":"haipro.live-data/1","seq":$seq,"boot":"$boot","topics":$topics}"""

  private fun topics(): JSONObject = bus.snapshot().getJSONObject("topics")

  @Test fun brokerSnapshotsOnlyMoveForwardWithinOneBoot() {
    assertTrue(bus.offerBroker(brokerDoc(2, topics = """{"trip.flight":{"value":{"gate":"112"},"at":900}}""")))
    assertFalse("an older seq is ignored", bus.offerBroker(brokerDoc(1, topics = """{"trip.flight":{"value":{"gate":"9"},"at":950}}""")))
    assertEquals("112", topics().getJSONObject("trip.flight").getJSONObject("value").getString("gate"))
    assertTrue("a restarted broker re-aligns", bus.offerBroker(brokerDoc(0, boot = "b2", topics = """{"focus":{"value":true,"at":990}}""")))
    assertFalse(topics().has("trip.flight"))
    assertTrue(topics().getJSONObject("focus").getBoolean("value"))
  }

  @Test fun malformedInputIsDroppedNotThrown() {
    assertFalse(bus.offerBroker(null))
    assertFalse(bus.offerBroker("{not json"))
    assertFalse(bus.offerBroker("""{"schema":"other/1","seq":1,"topics":{}}"""))
    assertTrue(bus.offerBroker(brokerDoc(1, topics = """{"Bad Topic":{"value":1},"ok":{"value":1,"at":1},"nul":{"value":null}}""")))
    assertEquals(setOf("ok"), topics().keys().asSequence().toSet())
  }

  @Test fun inAppWritesValidateAndTheLaterWriterWins() {
    assertEquals("BAD_TOPIC", bus.set("Has Space", "1"))
    assertEquals("BAD_VALUE", bus.set("x", "{oops"))
    assertEquals("VALUE_TOO_LARGE", bus.set("x", "\"" + "a".repeat(LiveDataBus.MAX_VALUE_CHARS) + "\""))
    bus.offerBroker(brokerDoc(1, topics = """{"weather":{"value":"23°","at":500}}"""))
    now = 2_000
    assertNull(bus.set("weather", "\"25°\""))
    assertEquals("25°", topics().getJSONObject("weather").getString("value"))
    assertEquals("app", topics().getJSONObject("weather").getString("source"))
    assertNull("null clears the local value", bus.set("weather", "null"))
    assertEquals("23°", topics().getJSONObject("weather").getString("value"))
  }

  @Test fun expiredTopicsLeaveTheView() {
    assertNull(bus.set("countdown", "{\"target\":5000}", ttlMs = 500))
    assertTrue(topics().has("countdown"))
    now += 501
    assertFalse(topics().has("countdown"))
  }

  @Test fun localTopicsSurviveARestart() {
    bus.set("focus", "{\"on\":true}")
    val again = LiveDataBus { now }
    again.restoreLocal(bus.localJson())
    assertTrue(again.snapshot().getJSONObject("topics").getJSONObject("focus").getJSONObject("value").getBoolean("on"))
  }

  @Test fun theTopicCountIsBounded() {
    for (i in 0 until LiveDataBus.MAX_TOPICS) assertNull(bus.set("t$i", "$i"))
    assertEquals("TOO_MANY_TOPICS", bus.set("one-more", "1"))
    assertNull("an existing topic can still be rewritten", bus.set("t0", "9"))
  }

  @Test fun fullBrokerSnapshotCannotBeTruncatedOrShadowedByLocalData() {
    for (i in 0 until LiveDataBus.MAX_TOPICS) assertNull(bus.set("l$i", "$i"))
    val document = JSONObject()
    for (i in 0 until 62) document.put("b$i", JSONObject().put("value", i))
    val entry = JSONObject().put("value", JSONObject()).put("at", now)
    val scene = JSONObject().put("scene", "focus").put("title", "Demo").put("hash", "893891a7540bc630")
    document.put("morph.scene", JSONObject().put("value", scene).put("at", now)).put("morph.context", entry)
    assertTrue(bus.offerBroker(brokerDoc(1, topics = document.toString())))
    assertEquals(64, topics().length())
    assertEquals("SCENE_TOPIC_MANAGED", bus.set("morph.scene", "{}"))
    assertTrue(topics().has("morph.scene") && topics().has("morph.context"))
    assertEquals(64, JSONObject(bus.localJson()).getJSONObject("topics").length())
    assertTrue(bus.offerBroker(brokerDoc(2, topics = "{}")))
    assertEquals(64, topics().length())
    assertTrue(topics().has("l0"))
    assertFalse(topics().has("morph.scene"))
  }

  @Test fun previewCannotOverwriteOrResurrectAfterBrokerScene() {
    val demo = mapOf("morph.scene" to JSONObject(), "morph.context" to JSONObject())
    assertNull(bus.preview(demo, 1000))
    assertFalse(bus.localJson().contains("morph."))
    assertEquals("livelab", topics().getJSONObject("morph.scene").getString("source"))
    val valid = """{"morph.scene":{"value":{"scene":"focus","title":"Demo","hash":"893891a7540bc630"},"at":1000},"morph.context":{"value":{},"at":1000}}"""
    assertTrue(bus.offerBroker(brokerDoc(1, topics = valid)))
    assertEquals("TOPIC_IN_USE", bus.preview(demo, 1000))
    assertEquals("broker", topics().getJSONObject("morph.scene").getString("source"))
    assertTrue(bus.offerBroker(brokerDoc(2, topics = "{}")))
    assertEquals(0, topics().length())
  }

  @Test fun expiredLocalDataFreesCapacity() {
    for (i in 0 until LiveDataBus.MAX_TOPICS) assertNull(bus.set("k$i", "$i", 1))
    now += 2
    assertNull(bus.set("next", "1"))
    assertEquals(1, topics().length())
  }

  @Test fun legacyTwoWriteDeliveryKeepsOtherTopicsAndMatchesTheOriginalDigest() {
    val a = """{"value":{"scene":"flight","title":"Demo","hash":"0d8296c0f38cbcb9"},"at":1000,"ttlMs":50}"""
    val incomplete = """{"x":{"value":1},"morph.scene":$a}"""
    val good = """{"x":{"value":2},"morph.scene":$a,"morph.context":{"value":{"gate":"112","from":"HND"},"at":1012,"ttlMs":50}}"""
    assertTrue(bus.offerBroker(brokerDoc(1, topics = incomplete)))
    assertEquals(setOf("x"), topics().keys().asSequence().toSet())
    assertTrue(bus.offerBroker(brokerDoc(2, topics = good.replace("112", "999"))))
    assertEquals(setOf("x"), topics().keys().asSequence().toSet())
    assertTrue(bus.offerBroker(brokerDoc(3, topics = good)))
    assertEquals(3, topics().length())
    now = 1051
    assertEquals(setOf("x"), topics().keys().asSequence().toSet())
  }

  @Test fun taggedTransactionsAreNeverAcceptedAsLegacyPairs() {
    val pair = """{"morph.scene":{"sceneId":"s","generation":4,"at":1,"value":{"sceneId":"s","generation":4}},
      "morph.context":{"sceneId":"s","generation":4,"at":1,"value":{}}}"""
    fun versioned(seq: Long, topics: String): String = JSONObject(brokerDoc(seq, topics = topics))
      .put("morph", JSONObject().put("op", "show").put("sceneId", "s").put("generation", 4)).toString()
    assertTrue(bus.offerBroker(versioned(4, pair)))
    val wrong = JSONObject(pair)
    wrong.getJSONObject("morph.context").put("generation", 3)
    assertFalse(bus.offerBroker(versioned(5, wrong.toString())))
    wrong.remove("morph.context")
    assertFalse(bus.offerBroker(versioned(5, wrong.toString())))
    assertFalse(bus.offerBroker(versioned(5, "{}")))
    assertFalse(bus.offerBroker(brokerDoc(5, topics = pair)))
    assertEquals(2, topics().length())
  }
}
