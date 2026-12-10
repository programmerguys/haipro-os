// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import java.io.File
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.core.FusionTokens
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notch's island payloads equal the goldens in spec/fusion/fixtures/island/ (which
 * system/assistant/test-fusion-island-payload-host.sh feeds to SystemUI's real validator). Set FUSION_ISLAND_WRITE=1
 * to rewrite the goldens' `payload` after a deliberate change, then review the diff.
 */
class FusionIslandPayloadTest {
  private val dir = File(NotchFixtures.repo(), "spec/fusion/fixtures/island")

  private fun keys(o: JSONObject): Set<String> = o.keys().asSequence().toSet()

  /** Deep JSON equality (Android's org.json has no `similar`); numbers compare by value. */
  private fun same(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> keys(a) == keys(b) && keys(a).all { same(a.opt(it), b.opt(it)) }
    a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.opt(it), b.opt(it)) }
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    else -> a == b
  }

  private fun fixtures(): List<File> = dir.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }

  private fun build(fixture: JSONObject): Pair<JSONObject, FusionSnapshot.Task> {
    val c = fixture.getJSONObject("copy")
    val copy = FusionIslandPayloads.Copy(c.getString("needs"), c.getString("done"), c.getString("failed"), c.getString("view"),
      c.getString("viewFull"), c.getString("taku"))
    val snapshot = JSONObject().put("schema", FusionSnapshot.SCHEMA).put("seq", 1).put("at", 1).put("boot", "b")
      .put("tasks", JSONArray().put(fixture.getJSONObject("task")))
    val task = requireNotNull(FusionSnapshot.parse(snapshot.toString())?.tasks?.single()) { "fixture task does not parse" }
    val payload = when (fixture.getString("kind")) {
      "needs" -> FusionIslandPayloads.needs(task, copy)
      "capsule" -> FusionIslandPayloads.reply(task, copy, capsule = true)
      "card" -> FusionIslandPayloads.reply(task, copy, capsule = false)
      else -> error("unknown kind")
    }
    return payload to task
  }

  @Test fun payloadsEqualTheGoldens() {
    val files = fixtures()
    assertTrue("at least six goldens", files.size >= 6)
    for (file in files) {
      val fixture = JSONObject(file.readText())
      val (payload, _) = build(fixture)
      if (System.getenv("FUSION_ISLAND_WRITE") == "1") {
        fixture.put("payload", payload)
        file.writeText(fixture.toString(2) + "\n")
        continue
      }
      val golden = fixture.optJSONObject("payload") ?: error("${file.name} has no payload: run with FUSION_ISLAND_WRITE=1")
      assertTrue("${file.name}\nexpected ${golden.toString(2)}\nactual   ${payload.toString(2)}", same(golden, payload))
    }
  }

  @Test fun onlyFieldsTheShippedValidatorKnows() {
    for (file in fixtures()) {
      val (payload, _) = build(JSONObject(file.readText()))
      assertTrue(keys(payload).all { it in setOf("version", "compact", "expanded", "tap", "timeoutS") })
      assertTrue(keys(payload.getJSONObject("expanded")).all { it in setOf("template", "title", "body", "actions", "primaryAction", "tapAction", "assistant") })
      assertEquals("assistant", payload.getJSONObject("expanded").getString("template"))
      assertTrue(payload.toString().toByteArray(Charsets.UTF_8).size <= 8_192)
      payload.optJSONObject("compact")?.let { compact ->
        // Icon only: group A, never group B text (no words on the capsule).
        assertEquals(setOf("a"), keys(compact))
        assertEquals("icon", compact.getJSONObject("a").getString("type"))
      }
    }
  }

  @Test fun theNeedsCardSaysTheSourcesWordsVerbatim() {
    val fixture = JSONObject(File(dir, "needs-mac-approve.json").readText())
    val (payload, task) = build(fixture)
    assertEquals(task.needs!!.text, payload.getJSONObject("expanded").getString("body"))
    assertEquals("Mac mini · Claude · 等你", payload.getJSONObject("expanded").getString("title"))
    assertEquals(listOf("approve", "reject", "open"), payload.getJSONObject("expanded").getJSONArray("actions").let { a -> (0 until a.length()).map(a::getString) })
    assertEquals("open", payload.getJSONObject("expanded").getString("primaryAction"))
    assertEquals(mapOf("approve" to "批准", "reject" to "拒绝", "open" to "查看"),
      FusionIslandPayloads.labels(task, FusionIslandPayloads.Copy(view = "查看"), "needs"))
  }

  private fun strings(a: JSONArray): List<String> = (0 until a.length()).map(a::getString)

  /** Stock SystemUI's body tap / corner glyph / accessibility click runs `tapAction ?: primaryAction`: never an option. */
  @Test fun aTapOnANeedsCardNeverAnswers() {
    val needs = fixtures().map { JSONObject(it.readText()) }.filter { it.getString("kind") == "needs" }
    assertTrue("needs goldens", needs.size >= 3)
    for (fixture in needs) {
      val (payload, task) = build(fixture)
      val expanded = payload.getJSONObject("expanded")
      val tap = expanded.optString("tapAction").ifEmpty { expanded.optString("primaryAction") }
      val options = task.needs!!.options.map { it.id }.toSet()
      assertFalse("${fixture.optString("name")}: tap runs $tap", tap in options)
      assertEquals(FusionIslandPayloads.OPEN, expanded.getString("tapAction"))
      assertEquals(FusionIslandPayloads.OPEN, expanded.getString("primaryAction"))
      assertTrue(FusionIslandPayloads.OPEN in strings(expanded.getJSONArray("actions")))
      assertTrue(FusionIslandPayloads.OPEN in FusionIslandPayloads.labels(task, FusionIslandPayloads.Copy(), "needs"))
    }
    // The golden that used to approve on a tap: a proposal with no conversation.
    val (payload, _) = build(JSONObject(File(dir, "needs-proposal-no-thread.json").readText()))
    assertEquals("open", payload.getJSONObject("expanded").getString("tapAction"))
  }

  /** The stock card draws only `assistant.suggestions` as buttons: the reply's "view full reply", a view-only "view". */
  @Test fun everyCardHasItsButtons() {
    for (name in listOf("capsule-done.json", "capsule-failed.json", "card-long-reply.json", "needs-phone-view-only.json")) {
      val (payload, _) = build(JSONObject(File(dir, name).readText()))
      val suggestions = strings(payload.getJSONObject("expanded").getJSONObject("assistant").getJSONArray("suggestions"))
      assertEquals(name, listOf(FusionIslandPayloads.OPEN), suggestions)
    }
    val (approve, _) = build(JSONObject(File(dir, "needs-mac-approve.json").readText()))
    assertEquals(listOf("approve", "reject"), strings(approve.getJSONObject("expanded").getJSONObject("assistant").getJSONArray("suggestions")))
  }

  @Test fun aLongReplyIsCutTo1200CodePointsAndFitsSystemUi() {
    val (payload, _) = build(JSONObject(File(dir, "card-long-reply.json").readText()))
    val body = payload.getJSONObject("expanded").getString("body")
    assertTrue(body.codePointCount(0, body.length) <= 1_200)
    assertTrue(body.length <= 2_000)
    assertFalse(payload.has("compact"))
  }

  @Test fun lineMotionTimings() {
    val linear: (Float) -> Float = { it }
    val segment = 1f - FusionTokens.NotchGeometry.sweepFraction
    assertEquals(0f, NotchLineMotion.sweepLeft(0, linear), 1e-4f)
    assertEquals(segment, NotchLineMotion.sweepLeft(1_300, linear), 1e-4f)
    assertEquals(0f, NotchLineMotion.sweepLeft(2_600, linear), 1e-4f)
    assertEquals(segment / 2, NotchLineMotion.sweepLeft(650, linear), 1e-4f)
    val green = FusionTokens.LightArgb.green
    val brand = FusionTokens.NotchColorArgb.line
    assertEquals(green, NotchLineMotion.flashColor(green, brand, 0, reduced = false))
    assertEquals(green, NotchLineMotion.flashColor(green, brand, 549, reduced = false))
    // The cross to brand follows `ease` (FM-C1), not a straight line.
    assertEquals(NotchLineMotion.mix(green, brand, NotchLineMotion.ease(0.5f)), NotchLineMotion.flashColor(green, brand, 775, reduced = false))
    assertTrue(NotchLineMotion.ease(0.5f) > 0.6f)
    assertEquals(brand, NotchLineMotion.flashColor(green, brand, 1_000, reduced = false))
    // Reduced motion: the colour held 550 ms, then straight back.
    assertEquals(green, NotchLineMotion.flashColor(green, brand, 549, reduced = true))
    assertEquals(brand, NotchLineMotion.flashColor(green, brand, 550, reduced = true))
    assertEquals(0.5f, NotchLineMotion.fade(100, 200, appearing = true), 1e-4f)
    assertEquals(0.25f, NotchLineMotion.fade(150, 200, appearing = false), 1e-4f)
  }
}
