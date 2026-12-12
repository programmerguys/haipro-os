package org.agentos.agent.bridge.livelab

import java.io.File
import org.agentos.agent.bridge.livelab.LiveLabIslandPayloads.Scene
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Live Lab scene against the `taku.island.v2` rules SystemUI enforces (system/island IslandPayload.java,
 * docs/dynamic-island-developer.md §5): an unknown field, a reserved template or a missing picture/action key would
 * make SystemUI drop the whole activity and the bench would test nothing. The payloads are also written to
 * build/livelab-island-payloads/ so they can be fed to the real validator.
 */
class LiveLabIslandPayloadsTest {
  private val now = 1_800_000_000_000L
  private val top = setOf("version", "compact", "expanded", "tap", "cardPosition", "alert", "timeoutS", "staleAfterS")
  private val expandedKeys = setOf("template", "title", "body", "pic", "steps", "progress", "highlight", "actions",
    "primaryAction", "tapAction", "backgroundColor", "accentColor")
  private val key = Regex("[a-z][a-z0-9_]{0,31}")

  private fun states(): List<LiveLabIslandPayloads.State> = Scene.values().map { scene ->
    LiveLabIslandPayloads.initial(Scene.TASK, now).copy(scene = scene)
  } + LiveLabIslandPayloads.initial(Scene.FLIGHT, now).advanced()

  @Test fun everySceneStaysInsideThePublicProtocol() {
    val out = File("build/livelab-island-payloads").apply { mkdirs() }
    for (state in states()) for (alert in listOf(true, false)) {
      val payload = LiveLabIslandPayloads.payload(state, alert)
      val name = "${state.scene}-${state.gate}-$alert"
      File(out, "$name.json").writeText(payload.toString())
      assertTrue(name, payload.toString().toByteArray().size <= 8192)
      assertEquals(name, emptySet<String>(), payload.keySet() - top)
      assertEquals(2, payload.getInt("version"))
      assertTrue(payload.getInt("timeoutS") in 1..43_200)
      val expanded = payload.getJSONObject("expanded")
      assertEquals(name, emptySet<String>(), expanded.keySet() - expandedKeys)
      val template = expanded.getString("template")
      assertTrue("$name: public templates only", template in setOf("basic", "progress", "highlight"))
      assertTrue(expanded.getString("title").codePointCount(0, expanded.getString("title").length) in 1..80)
      if (template == "progress") assertTrue(expanded.has("progress"))
      assertEquals(name, template == "highlight", expanded.has("highlight"))
      if (template == "highlight") assertTrue(expanded.getJSONObject("highlight").getString("text").length in 1..12)
      // Every referenced action and picture key is one Live Lab puts in its Bundles.
      val actions = (0 until expanded.getJSONArray("actions").length()).map { expanded.getJSONArray("actions").getString(it) }
      val bundleActions = LiveLabIslandPayloads.actions(state.scene)
      for (action in actions + listOfNotNull(expanded.optString("tapAction").ifEmpty { null }, expanded.optString("primaryAction").ifEmpty { null })) {
        assertTrue("$name: $action", key.matches(action))
        assertTrue("$name: $action is in the actions Bundle", action in bundleActions)
      }
      if (expanded.has("primaryAction")) assertTrue(expanded.getString("primaryAction") in actions)
      val compact = payload.getJSONObject("compact")
      for (slot in listOf("a", "b")) {
        val item = compact.optJSONObject(slot) ?: continue
        assertFalse("$name: no Agent-only animation", item.optString("type") == "animation")
        item.optString("pic").ifEmpty { null }?.let { assertTrue("$name: $it", it in LiveLabIslandPayloads.pics(state.scene)) }
        if (item.optString("type") == "text") assertTrue(item.getString("text").length in 1..16)
      }
      assertEquals(alert, payload.getBoolean("alert"))
    }
  }

  @Test fun updatesMoveTheSameActivity() {
    val task = LiveLabIslandPayloads.initial(Scene.TASK, now)
    assertEquals(0.5, task.advanced().progress, 1e-9)
    assertEquals(0.25, task.copy(progress = 1.0).advanced().progress, 1e-9)
    val flight = LiveLabIslandPayloads.initial(Scene.FLIGHT, now)
    assertNotEquals(flight.gate, flight.advanced().gate)
    assertEquals(flight.boardsAt, flight.advanced().boardsAt)
    assertEquals(now + 42 * 60_000L, flight.boardsAt)
    // The countdown and timer come from the state, never "now": SystemUI ticks them, Live Lab never reposts per second.
    assertEquals(flight.boardsAt, LiveLabIslandPayloads.payload(flight, false).getJSONObject("compact").getJSONObject("b").getLong("endEpochMs"))
    assertEquals(now, LiveLabIslandPayloads.payload(task, false).getJSONObject("compact").getJSONObject("b").getLong("startEpochMs"))
    assertEquals(Scene.TASK, task.copy(scene = Scene.DONE).advanced().scene)
  }

  @Test fun accentColoursReadOnTheDefaultCard() {
    for (state in states()) {
      val accent = LiveLabIslandPayloads.payload(state, false).getJSONObject("expanded").getString("accentColor")
      assertTrue("$accent vs #121212", contrast(accent, "#121212") >= 4.5)
    }
  }

  private fun contrast(a: String, b: String): Double {
    fun lum(hex: String): Double {
      val c = (1..5 step 2).map { hex.substring(it, it + 2).toInt(16) / 255.0 }
        .map { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
      return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
    }
    val (hi, lo) = listOf(lum(a), lum(b)).sortedDescending()
    return (hi + 0.05) / (lo + 0.05)
  }

  private fun JSONObject.keySet(): Set<String> = keys().asSequence().toSet()
}
