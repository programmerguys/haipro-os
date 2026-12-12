package org.agentos.agent.bridge.hotbundle

import com.facebook.react.bridge.JSBundleLoaderDelegate
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Off-screen lazy invalidation state machine. */
class SurfaceLazyInvalidationRegistryTest {
  @Test fun cutRemountsOnlyTheForegroundAndMarksTheRestDirty() {
    val r = SurfaceLazyInvalidationRegistry()
    r.register("chat", foreground = true)
    listOf("card-1", "card-2", "panel:a").forEach { r.register(it, foreground = false) }
    val cut = r.beginCut()
    assertEquals(1L, cut.generation)
    assertEquals(listOf("chat"), cut.remount)
    assertEquals(listOf("card-1", "card-2", "panel:a"), cut.dirty)
    cut.dirty.forEach(r::markDetached)
    r.completeCut(cut)
    assertFalse(r.isDirty("chat"))
    assertTrue(cut.dirty.all(r::isDirty))
    // A dirty surface pays only when it comes back: one recreate, then it is current.
    assertTrue(r.onWake("card-1"))
    assertFalse(r.isDirty("card-1"))
    assertFalse(r.onWake("card-1"))
    assertTrue(r.isDirty("card-2"))
  }

  @Test fun twoCutsInARowKeepSleepingSurfacesStaleAcrossGenerations() {
    val r = SurfaceLazyInvalidationRegistry()
    r.register("chat", true); r.register("card", false)
    r.completeCut(r.beginCut().also { it.dirty.forEach(r::markDetached) })
    r.setForeground("chat", false); r.register("card-new", true)
    val second = r.beginCut()
    assertEquals(listOf("card-new"), second.remount)
    assertEquals(listOf("chat", "card"), second.dirty)
    r.completeCut(second)
    assertEquals(2L, r.currentGeneration)
    assertTrue(r.onWake("card"))
    assertTrue(r.onWake("chat"))
    assertFalse(r.onWake("card-new"))
  }

  @Test fun abortedCutLeavesAttachedSurfacesValidAndDetachedOnesStale() {
    val r = SurfaceLazyInvalidationRegistry()
    r.register("chat", true); r.register("card-1", false); r.register("card-2", false)
    val cut = r.beginCut()
    r.markDetached("card-1")
    r.abortCut(cut)
    assertFalse(r.isDirty("chat"))
    assertFalse("only marked, never detached: still valid", r.isDirty("card-2"))
    assertTrue("detached: recreate on wake", r.onWake("card-1"))
    // A stale plan cannot complete or abort a newer cut.
    val next = r.beginCut()
    r.completeCut(cut)
    assertTrue(r.isDirty("card-2"))
    r.completeCut(next)
  }

  @Test fun unknownSurfacesAreNeverStale() {
    val r = SurfaceLazyInvalidationRegistry()
    assertFalse(r.onWake("ghost"))
    assertFalse(r.isDirty("ghost"))
  }
}

/** Red line 3: skip when idle, cancel + drain when animating, refuse on gestures or silence. */
class HotCutAnimationBarrierTest {
  private val pool = Executors.newSingleThreadExecutor()

  /** A fake JS participant answering on another thread, like the JS thread would. */
  private fun barrier(timeoutMs: Long = 200, answer: (HotCutAnimationBarrier, Long) -> Unit): HotCutAnimationBarrier {
    lateinit var b: HotCutAnimationBarrier
    b = HotCutAnimationBarrier({ token, _ -> pool.execute { answer(b, token) }; true }, timeoutMs)
    return b
  }

  @Test fun idleSkipsImmediately() {
    val result = barrier { b, t -> b.onQuiesced(t, 0, 0, false) }.quiesce()
    assertTrue("$result", result is HotCutAnimationBarrier.Result.Skipped)
    assertTrue("skip costs ~nothing: ${result.elapsedMs} ms", result.elapsedMs < 100)
  }

  @Test fun runningAnimationsAreCancelledAndDrainedBeforeTheCut() {
    val result = barrier { b, t -> Thread.sleep(33); b.onQuiesced(t, 3, 2, false) }.quiesce()
    val drained = result as HotCutAnimationBarrier.Result.Drained
    assertEquals(3, drained.cancelled)
    assertEquals(2, drained.frames)
    assertTrue(drained.elapsedMs >= 30)
    assertTrue(result.safe)
  }

  @Test fun gestureOrSilenceRefuses() {
    assertEquals("gesture-active", (barrier { b, t -> b.onQuiesced(t, 0, 0, true) }.quiesce() as HotCutAnimationBarrier.Result.Refused).reason)
    assertEquals("timeout", (barrier(timeoutMs = 50) { _, _ -> }.quiesce() as HotCutAnimationBarrier.Result.Refused).reason)
    val nobody = HotCutAnimationBarrier({ _, _ -> false })
    assertEquals("no-js-participant", (nobody.quiesce() as HotCutAnimationBarrier.Result.Refused).reason)
    assertFalse(nobody.quiesce().safe)
  }

  @Test fun staleOrForeignAnswersAreIgnored() {
    val b = barrier { b, t ->
      assertFalse(b.onQuiesced(t + 1, 0, 0, false))
      b.onQuiesced(t, 1, 1, false)
    }
    assertTrue(b.quiesce() is HotCutAnimationBarrier.Result.Drained)
    assertFalse("nothing in flight any more", b.onQuiesced(1, 0, 0, false))
  }

  @Test fun concurrentQuiesceIsRefusedNotInterleaved() {
    val release = CountDownLatch(1)
    val asked = CountDownLatch(1)
    lateinit var b: HotCutAnimationBarrier
    var token = 0L
    b = HotCutAnimationBarrier({ t, _ -> token = t; asked.countDown(); true }, 2_000)
    val first = Executors.newSingleThreadExecutor().submit<HotCutAnimationBarrier.Result> { b.quiesce() }
    assertTrue(asked.await(1, TimeUnit.SECONDS))
    assertEquals("busy-barrier", (b.quiesce() as HotCutAnimationBarrier.Result.Refused).reason)
    b.onQuiesced(token, 0, 0, false)
    release.countDown()
    assertTrue(first.get(1, TimeUnit.SECONDS) is HotCutAnimationBarrier.Result.Skipped)
  }
}

/** MMKV-style fine-grained snapshot: per-key writes, crash-safe tail, refusal of big blobs. */
class HotCutStateSnapshotTest {
  @get:Rule val tmp = TemporaryFolder()
  private val file get() = File(tmp.root, "hot_cut/state.kv")

  @Test fun fineGrainedKeysSurviveReopenLosslessly() {
    val s = HotCutStateSnapshot(file)
    s.putString(HotCutStateSnapshot.draftKey("sess-1"), "半句话，还没发 ✍️")
    s.putString(HotCutStateSnapshot.scrollKey("chat"), "1834.5")
    s.putString(HotCutStateSnapshot.CURRENT_SESSION_KEY, "sess-1")
    s.putString(HotCutStateSnapshot.draftKey("sess-2"), "x")
    s.remove(HotCutStateSnapshot.draftKey("sess-2"))
    s.close()
    val t0 = System.nanoTime()
    val reopened = HotCutStateSnapshot(file)
    val draft = reopened.getString(HotCutStateSnapshot.draftKey("sess-1"))
    val elapsedMs = (System.nanoTime() - t0) / 1e6
    assertEquals("半句话，还没发 ✍️", draft)
    assertEquals("1834.5", reopened.getString("scroll/chat"))
    assertEquals("sess-1", reopened.getString("session/current"))
    assertNull(reopened.getString("draft/sess-2"))
    assertEquals(listOf("draft/sess-1"), reopened.keys("draft/"))
    println("HotCutStateSnapshot reopen + restore: %.3f ms (JVM)".format(elapsedMs))
  }

  @Test fun aKeystrokeAppendsOneSmallRecordNotTheWholeState() {
    val s = HotCutStateSnapshot(file)
    repeat(20) { s.putString("draft/s$it", "draft text $it") }
    val before = s.usedBytes
    s.putString("draft/s3", "draft text 3!")
    assertTrue("one record, ${s.usedBytes - before} bytes", s.usedBytes - before < 64)
    val after = s.usedBytes
    s.putString("draft/s3", "draft text 3!")
    assertEquals("unchanged values are not rewritten", after, s.usedBytes)
  }

  @Test fun bigBlobsAreRefusedLoudly() {
    val s = HotCutStateSnapshot(file)
    val transcript = "message ".repeat(40_000) // ~320 KB: the anti-pattern this store refuses
    try {
      s.putString("chat/history", transcript)
      fail("a 320 KB value was accepted")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message!!.startsWith("VALUE_TOO_LARGE"))
    }
    assertNull(s.getString("chat/history"))
    s.putString("draft/ok", "x".repeat(HotCutStateSnapshot.MAX_VALUE_BYTES))
  }

  @Test fun tornTailAfterACrashDropsOnlyTheHalfRecord() {
    val s = HotCutStateSnapshot(file)
    s.putString("session/current", "sess-9")
    s.putString("draft/sess-9", "kept")
    val goodEnd = s.usedBytes
    s.putString("draft/sess-9", "half-written")
    s.close()
    // Corrupt the last record's payload (as if the process died mid-memcpy) while the header claims it.
    RandomAccessFile(file, "rw").use { raf -> raf.seek(goodEnd + 12L); raf.write(byteArrayOf(0x7f, 0x7f, 0x7f)) }
    val reopened = HotCutStateSnapshot(file)
    assertEquals(1, reopened.droppedOnOpen)
    assertEquals("kept", reopened.getString("draft/sess-9"))
    assertEquals("sess-9", reopened.getString("session/current"))
    reopened.putString("draft/sess-9", "next")
    reopened.close()
    assertEquals("next", HotCutStateSnapshot(file).getString("draft/sess-9"))
  }

  @Test fun compactionKeepsLiveValuesAndGrowsWhenNeeded() {
    val s = HotCutStateSnapshot(file, initialCapacity = 4096)
    repeat(500) { s.putString("scroll/chat", "offset-$it") }
    assertTrue("superseded records compacted away: ${s.usedBytes}", s.usedBytes < 4096)
    repeat(40) { s.putString("draft/s$it", "y".repeat(200)) }
    assertEquals("offset-499", s.getString("scroll/chat"))
    s.close()
    val reopened = HotCutStateSnapshot(file)
    assertEquals(41, reopened.keys().size)
    assertEquals("y".repeat(200), reopened.getString("draft/s39"))
    assertTrue(file.length() > 4096)
    assertFalse(File(file.parentFile, file.name + ".compact").exists())
  }

  @Test fun garbageFileStartsEmptyInsteadOfCrashing() {
    file.parentFile.mkdirs()
    file.writeBytes(ByteArray(100) { 0x41 })
    val s = HotCutStateSnapshot(file)
    assertTrue(s.keys().isEmpty())
    s.putString("a", "b")
    s.clear()
    assertNull(s.getString("a"))
  }
}

/** The single-VM hot cut on the real M1.1 slot manager. */
class HotCutCoordinatorTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private var now = 5_000_000L
  private val reloads = ArrayList<LaunchPlan>()
  private val detached = ArrayList<String>()
  private val surfaces = SurfaceLazyInvalidationRegistry().apply {
    register("chat", true); register("card-1", false); register("panel:p", false)
  }
  private var jsAnswer: (HotCutAnimationBarrier, Long) -> Unit = { b, t -> b.onQuiesced(t, 0, 0, false) }

  private val manager by lazy { HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { now }) }
  private val barrier: HotCutAnimationBarrier = HotCutAnimationBarrier({ t, _ -> jsAnswer(barrierRef, t); true }, 200)
  private val barrierRef get() = barrier
  private val snapshot by lazy { HotCutStateSnapshot(File(tmp.root, "state.kv")) }
  private val coordinator by lazy {
    HotCutCoordinator(manager, barrier, surfaces, snapshot, object : SurfaceController {
      override fun detach(id: String) { detached += id }
    }, { reloads += it }, { now })
  }

  private fun stage(buildId: String, index: Long) {
    val bytes = bundleBytes(buildId)
    assertTrue(manager.stage(signer.envelope(buildId, bytes, index), bytes.stream()) is StageResult.Staged)
  }

  private fun commitCurrent(buildId: String) {
    now += 5
    manager.resolveForLaunch()
    assertTrue(manager.commitReady(buildId) is CommitResult.Committed)
  }

  @Test fun idleCutPromotesThePrewarmedBuildAndReloadsOnlyTheForeground() {
    stage("c1", 1); commitCurrent("c1")
    stage("c2", 2)
    snapshot.putString(HotCutStateSnapshot.draftKey("s"), "typing…")
    now += 100
    val outcome = coordinator.hotCut() as HotCutCoordinator.Outcome.Started
    assertTrue(outcome.barrier is HotCutAnimationBarrier.Result.Skipped)
    assertEquals("c2", outcome.plan.buildId)
    assertTrue(outcome.plan.trial)
    assertEquals(listOf(outcome.plan), reloads)
    assertEquals(listOf("chat"), outcome.cut.remount)
    assertEquals(listOf("card-1", "panel:p"), detached)
    // The 3 s watchdog / commit protocol is M1.1's, untouched.
    assertEquals(SlotStatus.TRIAL, manager.state().status)
    now += 180
    coordinator.onCommitReady()
    now += 16
    coordinator.onFirstFrame()
    val t = coordinator.timeline!!
    assertEquals(180L, t.commitMs)
    assertEquals(196L, t.photonProxyMs)
    assertTrue(t.logLine().contains("commitMs=180"))
    assertFalse(surfaces.isDirty("chat"))
    assertTrue(surfaces.isDirty("card-1"))
    assertEquals("typing…", HotCutStateSnapshot(File(tmp.root, "state.kv")).getString("draft/s"))
  }

  @Test fun lateNativeInputPostponesBeforePromotionAndReleasesTheVoiceArm() {
    stage("c1", 1); commitCurrent("c1"); stage("c2", 2)
    var abandoned = 0
    val guarded = HotCutCoordinator(manager, barrier, surfaces, snapshot, null, { reloads += it },
      inputReady = { false }, abandon = { abandoned++ })
    val before = manager.state()
    val result = guarded.hotCut()
    assertTrue(result is HotCutCoordinator.Outcome.Postponed && result.reason == "BUSY_INPUT")
    assertEquals(before, manager.state())
    assertEquals(1, abandoned)
    assertTrue(reloads.isEmpty())
    assertTrue(!surfaces.isDirty("chat"))
  }

  @Test fun animatingCutWaitsForTheDrainFirst() {
    stage("c1", 1); commitCurrent("c1"); stage("c2", 2)
    val order = ArrayList<String>()
    jsAnswer = { b, t -> order += "cancel+drain"; b.onQuiesced(t, 2, 2, false) }
    val outcome = HotCutCoordinator(manager, barrier, surfaces, null, null, { order += "reload" }, { now }).hotCut()
    assertTrue(outcome is HotCutCoordinator.Outcome.Started)
    assertEquals(listOf("cancel+drain", "reload"), order)
    assertTrue((outcome as HotCutCoordinator.Outcome.Started).barrier is HotCutAnimationBarrier.Result.Drained)
  }

  @Test fun gestureInFlightPostponesWithoutTouchingAnything() {
    stage("c1", 1); commitCurrent("c1"); stage("c2", 2)
    jsAnswer = { b, t -> b.onQuiesced(t, 0, 0, true) }
    val outcome = coordinator.hotCut()
    assertEquals("gesture-active", (outcome as HotCutCoordinator.Outcome.Postponed).reason)
    assertTrue(reloads.isEmpty())
    assertNotNull("still pending, retry later", manager.state().pending)
    assertEquals(0L, surfaces.currentGeneration)
    assertTrue(detached.isEmpty())
  }

  @Test fun nothingToCutOrATrialRunningSkips() {
    assertEquals("nothing-pending", (coordinator.hotCut() as HotCutCoordinator.Outcome.Skipped).reason)
    stage("c1", 1)
    now += 5
    manager.resolveForLaunch() // c1 on TRIAL, not committed yet
    assertEquals("trial-in-progress", (coordinator.hotCut() as HotCutCoordinator.Outcome.Skipped).reason)
    assertTrue(reloads.isEmpty())
  }

  @Test fun pendingThatNoLongerVerifiesIsAbandonedBeforeAnyReload() {
    stage("c1", 1); commitCurrent("c1")
    stage("c2", 2)
    val pending = manager.state().pending!!
    File(File(manager.root, pending.dirName!!), HotBundleManifest.BUNDLE_FILE).appendBytes(byteArrayOf(1))
    val outcome = coordinator.hotCut()
    assertEquals("promotion-failed", (outcome as HotCutCoordinator.Outcome.Skipped).reason)
    assertTrue(reloads.isEmpty())
    assertFalse(surfaces.isDirty("card-1"))
    assertEquals("c1", manager.state().record(manager.state().active)!!.buildId)
  }

  @Test fun rollbackAfterACutKeepsDetachedSurfacesStale() {
    stage("c1", 1); commitCurrent("c1"); stage("c2", 2)
    coordinator.hotCut()
    coordinator.onRolledBack()
    assertTrue(surfaces.onWake("card-1"))
    assertFalse(surfaces.isDirty("chat"))
  }
}

/** The dynamic loader: vendor before app in one runtime; single files and the APK fallback unchanged. */
class HotBundleSplitLoaderTest {
  private class Recorder : JSBundleLoaderDelegate {
    val calls = ArrayList<String>()
    override fun loadScriptFromAssets(assetManager: android.content.res.AssetManager, assetURL: String, loadSynchronously: Boolean) { calls += "asset:$assetURL" }
    override fun loadScriptFromFile(fileName: String, sourceURL: String, loadSynchronously: Boolean) { calls += "file:$fileName" }
    override fun loadSplitBundleFromFile(fileName: String, sourceURL: String) { calls += "split:$fileName" }
    override fun setSourceURLs(deviceURL: String, remoteURL: String) {}
  }

  private fun plan(layers: List<String> = emptyList(), path: String? = null) =
    LaunchPlan(Slot.A, path, "b", trial = true, launchAt = 1, drill = null, reason = "t", layers = layers)

  @Test fun splitPlanLoadsVendorThenAppAndReportsDelivery() {
    val delivered = ArrayList<LaunchPlan?>()
    val p = plan(layers = listOf("/s/slot_a/vendor.hbc", "/s/slot_a/app.hbc"))
    val r = Recorder()
    val url = HotBundleSplitLoader(null, { p }, { delivered += it }).loadScript(r)
    assertEquals(listOf("file:/s/slot_a/vendor.hbc", "file:/s/slot_a/app.hbc"), r.calls)
    assertEquals("/s/slot_a/app.hbc", url)
    assertEquals(listOf<LaunchPlan?>(p), delivered)
  }

  @Test fun singlePlanLoadsItsFileAndAPlanChangeIsSeenOnTheNextLoad() {
    var current = plan(path = "/s/slot_b/index.android.bundle")
    val loader = HotBundleSplitLoader(null, { current })
    val r = Recorder()
    loader.loadScript(r)
    current = plan(layers = listOf("/v", "/a"))
    loader.loadScript(r) // a reload asks the same loader again
    assertEquals(listOf("file:/s/slot_b/index.android.bundle", "file:/v", "file:/a"), r.calls)
  }
}
