package org.agentos.agent.bridge.livelab

import org.agentos.agent.bridge.livemorph.LiveMorphIslandPayloads
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live Lab's one-tap Proactive demos (section ⑤) match the broker's `livemorph/trigger` contract and the island's. */
class LiveLabMorphTest {
  private val now = 1_800_000_000_000L
  private val scenes = setOf("flight", "focus", "morning", "evening", "custom")

  @Test fun theDemosAreValidLivemorphTriggers() {
    for (demo in listOf(LiveLabMorph.flight(now), LiveLabMorph.focus(now))) {
      val t = demo.trigger
      assertTrue(t.getString("scene") in scenes)
      assertTrue(t.getBoolean("island"))
      assertFalse("a demo never wakes the Agent", t.getBoolean("wakeAgent"))
      assertEquals("livelab", t.getString("origin"))
      assertTrue(t.getString("title").length in 1..80)
      assertTrue(t.getJSONObject("context").toString().length <= 4096)
      assertTrue(t.getLong("ttlMs") in 60_000L..7L * 24 * 3_600_000L)
      assertTrue(Regex("[a-z][a-z0-9_.-]{0,63}").matches(demo.dataTopic))
      assertEquals(demo.ttlMs, t.getLong("ttlMs"))
    }
    val flight = LiveLabMorph.flight(now)
    assertEquals("NH968", flight.data.getString("code"))
    assertEquals(now + 42 * 60_000L, flight.trigger.getJSONObject("context").getLong("boardsAt"))
    val focus = LiveLabMorph.focus(now)
    assertEquals(25, focus.data.getInt("minutes"))
    assertEquals(now + 25 * 60_000L, focus.data.getLong("endsAt"))
    // The trigger's context is a copy: the pushed data and the morph context never alias.
    flight.data.put("gate", "999")
    assertEquals("112", flight.trigger.getJSONObject("context").getString("gate"))
  }

  @Test fun thePhoneOnlyPathPlaysTheSameScene() {
    for (demo in listOf(LiveLabMorph.flight(now), LiveLabMorph.focus(now))) {
      val morph = LiveLabMorph.morph(demo, now)
      assertNotNull(morph)
      assertEquals(demo.trigger.getString("scene"), morph!!.scene)
      assertEquals(now + demo.ttlMs, morph.until)
      val payload = LiveMorphIslandPayloads.payload(morph, now)
      assertEquals("countdown", payload.getJSONObject("compact").getJSONObject("b").getString("type"))
      val topics = LiveLabMorph.localTopics(demo, now)
      assertEquals(listOf("morph.scene", "morph.context"), topics.keys.toList())
      assertEquals(demo.trigger.getString("scene"), topics.getValue("morph.scene").getString("scene"))
    }
    assertTrue(LiveLabMorph.CLEAR_TOPICS.containsAll(listOf("morph.scene", "morph.context", "trip.flight", "focus.session")))
    assertEquals(listOf("trip.flight", "focus.session"), LiveLabMorph.clearArgs().getJSONArray("topics").let { a -> (0 until a.length()).map { a.getString(it) } })
  }

  @Test fun brokerRefusalsAreNamed() {
    assertNull(LiveLabMorph.refusal(JSONObject().put("ok", true).put("result", JSONObject().put("ok", true).put("triggered", true))))
    assertNull(LiveLabMorph.refusal(JSONObject().put("ok", true)))
    assertEquals("PERMISSION_DENIED/TRUSTED_CALLER_ONLY",
      LiveLabMorph.refusal(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("reason", "TRUSTED_CALLER_ONLY")))
    assertEquals("no_provider", LiveLabMorph.refusal(JSONObject().put("ok", false).put("code", "no_provider")))
    assertEquals("LIVE_MORPH_BAD_SCENE", LiveLabMorph.refusal(JSONObject().put("ok", true).put("result", JSONObject().put("ok", false).put("code", "LIVE_MORPH_BAD_SCENE"))))
  }

  @Test fun theActiveSceneLineReadsTheMergedBus() {
    assertEquals("当前活跃场景：无", LiveLabMorph.describeScene(null, now))
    val snapshot = JSONObject().put("topics", JSONObject().put("morph.scene", JSONObject().put("source", "broker")
      .put("value", JSONObject().put("scene", "focus").put("title", "25 分钟深度专注").put("until", now + 10 * 60_000L))))
    assertEquals("当前活跃场景：focus · 25 分钟深度专注 · 剩 10 分钟（来源 broker）", LiveLabMorph.describeScene(snapshot, now))
  }
}
