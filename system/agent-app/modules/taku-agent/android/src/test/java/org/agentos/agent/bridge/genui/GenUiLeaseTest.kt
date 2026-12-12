package org.agentos.agent.bridge.genui

import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.agentos.agent.bridge.hotbundle.TrustAnchors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenUiLeaseTest {
  private val owner = Any()
  private val id = "livecap/test/" + System.nanoTime()
  private fun acquire(actor: Any = owner, epoch: Double = 4.0) =
    JSONObject(GenUiSurfaces.acquire(actor, id, "task-9", epoch))
  private fun snapshot(text: String, target: Long = 1) =
    GenUiAstCodec.encode(Trees.snapshot("label", mapOf("label" to Trees.node(GenUiType.Text, mapOf("text" to text))), target), sha256 = false)
  private fun commit(lease: String, rev: Double, bytes: ByteArray, actor: Any = owner) =
    JSONObject(GenUiSurfaces.managedCommit(actor, id, lease, rev, bytes))

  @Test fun reservedSurfacesRequireLiveLeaseOnEveryLane() {
    val data = snapshot("safe")
    val lease = acquire().getString("leaseId")
    try {
      assertEquals("LEASE_BUSY", acquire().getString("code"))
      assertEquals("LEASE_BUSY", acquire(Any(), 6.0).getString("code"))
      assertEquals("LEASE_REQUIRED", JSONObject(GenUiSurfaces.commitBytes(id, data)).getString("code"))
      assertEquals("LEASE_REQUIRED", JSONObject(GenUiSurfaces.commit(id, Base64.getEncoder().encodeToString(data))).getString("code"))
      assertEquals("LEASE_REQUIRED", GenUiSurfaces.commitDirectBytes(id, data, TrustAnchors.EMPTY).code)
      assertTrue(commit(lease, 7.0, data).getBoolean("ok"))
      assertEquals("LEASE_REQUIRED", JSONObject(GenUiSurfaces.reset(id)).getString("code"))
      assertEquals("STALE_TARGET", commit(lease, 8.0, snapshot("wrong", 2), Any()).getString("code"))
      assertEquals("STALE_TARGET", commit("bad-token", 8.0, data).getString("code"))
      assertEquals("safe", GenUiSurfaces.peek(id)!!.snapshot["label"]!!.props["text"])
    } finally { GenUiSurfaces.releaseAll(owner) }
  }

  @Test fun lateCompleteSnapshotCannotOverwriteNewerStateEvenWhenItsBinaryTargetIsHigher() {
    val lease = acquire().getString("leaseId")
    try {
      val store = GenUiSurfaces.peek(id)!!
      assertTrue(commit(lease, 6.0, snapshot("old")).getBoolean("ok"))
      val first = store.generation
      val stamp = GenUiSurfaces.target(id, store, lease, first)!!
      assertEquals(4L, stamp.mountEpoch)
      assertEquals(6L, stamp.renderRev)
      assertEquals("task-9", stamp.bindingId)
      assertEquals("STALE_TARGET", commit(lease, 5.0, snapshot("rewind", 200)).getString("code"))
      assertEquals("STALE_TARGET", commit(lease, 6.0, snapshot("duplicate", 2)).getString("code"))
      assertEquals("BAD_REVISION", commit(lease, 7.0, snapshot("rewind")).getString("code"))
      assertEquals("STALE_TARGET", commit(lease, 7.5, snapshot("bad counter", 2)).getString("code"))
      assertEquals("TOO_LARGE", commit(lease, 7.0, ByteArray(GenUiLimits.MAX_FRAME_BYTES + 1)).getString("code"))
      assertEquals(first, store.generation)
      assertEquals(stamp, GenUiSurfaces.target(id, store, lease, first))
      assertTrue(commit(lease, 7.0, snapshot("new", 2)).getBoolean("ok"))
      assertNull(GenUiSurfaces.target(id, store, lease, first))
      assertEquals(7L, GenUiSurfaces.target(id, store, lease, store.generation)!!.renderRev)
      val noChange = GenUiAstCodec.encode(GenUiFrame(2, 3, emptyList()), sha256 = false)
      assertEquals(0, commit(lease, 8.0, noChange).getInt("changes"))
      assertEquals(8L, GenUiSurfaces.target(id, store, lease, store.generation)!!.renderRev)
      assertEquals("new", store.snapshot["label"]!!.props["text"])
    } finally { GenUiSurfaces.releaseAll(owner) }
  }

  @Test fun resetAndLateRuntimeTeardownCannotEvictAnotherOwner() {
    val old = acquire().getString("leaseId")
    val other = Any()
    try {
      assertTrue(commit(old, 4.0, snapshot("one")).getBoolean("ok"))
      assertTrue(JSONObject(GenUiSurfaces.managedReset(owner, id, old, false)).getBoolean("ok"))
      assertEquals("STALE_TARGET", commit(old, 4.0, snapshot("replay")).getString("code"))
      assertTrue(commit(old, 5.0, snapshot("two")).getBoolean("ok"))
      assertTrue(JSONObject(GenUiSurfaces.managedReset(owner, id, old, true)).getBoolean("ok"))
      val fresh = acquire(other, 5.0).getString("leaseId")
      assertTrue(old != fresh)
      assertTrue(commit(fresh, 0.0, snapshot("fresh"), other).getBoolean("ok"))
      assertFalse(JSONObject(GenUiSurfaces.managedReset(owner, id, old, true)).getBoolean("ok"))
      assertFalse(JSONObject(GenUiSurfaces.managedReset(owner, id, fresh, false)).getBoolean("ok"))
      assertEquals("STALE_TARGET", commit(old, 99.0, snapshot("stale", 2)).getString("code"))
      GenUiSurfaces.releaseAll(owner)
      val store = GenUiSurfaces.peek(id)!!
      assertNull(GenUiSurfaces.target(id, store, old, store.generation))
      assertEquals("fresh", store.snapshot["label"]!!.props["text"])
    } finally {
      GenUiSurfaces.releaseAll(owner)
      GenUiSurfaces.releaseAll(other)
    }
  }

  @Test fun oneWinnerForTwoConcurrentProducers() {
    val go = CountDownLatch(1)
    val workers = Executors.newFixedThreadPool(2)
    try {
      val callers = (1..2).map { workers.submit<Boolean> { go.await(); acquire().getBoolean("ok") } }
      go.countDown()
      assertEquals(1, callers.count { it.get() })
    } finally {
      workers.shutdownNow()
      GenUiSurfaces.releaseAll(owner)
    }
  }
}
