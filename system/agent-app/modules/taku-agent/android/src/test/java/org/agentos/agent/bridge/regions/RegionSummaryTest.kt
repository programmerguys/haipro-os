package org.agentos.agent.bridge.regions

import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RegionSummaryTest {
  private fun unit(target: String = "home", title: String? = null, src: String = "() => {throw Error('never execute')}") =
    JSONObject().put("abi", 1).put("target", target).put("source", src).put("title", title).toString()

  private fun scene(first: String, secret: Boolean = false) = RegionScene.parse(
    JSONObject().put("height", 80).put("nodes", JSONArray()
      .put(JSONObject().put("id", "a").put("kind", "text").put("y", 24).put("text", first).put("sensitive", secret))
      .put(JSONObject().put("id", "b").put("kind", "text").put("y", 58).put("text", "Secondary private reference"))),
    350f,
  )

  @Test fun catalogReadsOnlyTheSignedNameAndTarget() {
    val program = unit(title = "  Shuttle  ")
    val entry = RegionSummary.read("home", program, null)
    assertEquals("Shuttle", entry.title)
    assertTrue(entry.installed)
    assertEquals(sha256Hex(program.toByteArray()), entry.revision)
    assertEquals(setOf("target", "revision", "installed", "title"), entry.json().keys().asSequence().toSet())
    assertFalse(RegionSummary.read("feed", program, null).installed)
    assertFalse(RegionSummary.read("home", null, null).installed)
    val tombstone = unit(src = "")
    assertFalse(RegionSummary.read("home", tombstone, entry.json()).installed)
    assertEquals(sha256Hex(tombstone.toByteArray()), RegionSummary.read("home", tombstone, null).revision)
  }

  @Test fun aLabelSurvivesARestartOnlyForTheSameRevision() {
    val unit = unit(target = "feed")
    val revision = sha256Hex(unit.toByteArray())
    val entry = RegionSummary.rendered("feed", revision, unit, scene("已留记录"), null)
    assertEquals("已留记录", entry.title)
    assertEquals(entry, RegionSummary.read("feed", unit, entry.json()))
    assertEquals(entry, RegionSummary.rendered("feed", revision, unit, scene("4 : 7"), entry))
    assertNull(RegionSummary.read("feed", unit("feed", src = "()=>{}"), entry.json()).title)
    assertNull(RegionSummary.rendered("feed", revision, unit, scene("private", true), entry).title)
    assertNull(RegionSummary.rendered("feed", revision, unit, scene("private", true), null).title)
  }

  @Test fun publicTitlesRejectControlCharactersAndExcessiveLength() {
    for (name in listOf(" ", "\u202eBad", "a\nb", "a".repeat(65), 42)) {
      assertThrows(IllegalArgumentException::class.java) { RegionSummary.titleArgument(JSONObject().put("title", name)) }
    }
    assertNull(RegionSummary.titleArgument(JSONObject()))
    assertEquals("每周", RegionSummary.titleArgument(JSONObject().put("title", " 每周  ")))
  }

  @Test fun directViewsNeedTheRightActivityItsOwnWindowAndAllLifecycleSignals() {
    val home = "org.agentos.agent.home.HomeActivity"
    val chat = "org.agentos.agent.MainActivity"
    for (target in listOf("feed", "feed.end", "home")) {
      repeat(16) { flags ->
        assertEquals(flags == 15, RegionExposure.direct(target, true, home, flags and 1 != 0,
          flags and 2 != 0, flags and 4 != 0, flags and 8 != 0))
      }
      assertFalse(RegionExposure.direct(target, true, chat, true, true, true, true))
      assertFalse(RegionExposure.direct(target, false, home, true, true, true, true))
    }
    assertFalse(RegionExposure.direct("chat", true, home, true, true, true, true))
    assertFalse(RegionExposure.direct("home", false, chat, true, true, true, true))
    assertTrue(RegionExposure.direct("chat", false, chat, true, true, true, true))
  }
}
