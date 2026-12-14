package org.agentos.agent.home.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleHomePanelsTest {
  private val thread = "12345678-0000-4000-8000-000000000002"
  private val id = "12345678-0000-4000-8000-000000000001"
  private fun panel(index: String = id) = JSONObject().put("panelId", index).put("originThreadId", thread)
    .put("matterId", "$thread/item-1").put("title", "Same title")
  private fun page(vararg objects: JSONObject) = JSONObject().put("items", JSONArray(objects.toList()))
  private fun detail(record: JSONObject = panel(), state: String = "current") = JSONObject().put("panel", record)
    .put("sourceState", JSONObject().put("state", state))
    .put("capabilities", JSONObject().put("canOpen", true).put("canContinue", true))

  @Test fun oneOrderedEntryPerIdAndNoUntrustedCrossThreadKeys() {
    val other = id.dropLast(1) + "3"
    val first = SavedPanelLinks.append(emptyList(), page(panel(), panel("not-a-uuid")))
    val all = SavedPanelLinks.append(first, page(panel(), panel(other), panel(thread).put("matterId", "$id/item-2")))
    assertEquals(listOf(id, other), all.map { it.id })
    assertEquals(1, all.map { it.title }.distinct().size)
  }

  @Test fun recheckUsesIdentityAndCurrentSourceAvailability() {
    val link = SavedPanelLinks.append(emptyList(), page(panel())).single()
    assertTrue(SavedPanelLinks.canOpen(link, detail(panel().put("title", "renamed"))))
    for (state in listOf("thread-unavailable", "offline", "unavailable", ""))
      assertFalse(SavedPanelLinks.canOpen(link, detail(state = state)))
    assertFalse(SavedPanelLinks.canOpen(link, detail(panel(thread))))
    assertFalse(SavedPanelLinks.canOpen(link, detail(panel().put("matterId", "$thread/other"))))
    assertFalse(SavedPanelLinks.canOpen(link, detail().apply { getJSONObject("capabilities").put("canContinue", false) }))
    assertFalse(SavedPanelLinks.canOpen(link, JSONObject()))
  }
}
