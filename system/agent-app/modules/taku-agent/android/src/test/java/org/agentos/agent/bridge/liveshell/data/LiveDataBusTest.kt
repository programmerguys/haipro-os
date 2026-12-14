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

  @Test fun coldMirrorCannotOvertakeANewerWriterWithTheSameOldFact() {
    var writes = 0
    val original = """{"rows":[{"a":1,"b":"x"}],"more":false}"""
    val reordered = """{"more":false,"rows":[{"b":"x","a":1}]}"""
    assertNull(bus.mirror("list",original) { writes++ })
    val bytes = bus.localJson()
    now = 3_000
    val cold = LiveDataBus { now }
    cold.restoreLocal(bytes)
    cold.offerBroker(brokerDoc(1,topics = """{"list":{"at":2000,"value":42}}"""))
    val before = cold.captureResolution().first
    var invalidations = 0
    cold.listenResolutionInputs { invalidations++ }
    assertNull(cold.mirror("list",reordered) { writes++ })
    assertEquals(1,writes)
    assertEquals(0,invalidations)
    assertEquals(before,cold.captureResolution().first)
    assertEquals(bytes,cold.localJson())
    assertEquals(42,cold.snapshot().getJSONObject("topics").getJSONObject("list").getInt("value"))
    assertNull(cold.mirror("list",reordered.replace("false","true")) { writes++ })
    assertEquals(2,writes)
    assertEquals(1,invalidations)
    assertEquals("app",cold.snapshot().getJSONObject("topics").getJSONObject("list").getString("source"))
  }

  @Test fun ordinaryHeartbeatAndChangingExpiryRemainWrites() {
    var writes = 0
    assertNull(bus.set("x","42",30))
    now += 4
    assertNull(bus.mirror("x","42") { writes++ })
    assertEquals(1,writes)
    assertEquals(0,topics().getJSONObject("x").getLong("ttlMs"))
    now += 40
    assertNull(bus.set("x","42"))
    assertEquals(now,topics().getJSONObject("x").getLong("at"))
  }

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
}
