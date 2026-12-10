// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.fleet.FleetDigits
import org.agentos.agent.home.fusion.fleet.FleetIntents
import org.agentos.agent.home.fusion.fleet.FleetModel
import org.agentos.agent.home.fusion.fleet.FleetRemoteViews
import org.agentos.agent.home.fusion.fleet.FleetTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Fusion FM-6B: what the fleet widget draws (FleetModel from the feed's fleet section, the plan per widget size,
 * the "N 分钟前" buckets, the dot-matrix digits measured from reference frame e3) and the layout's fixed slots.
 * RemoteViews itself needs a device (FM-6B Pixel 9 round); everything it is built from is checked here.
 */
class FleetRemoteViewsTest {
  private fun node(id: String, label: String, running: Int, needs: Int = 0, online: Boolean = true, vararg agents: String) =
    JSONObject().put("id", id).put("label", label).put("online", online).put("agents", JSONArray(agents.toList()))
      .put("running", running).put("needs", needs)

  private fun phone(running: Int = 1) = node("phone", "Phone", running, 0, true, "Taku")

  /** Reference frame e3: Mac mini (Claude · Codex) 2, MacBook Air (Claude) 1, the phone 1, one waits, one just ended. */
  private val e3 = JSONObject().put("ready", true)
    .put("nodes", JSONArray().put(node("mac-mini", "Mac mini", 2, 1, true, "Claude", "Codex"))
      .put(node("macbook-air", "MacBook Air", 1, 0, true, "Claude")).put(phone()))
    .put("latest", JSONObject().put("title", "修好 PR #148 的 3 个测试").put("endedAt", 1_765_339_320_000L))

  @Test fun threeMachinesLikeFrameE3() {
    val model = FleetModel.parse(e3, null)!!
    assertEquals(listOf("mac-mini", "macbook-air", "phone"), model.rows.map { it.id })
    assertEquals(listOf("Claude", "Codex"), model.rows[0].agents)
    assertEquals(2, model.remotes)
    assertTrue(model.rows[2].phone)
    assertEquals(1, model.needs)
    assertEquals("修好 PR #148 的 3 个测试", model.latest!!.title)
    // Frame e3's card is 380 × 250 dp: head 44 + three rows of 50 + the last line 46 + padding 10.
    val plan = model.plan(380, 250)
    assertEquals(3, plan.rows.size)
    assertTrue(plan.showLatest)
    assertFalse(plan.compact)
  }

  @Test fun theDefaultSizeHoldsFrameE3AndASmallerOneSaysWhatItLeftOut() {
    val model = FleetModel.parse(e3, null)!!
    for ((w, h) in listOf(FOUR_BY_THREE, 380 to 278)) {
      val plan = model.plan(w, h)  // The default 4×3: three machines and the last line, like the frame.
      assertEquals(listOf("mac-mini", "macbook-air", "phone"), plan.rows.map { it.id })
      assertTrue(plan.showLatest)
      assertEquals(0, plan.hidden)
      assertEquals(false, FleetRemoteViews.chrome(model, plan)[FleetRemoteViews.Part.MORE])
    }
    val small = model.plan(FOUR_BY_TWO.first, FOUR_BY_TWO.second)  // 4×2 has room for two machines only.
    assertEquals(2, small.rows.size)
    assertEquals(1, small.hidden)
    assertFalse(small.showLatest)
    val shown = FleetRemoteViews.chrome(model, small)
    assertEquals("另 N 台 shows what did not fit", true, shown[FleetRemoteViews.Part.MORE])
    assertEquals(false, shown[FleetRemoteViews.Part.FOOT])
  }

  @Test fun everyOptionalPartIsSetBothWaysSoAReapplyNeverKeepsAStaleOne() {
    // RemoteViews.reapply keeps whatever a render does not touch: each part needs an answer on every render.
    val waits = FleetModel.parse(e3, 1)!!
    val before = FleetRemoteViews.chrome(waits, waits.plan(FOUR_BY_THREE.first, FOUR_BY_THREE.second))
    assertEquals(FleetRemoteViews.Part.entries.toSet(), before.keys)
    assertEquals(true, before[FleetRemoteViews.Part.NEEDS])
    assertEquals(true, before[FleetRemoteViews.Part.NEEDS_DOT])
    assertEquals(true, before[FleetRemoteViews.Part.FOOT])
    // The one ask was answered and the last line went away (a day old): both parts now say GONE.
    val answered = FleetModel.parse(JSONObject(e3.toString()).put("latest", JSONObject.NULL), 0)!!
    val after = FleetRemoteViews.chrome(answered, answered.plan(FOUR_BY_THREE.first, FOUR_BY_THREE.second))
    assertEquals(FleetRemoteViews.Part.entries.toSet(), after.keys)
    for (part in FleetRemoteViews.Part.entries) assertEquals("$part", false, after[part])
    // Shrunk below the last line: the foot goes too, though the model still has one.
    assertEquals(false, FleetRemoteViews.chrome(waits, waits.plan(FOUR_BY_TWO.first, FOUR_BY_TWO.second))[FleetRemoteViews.Part.FOOT])
  }

  @Test fun theHeaderCountsWhatTheBrokerCounts() {
    assertEquals(1, FleetModel.parse(e3, null)!!.needs)  // No task section: the machines' own count.
    assertEquals(3, FleetModel.parse(e3, 3)!!.needs)     // counts.needs (FM-1) also counts the phone's asks.
    assertEquals(0, FleetModel.parse(e3, 0)!!.needs)
  }

  @Test fun zeroAndOneMachine() {
    val alone = FleetModel.parse(JSONObject().put("ready", false).put("nodes", JSONArray().put(phone(0))).put("latest", JSONObject.NULL), null)!!
    assertEquals(0, alone.remotes)
    assertEquals(1, alone.rows.size)
    assertNull(alone.latest)
    assertEquals(0, alone.needs)
    assertFalse(alone.plan(380, 250).showLatest)
    val one = FleetModel.parse(JSONObject().put("ready", true).put("nodes", JSONArray().put(node("mac-mini", "Mac mini", 0)).put(phone(0))), null)!!
    assertEquals(1, one.remotes)
    assertTrue("no work: no number cell, only the dot and the name", one.rows.all { it.running == 0 })
  }

  @Test fun nothingInventedAndMalformedMachinesLeftOut() {
    assertNull(FleetModel.parse(null, 1))
    assertNull(FleetModel.parse(JSONObject().put("ready", true), null))
    val model = FleetModel.parse(JSONObject().put("ready", true).put("nodes", JSONArray()
      .put(node("mac-mini", "Mac mini", -1))
      .put(JSONObject().put("id", "air").put("label", "Air").put("online", true).put("agents", "Claude").put("running", 1).put("needs", 0))
      .put(JSONObject().put("label", "no id"))
      .put("not a node")
      .put(node("studio", "", 1, 0, false))
      .put(phone()).put(JSONObject().put("id", "x").put("future", 1).put("label", "X").put("online", true).put("agents", JSONArray())
        .put("running", 0).put("needs", 0))), null)!!
    assertEquals(listOf("studio", "phone", "x"), model.rows.map { it.id })
    assertEquals("studio", model.rows[0].label)  // An empty label shows the machine's ID.
    assertFalse(model.rows[0].online)
    assertTrue(model.ready)
  }

  @Test fun longMachineNamesAreClipped() {
    val name = "Mac Studio in the back office next to the printer"
    val model = FleetModel.parse(JSONObject().put("nodes", JSONArray().put(node("studio", name, 1, 0, true, "Claude")).put(phone())), null)!!
    val label = model.rows[0].label
    assertEquals(FleetModel.MAX_LABEL, label.codePointCount(0, label.length))
    assertTrue(label.endsWith("…") && name.startsWith(label.dropLast(1)))
    assertEquals("短名", FleetModel.clip("短名", 32))
    assertEquals("a b", FleetModel.clip("a \n b", 32))
  }

  @Test fun smallWidgetsKeepWhatMattersInItsOrder() {
    val nodes = JSONArray()
      .put(node("a", "A idle", 0)).put(node("b", "B running", 2)).put(node("c", "C offline", 0, 0, false))
      .put(node("d", "D waits", 1, 1)).put(phone(0))
    val model = FleetModel.parse(JSONObject().put("ready", true).put("nodes", nodes), null)!!
    // This Home's cells: (412 − 80) / 4 = 83 dp with 16 dp gaps (HomeWidgetHost), so 2×2 = 182 × 182,
    // 4×2 = 380 × 182, 4×3 = 380 × 281 (278 when the screen is a little narrower).
    val twoByTwo = model.plan(TWO_BY_TWO.first, TWO_BY_TWO.second)  // 182 − 54 = 128: two rows, no last line.
    assertEquals(listOf("b", "d"), twoByTwo.rows.map { it.id })
    assertEquals(3, twoByTwo.hidden)
    assertTrue(twoByTwo.compact)
    val fourByTwo = model.plan(FOUR_BY_TWO.first, FOUR_BY_TWO.second)
    assertEquals(listOf("b", "d"), fourByTwo.rows.map { it.id })
    assertEquals(3, fourByTwo.hidden)
    assertFalse(fourByTwo.compact)
    for ((w, h) in listOf(FOUR_BY_THREE, 380 to 278)) {
      val fourByThree = model.plan(w, h)  // 227 (224): four rows.
      // Waiting, running, then online (idle) machines are kept; the offline one gives way. Shown in config order.
      assertEquals(listOf("a", "b", "d", "phone"), fourByThree.rows.map { it.id })
      assertEquals(1, fourByThree.hidden)
    }
    assertEquals(listOf("a", "b", "c", "d", "phone"), model.plan(0, 0).rows.map { it.id })
    val many = JSONArray()
    for (i in 0 until 8) many.put(node("m$i", "M$i", if (i == 7) 1 else 0))
    val crowded = FleetModel.parse(JSONObject().put("nodes", many), null)!!.plan(380, 2000)
    assertEquals(FleetModel.MAX_SLOTS, crowded.rows.size)
    assertTrue("the running machine is kept even past the slots", crowded.rows.any { it.id == "m7" })
    assertEquals(2, crowded.hidden)
  }

  @Test fun relativeTimeAndWhenItNextChanges() {
    val end = 1_000_000_000L
    assertEquals(FleetTime.Ago.JustNow, FleetTime.ago(end + 59_000, end))
    assertEquals(FleetTime.Ago.Minutes(2), FleetTime.ago(end + 150_000, end))
    assertEquals(FleetTime.Ago.Hours(3), FleetTime.ago(end + 3 * 3_600_000L + 5, end))
    assertEquals(FleetTime.Ago.JustNow, FleetTime.ago(end - 5_000, end))  // A clock that is a little behind.
    assertEquals(30_000L, FleetTime.nextChange(end + 150_000, end))
    assertEquals(3_600_000L - 5, FleetTime.nextChange(end + 3_600_000L + 5, end))
    assertNull(FleetTime.nextChange(end + 24 * 3_600_000L, end))
  }

  @Test fun digitsAreTheFramesDotMatrix() {
    // Reference frame e3, the "2" and the "1" read dot by dot (light/e3.png at 2.625 px/dp, 6 px pitch).
    assertEquals(grid(".###.", "#...#", "....#", "..##.", ".#...", "#....", "#####"), FleetDigits.dots("2").toSet())
    assertEquals(grid("..#..", ".##..", "#.#..", "..#..", "..#..", "..#..", "#####"), FleetDigits.dots("1").toSet())
    assertEquals(27.7f, FleetDigits.widthDp("2"), 0.05f)  // Frame: the one-digit cell is 72 px = 27.4 dp.
    assertEquals(FleetDigits.widthDp("2") + 6 * FleetDigits.PITCH_DP, FleetDigits.widthDp("12"), 0.001f)
    assertTrue(FleetDigits.dots("12").all { (column, _) -> column % 6 != 5 })  // The sixth column is the gap.
    assertEquals("99+", FleetDigits.text(120))
    assertEquals("0", FleetDigits.text(-3))
    assertEquals(29f, FleetDigits.HEIGHT_DP, 0f)  // Padding 3 + the 24 dp line + 2.
    for (c in "0123456789+") assertTrue("glyph $c", FleetDigits.dots(c.toString()).isNotEmpty())
  }

  @Test fun theTapAsksForTheMinusOnePageWithTheStripOpen() {
    assertEquals(FusionSeams.HomeRequest.MinusOne(tab = null, expandStrip = true), FleetIntents.OPEN)
  }

  @Test fun theFixtureFleetSectionsParse() {
    val fixtures = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "spec/fusion/fixtures/feed") }.first { it.isDirectory }
    val full = FusionSnapshot.parse(File(fixtures, "valid-full.json").readText())!!
    val model = FleetModel.from(full)
    if (full.raw["fleet"] != null) assertTrue(model != null && model.rows.isNotEmpty())
  }

  @Test fun theLayoutHasSixFixedSlotsAndOnlyRemotableViews() {
    val res = generateSequence(File("").absoluteFile) { it.parentFile }
      .map { File(it, "src/main/res") }.firstOrNull { File(it, "layout/fusion_fleet_widget.xml").isFile }
      ?: generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "system/agent-app/modules/taku-home/android/src/main/res") }.first { it.isDirectory }
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
      .parse(File(res, "layout/fusion_fleet_widget.xml"))
    val all = doc.getElementsByTagName("*")
    val ids = ArrayList<String>()
    // RemoteViews inflates only these classes; a plain View breaks the whole widget ("Problem loading widget").
    val remotable = setOf("FrameLayout", "LinearLayout", "TextView", "ImageView")
    for (i in 0 until all.length) {
      val element = all.item(i) as Element
      assertTrue("${element.tagName} is not remotable", element.tagName in remotable)
      val id = element.getAttributeNS(ANDROID, "id")
      if (id.isNotEmpty()) ids += id.removePrefix("@+id/")
    }
    assertEquals("view IDs are unique", ids.size, ids.toSet().size)
    for (slot in 0 until FleetModel.MAX_SLOTS)
      for (part in listOf("", "_line", "_dot", "_name", "_meta", "_count", "_lcd", "_num", "_state"))
        assertTrue("fusion_fleet_row$slot$part", "fusion_fleet_row$slot$part" in ids)
    assertFalse("no seventh slot", "fusion_fleet_row${FleetModel.MAX_SLOTS}" in ids)
    assertTrue("另 N 台", "fusion_fleet_more" in ids)
    val byId = (0 until all.length).map { all.item(it) as Element }
      .associateBy { it.getAttributeNS(ANDROID, "id").removePrefix("@+id/") }
    for (slot in 0 until FleetModel.MAX_SLOTS) {
      // 在跑 sits on the digits' baseline (the board's align-items: baseline), not centred.
      val state = byId.getValue("fusion_fleet_row${slot}_state")
      assertEquals("bottom", state.getAttributeNS(ANDROID, "layout_gravity"))
      assertEquals("3dp", state.getAttributeNS(ANDROID, "layout_marginBottom"))
      // AOSP LinearLayout adds a bottom-gravity child's marginBottom twice when baseline-aligning; opt out.
      assertEquals("false", byId.getValue("fusion_fleet_row${slot}_count").getAttributeNS(ANDROID, "baselineAligned"))
      // Name and agents share one weighted 0 dp box, so the count group is measured first and never clipped.
      val box = byId.getValue("fusion_fleet_row${slot}_name").parentNode as Element
      assertTrue(box === byId.getValue("fusion_fleet_row${slot}_meta").parentNode)
      assertEquals("0dp", box.getAttributeNS(ANDROID, "layout_width"))
      assertEquals("1", box.getAttributeNS(ANDROID, "layout_weight"))
      assertTrue(box.parentNode === byId.getValue("fusion_fleet_row${slot}_count").parentNode)
      assertEquals("wrap_content", byId.getValue("fusion_fleet_row${slot}_count").getAttributeNS(ANDROID, "layout_width"))
    }
  }

  @Test fun theProviderDefaultsToFourByThree() {
    val res = generateSequence(File("").absoluteFile) { it.parentFile }
      .map { File(it, "src/main/res") }.firstOrNull { File(it, "xml/fusion_fleet_widget.xml").isFile }
      ?: generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "system/agent-app/modules/taku-home/android/src/main/res") }.first { it.isDirectory }
    val provider = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
      .parse(File(res, "xml/fusion_fleet_widget.xml")).documentElement
    assertEquals("4", provider.getAttributeNS(ANDROID, "targetCellWidth"))
    assertEquals("3", provider.getAttributeNS(ANDROID, "targetCellHeight"))
    assertEquals("250dp", provider.getAttributeNS(ANDROID, "minHeight"))
  }

  private companion object {
    const val ANDROID = "http://schemas.android.com/apk/res/android"
    val TWO_BY_TWO = 182 to 182
    val FOUR_BY_TWO = 380 to 182
    val FOUR_BY_THREE = 380 to 281
  }

  private fun grid(vararg rows: String): Set<Pair<Int, Int>> =
    rows.flatMapIndexed { row, line -> line.mapIndexedNotNull { column, c -> if (c == '#') Pair(column, row) else null } }.toSet()
}
