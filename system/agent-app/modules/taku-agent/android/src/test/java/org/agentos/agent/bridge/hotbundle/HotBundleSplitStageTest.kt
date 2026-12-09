package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Split (vendor.hbc + app.hbc, manifest v2) staging through the background prewarmer: full layers,
 * HPD1 patches against a committed slot, `reuse` of an unchanged vendor (hard link, seal kept), page-cache
 * warming, and every refusal (damaged patch, digest mismatch, missing base, layout mix-ups, no loader).
 */
class HotBundleSplitStageTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private var now = 1_000_000L
  private val sameThread = Executor { it.run() }
  private val warmed = ArrayList<String>()
  private val warmer = PageCacheWarmer { file -> warmed += file.name; file.length() }

  private fun manager(
    root: File = File(tmp.root, "hot_slots"),
    trust: TrustAnchors = signer.trust,
    verity: FsVerity = FsVerity.Unsupported,
    split: Boolean = true,
  ) = HotBundleSlotManager(root, HotBundleVerifier(trust), { now }, verity, {}, splitSupported = { split })

  private fun source(vararg files: Pair<String, ByteArray>): File = tmp.newFolder().apply {
    files.forEach { (name, bytes) -> File(this, name).writeBytes(bytes) }
  }

  private val vendor = bundleBytes("vendor", 12_000)
  private val app1 = bundleBytes("app-1", 6_000)
  private val app2 = app1.copyOfRange(0, 3000) + "dismiss".toByteArray() + app1.copyOfRange(3000, 6000)

  /** Stages build 1 in full, launches it and commits its first frame. */
  private fun HotBundleSlotManager.shipBase(): Slot {
    val staged = stageSplit(signer.sign(signer.splitPayload("b1", vendor, app1)), source("vendor.hbc" to vendor, "app.hbc" to app1))
    assertTrue("$staged", staged is StageResult.Staged)
    now += 10
    val plan = resolveForLaunch()
    assertTrue(plan.trial && plan.split)
    assertTrue(commitReady("b1") is CommitResult.Committed)
    return plan.slot
  }

  private fun deltaEnvelope(patch: ByteArray, appSha: String = sha256Hex(app2), base: ByteArray = app1) = signer.sign(
    signer.splitPayload("b2", vendor, app2, rollbackIndex = 2, appSha = appSha,
      patches = listOf(reuseEntry("vendor.hbc", "b1", vendor), hpdPatchEntry("app.hbc", "b1", base, patch))),
  )

  @Test fun fullSplitBuildLaunchesVendorThenAppAndNeverAsASingleFile() {
    val m = manager()
    val slot = m.shipBase()
    val plan = m.resolveForLaunch()
    assertEquals(slot, plan.slot)
    assertNull("split slots never go through the single-file seam", plan.bundlePath)
    assertEquals(listOf("vendor.hbc", "app.hbc"), plan.layers.map { File(it).name })
    assertTrue(plan.layers.all { File(it).parentFile.name == slot.dirName })
  }

  @Test fun prewarmerRebuildsAKilobytePatchReusesVendorAndWarmsBothLayers() {
    val m = manager()
    val baseSlot = m.shipBase()
    val patch = TestHpd.encode(app1, app2, listOf(TestHpd.Triple3(3000, 7, 0), TestHpd.Triple3(3000, 0, 0)))
    assertTrue("patch is tiny next to the layer: ${patch.size}", patch.size < 600)
    val prewarmer = HotBundlePrewarmer(m, sameThread, warmer)
    var report: HotBundlePrewarmer.Report? = null
    prewarmer.prewarmSplit(deltaEnvelope(patch), source("app.hbc.hpd1" to patch)) { report = it }
    val staged = report!!.result
    assertTrue("$staged", staged is StageResult.Staged)
    val newSlot = (staged as StageResult.Staged).slot
    assertEquals(baseSlot.other, newSlot)
    val files = m.slotFiles(newSlot)
    assertEquals(listOf("vendor.hbc", "app.hbc"), files.map { it.name })
    assertEquals(sha256Hex(app2), sha256Hex(files[1].readBytes()))
    // reuse = a hard link to the committed vendor: same inode, so a sealed vendor stays sealed.
    assertTrue(Files.isSameFile(files[0].toPath(), File(File(m.root, baseSlot.dirName!!), "vendor.hbc").toPath()))
    assertEquals(listOf("vendor.hbc", "app.hbc"), warmed)
    assertEquals((vendor.size + app2.size).toLong(), report!!.warmedBytes)
    assertEquals(newSlot, m.state().pending)
    // The patched build goes through the M1.1 TRIAL → commit protocol unchanged.
    now += 10
    val plan = m.resolveForLaunch()
    assertTrue(plan.trial)
    assertEquals("b2", plan.buildId)
    assertEquals(newSlot, plan.slot)
  }

  @Test fun pythonSignedDeltaFixtureStagesOnTheKotlinSide() {
    val dir = resourceDir("python-split")
    val m = manager(trust = TrustAnchors.parse(File(dir, "trust.json").readText()))
    val base = m.stageSplit(File(dir, "base/manifest.json").readBytes(), File(dir, "base"))
    assertTrue("$base", base is StageResult.Staged)
    now += 10
    m.resolveForLaunch()
    assertTrue(m.commitReady("py-split-1") is CommitResult.Committed)
    val delta = m.stageSplit(File(dir, "delta/manifest.json").readBytes(), File(dir, "delta"))
    assertTrue("$delta", delta is StageResult.Staged)
    val app = m.slotFiles((delta as StageResult.Staged).slot)[1]
    assertEquals(File(dir, "app2.sha256").readText().trim(), sha256Hex(app.readBytes()))
  }

  @Test fun damagedPatchIsRefusedByItsSignedDigestAndLeavesNothingBehind() {
    val m = manager()
    m.shipBase()
    val patch = TestHpd.simple(app1, app2)
    val damaged = patch.copyOf().also { it[it.size - 2] = (it[it.size - 2].toInt() xor 1).toByte() }
    val result = m.stageSplit(deltaEnvelope(patch), source("app.hbc.hpd1" to damaged))
    assertEquals("PATCH_SHA_MISMATCH", (result as StageResult.Rejected).code)
    assertNull(m.state().pending)
    assertFalse(m.root.listFiles()!!.any { it.name.startsWith(".incoming-") })
    // Truncated download: the signed size already disagrees.
    assertEquals("PATCH_SIZE_MISMATCH", (m.stageSplit(deltaEnvelope(patch), source("app.hbc.hpd1" to patch.copyOf(patch.size - 5))) as StageResult.Rejected).code)
  }

  @Test fun patchThatBuildsAnythingButTheSignedLayerIsRefused() {
    val m = manager()
    m.shipBase()
    val patch = TestHpd.simple(app1, app2)
    // The manifest signs a different app digest than the patch builds.
    val wrong = sha256Hex(app1 + 1)
    assertEquals("PATCH_TARGET_MISMATCH", (m.stageSplit(deltaEnvelope(patch, appSha = wrong), source("app.hbc.hpd1" to patch)) as StageResult.Rejected).code)
    // A full layer whose bytes differ from the signed digest.
    val full = m.stageSplit(signer.sign(signer.splitPayload("b3", vendor, app2, rollbackIndex = 3, appSha = wrong)), source("vendor.hbc" to vendor, "app.hbc" to app2))
    assertEquals("SHA_MISMATCH", (full as StageResult.Rejected).code)
    assertNull(m.state().pending)
  }

  @Test fun patchWithoutItsBaseOnThePhoneIsRefused() {
    val m = manager()
    val patch = TestHpd.simple(app1, app2)
    assertEquals("BASE_MISSING", (m.stageSplit(deltaEnvelope(patch), source("app.hbc.hpd1" to patch)) as StageResult.Rejected).code)
    // Neither the full layer nor a patch for it.
    val bare = signer.sign(signer.splitPayload("b4", vendor, app2))
    assertEquals("MISSING_BUNDLE", (m.stageSplit(bare, source("vendor.hbc" to vendor)) as StageResult.Rejected).code)
  }

  @Test fun layoutsCannotBeMixedUpAndLayerOrderIsSigned() {
    val m = manager()
    val single = bundleBytes("single")
    assertEquals("LAYOUT_MISMATCH", (m.stageSplit(signer.envelope("s1", single), source("index.android.bundle" to single)) as StageResult.Rejected).code)
    assertEquals("LAYOUT_MISMATCH", (m.stage(signer.sign(signer.splitPayload("b1", vendor, app1)), app1.stream()) as StageResult.Rejected).code)
    val swapped = signer.sign(signer.splitPayload("b5", vendor, app1, layerOrder = listOf("app.hbc", "vendor.hbc")))
    assertEquals("MALFORMED", (m.stageSplit(swapped, source("vendor.hbc" to vendor, "app.hbc" to app1)) as StageResult.Rejected).code)
    // `reuse` must name the very file the layer is.
    val lyingReuse = signer.sign(signer.splitPayload("b6", vendor, app1, patches = listOf(reuseEntry("vendor.hbc", "b1", app1))))
    assertEquals("MALFORMED", (m.stageSplit(lyingReuse, source("app.hbc" to app1)) as StageResult.Rejected).code)
  }

  @Test fun withoutTheSplitLoaderSplitSlotsFallBackWithoutQuarantine() {
    val root = File(tmp.root, "hot_slots")
    manager(root).shipBase()
    val noLoader = manager(root, split = false)
    val before = noLoader.state()
    val plan = noLoader.resolveForLaunch()
    assertEquals(Slot.BUILTIN, plan.slot)
    assertEquals("split-unsupported", plan.reason)
    assertTrue(noLoader.quarantined().isEmpty())
    assertEquals("slots untouched", before.active, noLoader.state().active)
    assertNull(noLoader.state().launch)
    // A pending split build is not promoted by a process that could not run it either.
    val pending = noLoader.stageSplit(signer.sign(signer.splitPayload("b2", vendor, app2, rollbackIndex = 2)), source("vendor.hbc" to vendor, "app.hbc" to app2))
    assertTrue(pending is StageResult.Staged)
    noLoader.resolveForLaunch()
    assertEquals((pending as StageResult.Staged).slot, noLoader.state().pending)
    // A process with the loader picks the pending build up as usual.
    val next = manager(root).resolveForLaunch()
    assertTrue(next.split && next.trial)
    assertEquals("b2", next.buildId)
  }

  @Test fun sealedLayersSkipRehashingAndTamperedUnsealedLayersAreCaught() {
    val verity = FakeVerity()
    val m = manager(verity = verity)
    val slot = m.shipBase()
    val record = m.state().slots[slot]!!
    assertNotNull(record.verityOf("vendor.hbc"))
    assertNotNull(record.verityOf("app.hbc"))
    // Without fs-verity a flipped byte in the app layer fails the launch check and falls back.
    val plain = manager(File(tmp.root, "plain"))
    val plainSlot = plain.shipBase()
    val app = File(File(plain.root, plainSlot.dirName!!), "app.hbc")
    app.writeBytes(app.readBytes().also { it[50] = (it[50].toInt() xor 1).toByte() })
    assertEquals(Slot.BUILTIN, plain.resolveForLaunch().slot)
  }

  @Test fun failedWarmIsOnlyAnOptimisationMiss() {
    val m = manager()
    val prewarmer = HotBundlePrewarmer(m, sameThread, { throw java.io.IOException("EIO") })
    val report = prewarmer.runNow { m.stageSplit(signer.sign(signer.splitPayload("b1", vendor, app1)), source("vendor.hbc" to vendor, "app.hbc" to app1)) }
    assertTrue(report.result is StageResult.Staged)
    assertEquals(0, report.warmedFiles)
  }

  @Test fun sequentialWarmerReadsTheWholeFile() {
    val file = tmp.newFile().apply { writeBytes(ByteArray(3 * 65536 + 7) { it.toByte() }) }
    assertEquals(file.length(), SequentialReadPageCacheWarmer.warm(file))
    assertEquals(0L, SequentialReadPageCacheWarmer.warm(tmp.newFile()))
  }
}
