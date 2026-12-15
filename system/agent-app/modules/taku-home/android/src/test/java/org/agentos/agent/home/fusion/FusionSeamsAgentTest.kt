// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The seams several parts share: per-part Agent ports, the target wire format, the Home request (open the Agent). */
class FusionSeamsAgentTest {
  @After fun tearDown() { FusionSeams.resetForTest(); FusionHost.resetForTest() }

  private class Port(val name: String) : FusionSeams.AgentPort {
    val acts = mutableListOf<JSONObject>()
    override fun state(): JSONObject = JSONObject().put("from", name)
    override fun act(args: JSONObject): JSONObject { acts += args; return JSONObject().put("by", name) }
  }

  private fun refused(code: String, block: () -> Unit) {
    try { block(); fail("expected $code") } catch (e: AssistantException) { assertEquals(code, e.code) }
  }

  @Test fun everyPartKeepsItsOwnPortAndStateMergesThem() {
    refused("UNAVAILABLE") { FusionSeams.agentState() }
    refused("UNAVAILABLE") { FusionSeams.agentAct(JSONObject().put("part", "notch")) }
    val notch = Port("notch"); val wheel = Port("wheel")
    FusionSeams.installAgent("notch", notch)
    FusionSeams.installAgent("wheel", wheel) // a later part does not replace an earlier one
    val state = FusionSeams.agentState()
    assertEquals(setOf("notch", "wheel"), state.keys().asSequence().toSet())
    assertEquals("notch", state.getJSONObject("notch").getString("from"))
    assertEquals("wheel", state.getJSONObject("wheel").getString("from"))

    assertEquals("wheel", FusionSeams.agentAct(JSONObject().put("part", "wheel").put("op", "x")).getString("by"))
    assertEquals(1, wheel.acts.size); assertEquals(0, notch.acts.size)
    refused("INVALID_ARGUMENT") { FusionSeams.agentAct(JSONObject().put("op", "x")) }
    refused("UNAVAILABLE") { FusionSeams.agentAct(JSONObject().put("part", "fleet")) }

    try { FusionSeams.installAgent("Notch Part", notch); fail("bad part name") } catch (_: IllegalArgumentException) {}
  }

  @Test fun targetsRoundTripThroughTheirJson() {
    val targets = listOf(
      FusionTarget.Screen("Chrome", "Title", 1200, true),
      FusionTarget.Field("飞书", "com.ss.android.lark", "群聊", "消息", true),
      FusionTarget.Selection("微信", "一段选中的文字", readOnly = true),
      FusionTarget.Share("link", "t", "s", 1),
    )
    for (target in targets) {
      assertEquals(target, FusionTarget.fromJson(target.toJson()))
      assertEquals(target, FusionTarget.fromText(target.toJson().toString()))
    }
    // A newer writer's extra key is ignored; a missing or mistyped one, or an unknown type, is no target.
    assertEquals(targets[2], FusionTarget.fromJson(targets[2].toJson().put("lang", "zh")))
    assertNull(FusionTarget.fromJson(targets[2].toJson().apply { remove("readOnly") }))
    assertNull(FusionTarget.fromJson(targets[0].toJson().put("chars", "12")))
    assertNull(FusionTarget.fromJson(targets[0].toJson().put("chars", -1)))
    assertNull(FusionTarget.fromJson(JSONObject().put("type", "poster")))
    for (bad in listOf(null, "", "{", "[]", "x".repeat(5000))) assertNull(FusionTarget.fromText(bad))
    // Over-long text from a writer is clipped as toJson clips it.
    val long = FusionTarget.fromJson(JSONObject().put("type", "selection").put("app", "a").put("text", "长".repeat(900)).put("readOnly", false))
    assertEquals(FusionTarget.SELECTION_LIMIT, (long as FusionTarget.Selection).text.length)
    assertTrue(FusionTarget.EXTRA_TARGET != FusionTarget.EXTRA_CAUSE)
    assertTrue(FusionSurfaces.Cause.values().any { it.name == "UserSelectionMenu" })
  }

  @Test fun thereIsNoMinusOneRequestAnyMoreOnlyOpenAgent() {
    // Exhaustive without an else: a new request kind (or a returning MinusOne) fails to compile here.
    for (request in listOf(FusionSeams.HomeRequest.Consumed, FusionSeams.HomeRequest.OpenAgent)) {
      val label = when (request) {
        FusionSeams.HomeRequest.Consumed -> "consumed"
        FusionSeams.HomeRequest.OpenAgent -> "agent"
      }
      assertTrue(label.isNotEmpty())
    }
    val seams = java.io.File("src/main/java/org/agentos/agent/home/fusion/core/FusionSeams.kt").readText()
    assertFalse(seams.contains("MinusOne"))
    val host = java.io.File("src/main/java/org/agentos/agent/home/fusion/core/FusionHost.kt").readText()
    assertFalse(host.contains("minusOneArrivals"))
  }
}
