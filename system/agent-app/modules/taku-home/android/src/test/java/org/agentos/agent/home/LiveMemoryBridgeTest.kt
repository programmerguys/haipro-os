package org.agentos.agent.home

import org.agentos.agent.home.assistant.LiveMemoryBridge
import org.agentos.agent.home.assistant.LiveMemoryBridge.Dispatch
import org.agentos.agent.home.assistant.LiveMemoryBridge.Project
import org.agentos.agent.home.assistant.LiveTalkSetup
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMemoryBridgeTest {
  private val haipro = Project("proj_0123456789abcdef", "HaiPro OS", "11111111-1111-4111-8111-111111111111", 2, "CI green")
  private val home = Project("proj_fedcba9876543210", "Home renovation", "22222222-2222-4222-8222-222222222222")

  @Test fun personalContextHasEverySourceAndStaysBounded() {
    val text = LiveMemoryBridge.compose("I am Hai, I build HaiPro.", listOf("food/allergy: peanuts"),
      listOf("user" to "remind me about the dentist", "model" to "Done, tomorrow 9:00."), listOf(haipro))
    assertTrue(text.contains("I am Hai"))
    assertTrue(text.contains("food/allergy: peanuts"))
    assertTrue(text.contains("Owner: remind me about the dentist"))
    assertTrue(text.contains("Taku: Done, tomorrow 9:00."))
    assertTrue(text.contains("proj_0123456789abcdef HaiPro OS (2 running) — last: CI green"))
    val huge = LiveMemoryBridge.compose("s".repeat(50_000), List(500) { "k$it: ${"v".repeat(300)}" },
      List(50) { "user" to "x".repeat(5_000) }, List(50) { haipro })
    assertTrue(huge.length <= LiveMemoryBridge.MAX_INSTRUCTIONS)
    assertEquals("", LiveMemoryBridge.compose("", emptyList(), emptyList(), emptyList()))
  }

  @Test fun factsReadOnlyActiveValues() {
    val facts = JSONArray()
      .put(JSONObject().put("domain", "food").put("key", "allergy").put("value", "peanuts").put("active", true))
      .put(JSONObject().put("domain", "home").put("key", "city").put("value", "Beijing").put("active", false))
      .put(JSONObject().put("domain", "x").put("key", "empty").put("value", JSONObject.NULL))
    assertEquals(listOf("food/allergy: peanuts"), LiveMemoryBridge.factLines(facts))
  }

  @Test fun recentTurnsReadTheLastRoundsOfSingleChat() {
    fun turn(user: String, reply: String) = JSONObject().put("items", JSONArray()
      .put(JSONObject().put("type", "userMessage").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", user))))
      .put(JSONObject().put("type", "reasoning").put("summary", JSONArray()))
      .put(JSONObject().put("type", "agentMessage").put("text", reply)))
    val session = JSONObject().put("thread", JSONObject().put("turns", JSONArray()
      .put(turn("one", "1")).put(turn("two", "2")).put(turn("three", "3")).put(turn("four", "4"))))
    assertEquals(listOf("user" to "two", "model" to "2", "user" to "three", "model" to "3", "user" to "four", "model" to "4"),
      LiveMemoryBridge.recentTurns(session))
    assertEquals(emptyList<Pair<String, String>>(), LiveMemoryBridge.recentTurns(JSONObject()))
  }

  @Test fun projectsSkipArchivedAndResolveByIdNameOrUniquePrefix() {
    val list = LiveMemoryBridge.projects(JSONObject().put("projects", JSONArray()
      .put(JSONObject().put("id", haipro.id).put("name", haipro.name).put("conversationId", haipro.conversationId).put("runningTaskCount", 2).put("latestSummary", "CI green"))
      .put(JSONObject().put("id", home.id).put("name", home.name).put("conversationId", home.conversationId))
      .put(JSONObject().put("id", "proj_aaaaaaaaaaaaaaaa").put("name", "Old").put("conversationId", "c").put("archived", true))))
    assertEquals(listOf(haipro, home), list)
    assertEquals(haipro, LiveMemoryBridge.resolveProject(list, "proj_0123456789abcdef"))
    assertEquals(haipro, LiveMemoryBridge.resolveProject(list, "haipro os"))
    assertEquals(home, LiveMemoryBridge.resolveProject(list, "Home"))
    assertNull(LiveMemoryBridge.resolveProject(list + Project("proj_1111111111111111", "Home lab", "c3"), "Home"))
    assertNull(LiveMemoryBridge.resolveProject(list, "Old"))
    assertNull(LiveMemoryBridge.resolveProject(list, " "))
  }

  @Test fun dispatchMessagesSayWhereTheyCameFrom() {
    val task = LiveMemoryBridge.dispatchMessage("dispatch_task", JSONObject().put("text", "book dinner for 4").put("title", "Dinner"))
    assertEquals("[Live Talk] Task: Dinner\n\nbook dinner for 4", task)
    val mac = LiveMemoryBridge.dispatchMessage("delegate_to_mac", JSONObject().put("text", "run the tests").put("node", "mac-mini").put("cwd", "/Users/me/app"))
    assertTrue(mac.startsWith("[Live Talk] Delegate this job to my Mac with your delegate tools (machine: mac-mini) in /Users/me/app"))
    assertTrue(mac.endsWith("run the tests"))
    assertEquals("[Live Talk] Task for this project:\n\nfix CI", LiveMemoryBridge.dispatchMessage("dispatch_project", JSONObject().put("text", "fix CI")))
  }

  @Test fun toolResultsReportOnlyTheRealReceipt() {
    val accepted = Dispatch("c1", "dispatch_task", "the Personal Agent", "t", "r", "queued", "task-1").toolResult()
    assertEquals("queued", accepted.getString("state"))
    assertEquals("task-1", accepted.getString("taskId"))
    assertTrue(accepted.getString("message").contains("has not finished"))
    val refused = Dispatch("c2", "dispatch_project", "the project", null, "r", "notSent", code = "PROJECT_NOT_FOUND").toolResult()
    assertTrue(refused.isNull("taskId"))
    assertTrue(refused.getString("message").contains("PROJECT_NOT_FOUND"))
    assertTrue(Dispatch("c3", "dispatch_task", "x", "t", "r", "deliveryUnknown").toolResult().getString("message").contains("Do not resubmit"))
  }

  @Test fun callNotesCarryTranscriptAndTaskIdsAndKeepTheEnd() {
    assertNull(LiveMemoryBridge.callNotes("gemini-live", 0, 60_000, listOf("model" to "Hi"), emptyList()))
    val notes = LiveMemoryBridge.callNotes("gemini-live", 0, 7 * 60_000,
      listOf("user" to "book dinner", "model" to "Handing it off."),
      listOf(Dispatch("c1", "dispatch_task", "the Personal Agent", "t", "r", "queued", "task-42")))!!
    assertTrue(notes.startsWith("[Live Talk] Call notes (gemini-live, about 7 min)"))
    assertTrue(notes.contains("dispatch_task → the Personal Agent: queued (task task-42)"))
    assertTrue(notes.contains("Me: book dinner"))
    assertTrue(notes.contains("Taku: Handing it off."))
    val long = LiveMemoryBridge.callNotes(null, 0, 1, List(200) { (if (it % 2 == 0) "user" else "model") to "line $it ${"x".repeat(900)}" }, emptyList())!!
    assertTrue(long.length <= LiveMemoryBridge.MAX_MESSAGE)
    assertTrue(long.contains("line 199"))
    assertFalse(long.contains("line 0 "))
  }

  @Test fun defaultProviderIsGeminiLiveWithGrokSelectable() {
    val unset = LiveTalkSetup.providerView(JSONObject())
    assertEquals("gemini-live", unset.getString("profileId"))
    assertEquals("gemini-live", unset.getString("default"))
    val grok = LiveTalkSetup.providerView(JSONObject()
      .put("fal", JSONObject().put("configured", true))
      .put("live", JSONObject().put("profileId", "fal-grok").put("gemini", JSONObject().put("configured", false))))
    assertEquals("fal-grok", grok.getString("profileId"))
    assertTrue(grok.getBoolean("configured"))
    val providers = grok.getJSONArray("providers")
    assertEquals("gemini-live", providers.getJSONObject(0).getString("profileId"))
    assertTrue(providers.getJSONObject(0).getBoolean("vision"))
    assertFalse(providers.getJSONObject(1).getBoolean("vision"))
    assertTrue(providers.getJSONObject(1).getBoolean("selected"))
  }
}
