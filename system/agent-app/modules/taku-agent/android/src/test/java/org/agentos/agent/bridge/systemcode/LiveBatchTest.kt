// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveBatchTest {
  private val source = "service.inbox"
  private val sink = "service.consumer"
  private val topic = "service.signal"
  private val directory = mapOf(
    source to JSONObject("""{"revision":"a","events":[],"commands":["receive"]}"""),
    sink to JSONObject("""{"revision":"b","events":["service.signal"],"commands":[]}"""),
  )
  private val db = mutableMapOf<String, JSONObject>()
  private var commits = 0
  private fun call(fault: Boolean = false, route: ((JSONObject) -> JSONObject)? = null): JSONObject {
    val batch = LiveBatch(directory, { db[it] ?: JSONObject() }, { id, f ->
      val n = f.getJSONObject("state").optInt("count") + 1
      val output = JSONObject().put("state", JSONObject().put("count", n))
      if (id == source) output.put("emit", JSONObject().put("name", topic).put("data", n))
      else if (fault) error("FAILED")
      JSONObject().put("revision", if (id == source) "a" else "b").put("output", output)
    }, route) {}
    return batch.execute(source, "receive", JSONObject()) { db.putAll(it); commits++ }
  }

  @Test fun failureCommitsNothingRetryCommitsBoth() {
    assertThrows(IllegalStateException::class.java) { call(true) }
    assertEquals(0, commits)
    assertTrue(db.isEmpty())
    call()
    assertEquals(1, commits)
    assertEquals(1, db.getValue(source).getInt("count"))
    assertEquals(1, db.getValue(sink).getInt("count"))
  }

  @Test fun dispatchSeesNoPayloadAndCanWithdrawButNotAdd() {
    val r = call { f ->
      assertEquals(3, f.length())
      assertFalse(f.has("data"))
      JSONObject("""{"revision":"v1","output":{"targets":[]}}""")
    }
    assertEquals("v1", r.getJSONArray("routes").getJSONObject(0).getString("revision"))
    assertFalse(sink in db)
    assertThrows(IllegalArgumentException::class.java) {
      call { JSONObject("""{"revision":"v2","output":{"targets":["service.inbox"]}}""") }
    }
    assertEquals(1, commits)
  }

  @Test fun invalidPolicyCannotWriteOtherOptionsOrPublishPrivateInputs() {
    val c = LiveBinding(LiveBinding.CONTEXT)
    val ok = JSONObject().put("style","detailed")
    assertEquals(ok, c.validate(c.capture(), ok))
    assertThrows(IllegalArgumentException::class.java) { c.validate(c.capture(), ok.put("model","other")) }
    assertThrows(IllegalArgumentException::class.java) {
      c.request(JSONObject().put("prompt","注".repeat(1500)).put("style","concise"))
    }
    val route = LiveBinding(LiveBinding.ROUTER)
    assertThrows(IllegalArgumentException::class.java) {
      route.validate(route.capture(),JSONObject("""{"targets":["service.inbox"]}"""))
    }
  }
}
