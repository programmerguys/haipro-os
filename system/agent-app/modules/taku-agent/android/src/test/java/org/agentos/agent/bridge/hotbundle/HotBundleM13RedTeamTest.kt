package org.agentos.agent.bridge.hotbundle

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for the M1.3 (PR #124) red-team findings: HPD1 ctrl/zero-progress bombs, page-cache
 * warming without mmap, snapshot compaction that fails half-way, slot install recovery and staging
 * serialisation, the quiesce emitter's ownership across a reload, and cut bookkeeping on rollback.
 */
class HotBundleM13RedTeamTest {
  @get:Rule val tmp = TemporaryFolder()

  // ------------------------------------------------------------------------------- P0-2: HPD1 bombs

  private fun varints(vararg values: Long): ByteArray = ByteArrayOutputStream().apply {
    for (value in values) {
      var v = value
      while (true) {
        val b = (v and 0x7f).toInt()
        v = v ushr 7
        if (v == 0L) { write(b); break }
        write(b or 0x80)
      }
    }
  }.toByteArray()

  private fun zz(seek: Long) = if (seek >= 0) seek shl 1 else ((-seek) shl 1) - 1

  /** An HPD1 patch from raw (uncompressed) streams, with optional junk after each zlib trailer. */
  private fun raw(
    old: ByteArray, new: ByteArray, ctrl: ByteArray, diff: ByteArray = ByteArray(0), extra: ByteArray = ByteArray(0),
    tails: List<ByteArray> = listOf(ByteArray(0), ByteArray(0), ByteArray(0)), oldSize: Long = old.size.toLong(),
  ): ByteArray {
    val streams = listOf(ctrl, diff, extra).mapIndexed { i, s -> TestHpd.deflate(s) + tails[i] }
    val sha = { b: ByteArray -> MessageDigest.getInstance("SHA-256").digest(b) }
    val header = ByteBuffer.allocate(HotBundleDelta.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
      .put("HPD1".toByteArray()).putLong(oldSize).putLong(new.size.toLong()).put(sha(old)).put(sha(new))
      .putInt(streams[0].size).putInt(streams[1].size).putInt(streams[2].size)
    return header.array() + streams[0] + streams[1] + streams[2]
  }

  private fun rejected(code: String, detail: String? = null, out: File, block: () -> Unit) {
    try {
      block()
      fail("expected $code")
    } catch (e: HotBundleRejected) {
      assertEquals(e.message, code, e.code)
      if (detail != null) assertTrue(e.message, e.message!!.contains(detail))
    }
    assertFalse("a refused patch leaves no output", out.exists())
  }

  @Test fun p0_2_onlyOneLeadingZeroProgressTripleIsAllowed() {
    val old = bundleBytes("zp", 64)
    val new = "literal!".toByteArray()
    val base = tmp.newFile().apply { writeBytes(old) }
    val out = File(tmp.root, "out")
    // What hpdiff itself emits: a leading seek-only triple, then literal bytes.
    HotBundleDelta.apply(base, raw(old, new, varints(0, 0, zz(10), 0, 8, 0), extra = new), out, sha256Hex(new), 8)
    assertArrayEquals(new, out.readBytes())
    rejected("PATCH_CORRUPT", "zero-progress", out) {
      HotBundleDelta.apply(base, raw(old, new, varints(0, 0, 0, 0, 0, 0, 0, 8, 0), extra = new), out, sha256Hex(new), 8)
    }
    // A zero-progress triple in the middle (after real output) is refused too.
    rejected("PATCH_CORRUPT", "zero-progress", out) {
      HotBundleDelta.apply(base, raw(old, new, varints(0, 4, 0, 0, 0, 0, 0, 4, 0), extra = new), out, sha256Hex(new), 8)
    }
  }

  @Test fun p0_2_millionsOfZeroProgressTriplesAreRefusedFastWithoutBuffering() {
    val old = bundleBytes("bomb", 4096)
    val new = bundleBytes("bomb-new", 4096)
    val base = tmp.newFile().apply { writeBytes(old) }
    val out = File(tmp.root, "out")
    // 8 MB of `0,0,0` triples deflate to a few KB; the old code inflated all of it before looking.
    val bomb = ByteArray(8 * 1024 * 1024)
    val patch = raw(old, new, bomb + varints(0, 4096, 0), extra = new)
    assertTrue("the bomb is small on the wire: ${patch.size}", patch.size < 64 * 1024)
    val started = System.nanoTime()
    // Refused within the first 64 KiB window (cap) or at the second triple, whichever comes first.
    rejected("PATCH_CORRUPT", null, out) { HotBundleDelta.apply(base, patch, out, sha256Hex(new), new.size.toLong()) }
    assertTrue("refused early, not after inflating 8 MB", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
    // Even progress-making triples cannot exceed the ctrl cap (4 * newSize + 64): 1-byte triples with
    // padded (non-minimal) varints cost 6 bytes per output byte and are refused while streaming.
    val chatty = ByteArrayOutputStream()
    repeat(new.size) { chatty.write(byteArrayOf(0x00, 0x81.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00, 0x00)) }
    rejected("PATCH_CORRUPT", "ctrl stream too large", out) {
      HotBundleDelta.apply(base, raw(old, new, chatty.toByteArray(), extra = new), out, sha256Hex(new), new.size.toLong())
    }
  }

  @Test fun p0_2_ctrlCapIsTightAndAbsolute() {
    assertEquals(64L + 4, HotBundleDelta.ctrlCap(1))
    assertEquals(16L * 1024 * 1024, HotBundleDelta.MAX_CTRL_BYTES)
    assertEquals(HotBundleDelta.MAX_CTRL_BYTES, HotBundleDelta.ctrlCap(HotBundleManifest.MAX_BUNDLE_BYTES))
  }

  @Test fun p0_2_bytesAfterAnyZlibTrailerAreRefused() {
    val old = bundleBytes("tail", 5000)
    val new = old.copyOfRange(0, 100) + "edit".toByteArray() + old.copyOfRange(100, 5000)
    val base = tmp.newFile().apply { writeBytes(old) }
    val out = File(tmp.root, "out")
    val ctrl = varints(100, 4, 0, 4900, 0, 0)
    val diff = ByteArray(5000)
    HotBundleDelta.apply(base, raw(old, new, ctrl, diff, "edit".toByteArray()), out, sha256Hex(new), new.size.toLong())
    assertArrayEquals(new, out.readBytes())
    for (stream in 0..2) {
      val tails = MutableList(3) { ByteArray(0) }.also { it[stream] = byteArrayOf(0, 'j'.code.toByte(), 'u'.code.toByte()) }
      rejected("PATCH_CORRUPT", "trailing bytes", out) {
        HotBundleDelta.apply(base, raw(old, new, ctrl, diff, "edit".toByteArray(), tails), out, sha256Hex(new), new.size.toLong())
      }
    }
    // Streams that hold more than the triples consume are refused as well (no silent leftovers).
    rejected("PATCH_CORRUPT", "length", out) {
      HotBundleDelta.apply(base, raw(old, new, ctrl, diff + 1, "edit".toByteArray()), out, sha256Hex(new), new.size.toLong())
    }
  }

  @Test fun p0_2_oversizedBaseInTheHeaderIsRefusedBeforeAnyIo() {
    val old = bundleBytes("o", 100)
    val new = bundleBytes("n", 100)
    val patch = raw(old, new, varints(0, 100, 0), extra = new, oldSize = HotBundleManifest.MAX_BUNDLE_BYTES + 1)
    try {
      HotBundleDelta.header(patch)
      fail("oversized base accepted")
    } catch (e: HotBundleRejected) {
      assertEquals("PATCH_CORRUPT", e.code)
      assertTrue(e.message, e.message!!.contains("sizes"))
    }
  }

  @Test fun p0_2_largeRoundTripStreamsThroughSmallWindows() {
    // Larger than the 64 KiB windows in every stream: exercises refills across triple boundaries.
    val old = ByteArray(300_000) { (it * 7 + 3).toByte() }
    val new = old.copyOfRange(0, 150_001) + ByteArray(70_000) { (it % 251).toByte() } + old.copyOfRange(150_001, 300_000)
    val patch = TestHpd.encode(old, new, listOf(TestHpd.Triple3(150_001, 70_000, 0), TestHpd.Triple3(149_999, 0, 0)))
    val out = File(tmp.root, "big")
    HotBundleDelta.apply(tmp.newFile().apply { writeBytes(old) }, patch, out, sha256Hex(new), new.size.toLong())
    assertArrayEquals(new, out.readBytes())
  }

  // ------------------------------------------------------------------- P0-3: warm without mmap

  @Test fun p0_3_warmerFailuresAreCatchableIoExceptions() {
    try {
      SequentialReadPageCacheWarmer.warm(File(tmp.root, "missing.hbc"))
      fail("missing file warmed")
    } catch (_: IOException) {
    }
    val file = tmp.newFile().apply { writeBytes(ByteArray(200_000) { it.toByte() }) }
    assertEquals(200_000L, SequentialReadPageCacheWarmer.warm(file))
    // A file that shrank since it was listed is simply read to its new end (no SIGBUS path exists).
    file.writeBytes(ByteArray(10))
    assertEquals(10L, SequentialReadPageCacheWarmer.warm(file))
  }

  @Test fun p0_3_neitherTheWarmerNorTheDeltaMapsFiles() {
    val sources = File("src/main/java/org/agentos/agent/bridge/hotbundle")
    for (name in listOf("HotBundlePrewarmer.kt", "HotBundleDelta.kt")) {
      val code = File(sources, name).readText().lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
      assertFalse("$name maps a file", code.contains(".map(FileChannel") || code.contains("MappedByteBuffer") || code.contains(".load()"))
    }
  }

  // ------------------------------------------------------------- P1-7: snapshot rewrite atomicity

  @Test fun p1_7_aFailedCompactionRenameKeepsWritingToTheRealLog() {
    val file = File(tmp.root, "hot_cut/state.kv")
    var renameWorks = false
    val store = HotCutStateSnapshot(file, 256) { temp, target -> renameWorks && temp.renameTo(target) }
    val v = "v".repeat(100)
    store.putString("k1", v)
    store.putString("k2", v)
    try {
      store.putString("k3", v) // does not fit: compaction, whose rename fails
      fail("compaction rename failure swallowed")
    } catch (e: IllegalStateException) {
      assertTrue(e.message, e.message!!.contains("cannot replace"))
    }
    assertNull("the refused value is not visible", store.getString("k3"))
    assertFalse("no temp file left behind", File(file.parentFile, "state.kv.compact").exists())
    // Still writing to the mapped real log (the old code had switched to the orphaned temp mapping).
    store.putString("k4", "small")
    assertEquals(listOf("k1", "k2", "k4"), HotCutStateSnapshot(file).keys().sorted())
    // A remove whose tombstone cannot be written keeps memory equal to disk.
    try { store.remove("k1"); store.putString("k5", v); fail("expected another failing compaction") } catch (_: IllegalStateException) {}
    val reopened = HotCutStateSnapshot(file)
    assertEquals(store.keys().sorted(), reopened.keys().sorted())
    // Once renames work again, compaction proceeds and everything survives a reopen.
    renameWorks = true
    store.putString("k5", v)
    assertEquals(v, HotCutStateSnapshot(file).getString("k5"))
    assertEquals("small", HotCutStateSnapshot(file).getString("k4"))
  }

  @Test fun p1_7_aFailedClearKeepsTheValues() {
    val file = File(tmp.root, "state.kv")
    val store = HotCutStateSnapshot(file) { _, _ -> false }
    store.putString("draft/s", "keep me")
    try { store.clear(); fail("clear with a failing rename succeeded") } catch (_: IllegalStateException) {}
    assertEquals("keep me", store.getString("draft/s"))
    assertEquals("keep me", HotCutStateSnapshot(file).getString("draft/s"))
  }

  // ------------------------------------------------------------- P1-8: slot install and staging

  private val signer = TestSigner()
  private var now = 2_000_000L

  private fun commit(m: HotBundleSlotManager, buildId: String) {
    now += 10
    val plan = m.resolveForLaunch()
    assertEquals(buildId, plan.buildId)
    assertTrue(m.commitReady(buildId) is CommitResult.Committed)
  }

  @Test fun p1_8_aFailedInstallRenamePutsThePreviousSlotBack() {
    var failInstall = false
    val m = HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { now },
      rename = { from, to -> if (failInstall && from.name.startsWith(".incoming-")) false else from.renameTo(to) })
    val b1 = bundleBytes("b1"); val b2 = bundleBytes("b2"); val b3 = bundleBytes("b3")
    assertTrue(m.stage(signer.envelope("b1", b1, 1), b1.stream()) is StageResult.Staged)
    commit(m, "b1")
    val staged = m.stage(signer.envelope("b2", b2, 2), b2.stream()) as StageResult.Staged
    val dir = File(m.root, staged.slot.dirName!!)
    failInstall = true
    val result = m.stage(signer.envelope("b3", b3, 3), b3.stream())
    assertTrue("$result", result is StageResult.Rejected)
    // The pending b2 slot is back in place, intact, and still what the state points at.
    assertArrayEquals(b2, File(dir, HotBundleManifest.BUNDLE_FILE).readBytes())
    assertFalse(File(m.root, "${staged.slot.dirName}.old").exists())
    assertEquals(staged.slot, m.state().pending)
    failInstall = false
    now += 10
    val plan = m.resolveForLaunch()
    assertEquals("b2", plan.buildId)
    assertTrue(plan.trial)
  }

  @Test fun p1_8_baseLayersComeFromTheActiveSlotFirst() {
    val m = HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { now })
    val vendor = bundleBytes("vendor", 9_000)
    val app1 = bundleBytes("app-1", 5_000)
    val app3 = app1.copyOfRange(0, 2000) + "fix".toByteArray() + app1.copyOfRange(2000, 5000)
    fun full(id: String, index: Long) = m.stageSplit(signer.sign(signer.splitPayload(id, vendor, app1, rollbackIndex = index)),
      tmp.newFolder().apply { File(this, "vendor.hbc").writeBytes(vendor); File(this, "app.hbc").writeBytes(app1) })
    assertTrue(full("b1", 1) is StageResult.Staged); commit(m, "b1")
    val second = full("b2", 2) as StageResult.Staged; commit(m, "b2")
    assertEquals(second.slot, m.state().active)
    // The inactive slot's copy of the base layer goes bad (same size, its manifest still verifies).
    val inactive = File(m.root, second.slot.other.dirName!!)
    File(inactive, "app.hbc").let { f -> f.writeBytes(f.readBytes().also { it[10] = (it[10] + 1).toByte() }) }
    val patch = TestHpd.encode(app1, app3, listOf(TestHpd.Triple3(2000, 3, 0), TestHpd.Triple3(3000, 0, 0)))
    val envelope = signer.sign(signer.splitPayload("b3", vendor, app3, rollbackIndex = 3,
      patches = listOf(reuseEntry("vendor.hbc", "b2", vendor), hpdPatchEntry("app.hbc", "b2", app1, patch))))
    val source = tmp.newFolder().apply { File(this, "app.hbc" + HotBundleManifest.PATCH_SUFFIX).writeBytes(patch) }
    val result = m.stageSplit(envelope, source)
    assertTrue("patched against the active slot's base: $result", result is StageResult.Staged)
  }

  @Test fun p1_8_stagingsAreSerialisedPerRoot() {
    val firstInside = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val sealCalls = AtomicInteger()
    val verity = object : FsVerity {
      override fun enable(file: File): String? = null
      override fun digest(file: File): String? {
        if (sealCalls.incrementAndGet() == 1) { firstInside.countDown(); releaseFirst.await(5, TimeUnit.SECONDS) }
        return null
      }
    }
    val root = File(tmp.root, "hot_slots")
    val m = HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { now }, verity)
    val other = HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { now }, verity) // a second instance, same root
    val b1 = bundleBytes("s1"); val b2 = bundleBytes("s2")
    val pool = Executors.newFixedThreadPool(2)
    try {
      val first = pool.submit<StageResult> { m.stage(signer.envelope("s1", b1, 1), b1.stream()) }
      assertTrue(firstInside.await(5, TimeUnit.SECONDS))
      val second = pool.submit<StageResult> { other.stage(signer.envelope("s2", b2, 2), b2.stream()) }
      Thread.sleep(200)
      assertEquals("the second staging waits for the first one's whole pipeline", 1, sealCalls.get())
      assertFalse(second.isDone)
      releaseFirst.countDown()
      assertTrue(first.get(5, TimeUnit.SECONDS) is StageResult.Staged)
      assertTrue(second.get(5, TimeUnit.SECONDS) is StageResult.Staged)
      assertEquals(2, sealCalls.get())
    } finally {
      releaseFirst.countDown()
      pool.shutdownNow()
    }
  }

  // ------------------------------------------------------------- P1-5: quiesce emitter ownership

  @Test fun p1_5_anOldModuleNeverClearsTheNewRuntimesEmitter() {
    val old = HotBundleRuntime.QuiesceEmitter { _, _ -> }
    val new = HotBundleRuntime.QuiesceEmitter { _, _ -> }
    try {
      HotBundleRuntime.listenQuiesce(old)
      // host.reload(): the new runtime subscribes before the old module's OnDestroy runs.
      HotBundleRuntime.listenQuiesce(new)
      assertFalse(HotBundleRuntime.releaseQuiesceEmitter(old))
      assertTrue(HotBundleRuntime.quiesceEmitter.get() === new)
      assertFalse(HotBundleRuntime.releaseQuiesceEmitter(null))
      assertTrue(HotBundleRuntime.releaseQuiesceEmitter(new))
      assertNull(HotBundleRuntime.quiesceEmitter.get())
    } finally {
      HotBundleRuntime.quiesceEmitter.set(null)
    }
  }

  @Test fun p1_5_theBarrierPassesAWallClockDeadline() {
    var deadline = 0L
    lateinit var b: HotCutAnimationBarrier
    b = HotCutAnimationBarrier({ t, d -> deadline = d; b.onQuiesced(t, 0, 0, false) }, timeoutMs = 250, wallClock = { 1_000L })
    assertTrue(b.quiesce() is HotCutAnimationBarrier.Result.Skipped)
    assertEquals(1_250L, deadline)
  }

  // ------------------------------------------------------- P2: rollback / failed reload bookkeeping

  private fun cutFixture(reload: (LaunchPlan) -> Unit): Triple<HotBundleSlotManager, SurfaceLazyInvalidationRegistry, HotCutCoordinator> {
    val m = HotBundleSlotManager(File(tmp.root, "cut_slots"), HotBundleVerifier(signer.trust), { now })
    val surfaces = SurfaceLazyInvalidationRegistry().apply { register("chat", true); register("card", false) }
    lateinit var barrier: HotCutAnimationBarrier
    barrier = HotCutAnimationBarrier({ t, _ -> barrier.onQuiesced(t, 0, 0, false) })
    val c1 = bundleBytes("c1"); val c2 = bundleBytes("c2")
    assertTrue(m.stage(signer.envelope("c1", c1, 1), c1.stream()) is StageResult.Staged)
    commit(m, "c1")
    assertTrue(m.stage(signer.envelope("c2", c2, 2), c2.stream()) is StageResult.Staged)
    return Triple(m, surfaces, HotCutCoordinator(m, barrier, surfaces, null, null, reload, { now }))
  }

  @Test fun p2_rollbackDropsTheTimelineSoALateFrameRecordsNothing() {
    val (_, _, coordinator) = cutFixture {}
    assertTrue(coordinator.hotCut() is HotCutCoordinator.Outcome.Started)
    assertNotNull(coordinator.timeline)
    coordinator.onRolledBack()
    assertNull(coordinator.timeline)
    coordinator.onCommitReady()
    coordinator.onFirstFrame()
    assertNull(coordinator.timeline)
  }

  @Test fun p2_aReloadThatThrowsUndoesTheCutBookkeeping() {
    val (_, surfaces, coordinator) = cutFixture { throw IllegalStateException("host gone") }
    try { coordinator.hotCut(); fail("reload failure swallowed") } catch (_: IllegalStateException) {}
    assertNull(coordinator.timeline)
    assertTrue("the detached card recreates on wake", surfaces.onWake("card"))
    assertFalse(surfaces.isDirty("chat"))
  }

  @Test fun p2_surfacesWokenDuringAnAbandonedCutAreRecreatedAgain() {
    val r = SurfaceLazyInvalidationRegistry()
    r.register("chat", true); r.register("card", false); r.register("idle", false)
    val cut = r.beginCut()
    // While the cut is in flight the card comes back and is recreated (possibly on the new bundle).
    assertTrue(r.onWake("card"))
    r.abortCut(cut)
    assertTrue("built during the abandoned cut: stale", r.isDirty("card"))
    assertTrue(r.onWake("card"))
    assertFalse(r.onWake("card"))
    assertFalse("only marked, never recreated: still valid", r.isDirty("idle"))
    assertFalse(r.isDirty("chat"))
    // A completed cut does not taint surfaces woken during it.
    val next = r.beginCut()
    assertTrue(r.onWake("idle"))
    r.completeCut(next)
    assertFalse(r.isDirty("idle"))
  }
}
