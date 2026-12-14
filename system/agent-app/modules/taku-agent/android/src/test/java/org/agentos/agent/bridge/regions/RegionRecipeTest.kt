package org.agentos.agent.bridge.regions

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RegionRecipeTest {
  private val id = "cap.alpha_3"
  private fun initial() = JSONObject().put("source", "x => x.modules.graph(x)")
    .put("title", "Another tool").put("automatic", true)
    .put("modules", JSONObject().put("graph", "x => x.width").put("color", "x => 'red'"))
    .put("inputs", JSONObject().put("clock", "minute"))
    .put("background", JSONObject().put("minutes", 30))

  @Test fun arbitraryNamesAreNeverFilePaths() {
    for (reserved in listOf("home", "chat", "feed", "feed.end")) {
      assertTrue(RegionIdentity.valid(reserved))
      assertFalse(RegionIdentity.personal(reserved))
    }
    assertTrue(RegionIdentity.desktop(id))
    for (bad in listOf("", ".", "..", "cap.", "cap.1", "cap.abc/..", "cap.A", "cap.\n", "cap.a.b", "cap." + "a".repeat(49))) {
      assertFalse(RegionIdentity.valid(bad))
      assertThrows(IllegalArgumentException::class.java) { RegionRecipe.build(bad, initial()) }
    }
  }

  @Test fun patchTransfersOnlyOneFunctionAndRetainsSignedDependencies() {
    val before = RegionRecipe.build(id, initial())
    val patch = JSONObject().put("modules", JSONObject().put("color", "() => 'blue'"))
    val next = JSONObject(RegionRecipe.build(id, patch, before))
    for (key in listOf("source", "title", "automatic", "background", "inputs"))
      assertEquals(JSONObject(before).get(key).toString(), next.get(key).toString())
    val js = RegionRecipe.executable(next)
    assertTrue(js.contains("x => x.width"))
    assertTrue(js.contains("'blue'"))
    assertFalse(js.contains("'red'"))
    assertTrue(before.contains("'red'"))
    assertThrows(IllegalArgumentException::class.java) { RegionRecipe.build("cap.beta", patch, before) }
  }

  @Test fun canRemoveScheduleAndFunctionWithoutStateMigration() {
    val before = RegionRecipe.build(id, initial())
    val delta = JSONObject().put("modules", JSONObject().put("color", JSONObject.NULL))
      .put("inputs", JSONObject()).put("background", JSONObject()).put("automatic", false)
    val next = JSONObject(RegionRecipe.build(id, delta, before))
    assertFalse(next.has("background"))
    assertFalse(next.has("inputs"))
    assertFalse(next.has("automatic"))
    assertFalse(next.getJSONObject("modules").has("color"))
  }

  @Test fun onlyTrustedWindowsMayProject() {
    fun owns(target: String, single: Boolean, activity: String, focus: Boolean = true) =
      RegionExposure.direct(target, single, activity, true, true, focus, true)
    val home = "org.agentos.agent.home.HomeActivity"
    val chat = "org.agentos.agent.MainActivity"
    assertTrue(owns(id, true, home))
    assertTrue(owns(id, false, chat))
    assertFalse(owns(id, true, chat))
    assertFalse(owns(id, false, home))
    assertFalse(owns(id, true, home, false))
    assertFalse(owns("cap.a/b", false, chat))
  }

  @Test fun toolsAreOptInAndVersionedWithTheirExactModule() {
    val before = RegionRecipe.build(id, initial().put("tools", JSONObject().put("graph", "Compute graph")))
    val record = JSONObject(before)
    assertTrue(RegionRecipe.callable(record, "graph").contains("input.modules.graph("))
    assertThrows(IllegalArgumentException::class.java) { RegionRecipe.callable(record, "color") }
    assertThrows(IllegalArgumentException::class.java) {
      RegionRecipe.build(id, JSONObject().put("modules", JSONObject().put("graph", JSONObject.NULL)), before)
    }
    assertThrows(IllegalArgumentException::class.java) {
      RegionRecipe.build(id, JSONObject().put("tools", JSONObject().put("graph", "bad\nname")), before)
    }
    val after = RegionRecipe.build(id, JSONObject().put("tools", JSONObject()), before)
    assertThrows(IllegalArgumentException::class.java) { RegionRecipe.callable(JSONObject(after), "graph") }
    assertEquals("Compute graph", RegionSummary.read(id, before, null).tools["graph"])
  }

  @Test fun inputCannotForgeOrReplaceTheAppIdentity() {
    val app = JSONObject().put("uid", 10145).put("identity", "A")
    val other = JSONObject().put("uid", 10146).put("identity", "B")
    val payload = initial().put("publisher", other)
    assertFalse(JSONObject(RegionRecipe.build(id, payload)).has("publisher"))
    val prior = RegionRecipe.build(id, payload, publisher = app)
    val delta = JSONObject().put("title", "Changed").put("publisher", other)
    assertEquals("A", JSONObject(RegionRecipe.build(id, delta, prior)).getJSONObject("publisher").getString("identity"))
    assertThrows(IllegalArgumentException::class.java) { RegionRecipe.build(id, delta, prior, other) }
  }

  @Test fun eligibilityHasABoundedLifetime() {
    fun eligible(priority: Int, until: Long) =
      RegionAttention.parse(JSONObject().put("priority", priority).put("until", until), 1000)
    assertNull(eligible(0, 1500))
    assertNull(eligible(101, 1500))
    assertNull(eligible(50, 1000))
    assertNull(eligible(50, Long.MAX_VALUE))
    assertEquals(RegionAttention(25, 1500), eligible(25, 1500))
  }
}
