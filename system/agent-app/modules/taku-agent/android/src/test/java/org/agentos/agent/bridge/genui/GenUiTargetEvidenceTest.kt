package org.agentos.agent.bridge.genui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenUiTargetEvidenceTest {
  private val owner = Any()
  private val bindingId = "t-" + "a".repeat(64)
  private val surface = "livecap/task/3901"
  private val action = GenUiAction("secret-node", "press", "private-verb", mapOf("unsafe" to "do-not-log"))

  private fun acquire(id: String = surface, binding: String = bindingId, epoch: Double = 10.0) =
    JSONObject(GenUiSurfaces.acquire(owner, id, binding, epoch)).getString("leaseId")

  private fun commit(lease: String, rev: Long = 1, id: String = surface): GenUiSurfaces.Target {
    val node = Trees.node(GenUiType.Text, mapOf("text" to "secret-label"))
    val frame = GenUiAstCodec.encode(Trees.snapshot("label", mapOf("label" to node), rev), sha256 = false)
    assertTrue(JSONObject(GenUiSurfaces.managedCommit(owner, id, lease, rev.toDouble(), frame)).getBoolean("ok"))
    val store = requireNotNull(GenUiSurfaces.peek(id))
    return requireNotNull(GenUiSurfaces.target(id, store, lease, store.generation))
  }

  private fun row(t: GenUiSurfaces.Target): JSONObject {
    val targets = GenUiSurfaces.targetEvidence().getJSONArray("targets")
    return (0 until targets.length()).map { targets.getJSONObject(it) }.first {
      it.getString("surfaceId") == t.surfaceId && it.getLong("mountEpoch") == t.mountEpoch && it.getLong("renderRev") == t.renderRev
    }
  }

  @Test fun onlyCurrentNativeDrawAndActionAreAttributedToTheLease() {
    val lease = acquire()
    try {
      val target = commit(lease)
      val view = Any()
      assertFalse(GenUiSurfaces.drawn(target, view, 5))
      assertTrue(GenUiSurfaces.bound(target, view, 10))
      assertFalse(GenUiSurfaces.actionDispatched(target, view, action, 15))
      assertFalse(GenUiSurfaces.drawn(target.copy(renderRev = 2), view, 20))
      assertFalse(GenUiSurfaces.drawn(target, Any(), 20))
      assertFalse(GenUiSurfaces.drawn(target, view, 9))
      assertTrue(row(target).isNull("drawnAtNs"))
      assertTrue(GenUiSurfaces.drawn(target, view, 20))
      assertTrue(GenUiSurfaces.drawn(target, view, 21))
      assertEquals(20L, row(target).getLong("drawnAtNs"))
      assertFalse(GenUiSurfaces.actionDispatched(target.copy(bindingId = "other"), view, action, 30))
      assertTrue(GenUiSurfaces.actionDispatched(target, view, action, 30))
      val record = row(target)
      assertTrue(record.getBoolean("active"))
      assertTrue(record.has("present") && record.isNull("present"))
      assertEquals(30L, record.getLong("actionAtNs"))
      assertEquals(1L, record.getLong("actionCount"))
      assertEquals(64, record.getString("actionSha256").length)
      assertEquals(bindingId, record.getString("bindingId"))
      for (secret in listOf(lease, "secret-node", "private-verb", "unsafe", "do-not-log", "secret-label")) {
        assertFalse(GenUiSurfaces.targetEvidence().toString().contains(secret))
      }
      val newer = commit(lease, 2)
      assertTrue(row(target).getBoolean("unbound"))
      assertFalse(GenUiSurfaces.actionDispatched(target, view, action, 33))
      assertTrue(GenUiSurfaces.bound(newer, view, 40))
      assertTrue(row(newer).isNull("actionAtNs"))
      assertTrue(row(newer).isNull("drawnAtNs"))
      GenUiSurfaces.detached(target, view)
      assertTrue(row(newer).getBoolean("active"))
      GenUiSurfaces.detached(newer, view)
      assertTrue(row(newer).getBoolean("unbound"))
      assertFalse(GenUiSurfaces.drawn(newer, view, 50))
    } finally { GenUiSurfaces.releaseAll(owner) }
  }

  @Test fun untrustedIdentifiersAreRedactedAndDetachedHistoryIsBounded() {
    val id = "livecap/private-name"
    repeat(36) {
      val lease = acquire(id, "private binding", it.toDouble())
      try {
        assertTrue(GenUiSurfaces.bound(commit(lease, id = id), Any(), 10))
      } finally { GenUiSurfaces.releaseAll(owner) }
    }
    val evidence = GenUiSurfaces.targetEvidence()
    assertFalse(evidence.toString().contains("private-name"))
    assertFalse(evidence.toString().contains("private binding"))
    assertEquals(32, evidence.getJSONArray("targets").length())
    val latest = evidence.getJSONArray("targets").getJSONObject(0)
    assertTrue(latest.getString("surfaceId").startsWith("sha256:"))
    assertTrue(latest.getString("bindingId").startsWith("sha256:"))
    assertFalse(latest.getBoolean("active"))
  }
}
