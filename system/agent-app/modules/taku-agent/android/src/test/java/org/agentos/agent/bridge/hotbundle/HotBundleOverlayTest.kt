package org.agentos.agent.bridge.hotbundle

import com.facebook.react.bridge.JSBundleLoaderDelegate
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A v3 (overlay) payload: vendor -> overlay -> app, vendor/app reused from [base]. */
fun TestSigner.overlayPayload(
  buildId: String,
  base: String,
  vendor: ByteArray,
  overlay: ByteArray,
  app: ByteArray,
  rollbackIndex: Long = 2,
  patches: List<JSONObject> = listOf(reuseEntry("vendor.hbc", base, vendor), reuseEntry("app.hbc", base, app)),
  layerOrder: List<String> = HotBundleManifest.OVERLAY_FILES,
  layout: String = HotBundleManifest.LAYOUT_OVERLAY,
  schema: String = HotBundleManifest.PAYLOAD_SCHEMA_V3,
  baseBuildId: String? = base,
): String {
  val bytes = mapOf("vendor.hbc" to vendor, "overlay.hbc" to overlay, "app.hbc" to app)
  val layers = JSONArray()
  for (name in layerOrder) layers.put(JSONObject().put("file", name).put("sha256", sha256Hex(bytes.getValue(name))).put("size", bytes.getValue(name).size))
  return JSONObject()
    .put("schema", schema).put("buildId", buildId).put("rollbackIndex", rollbackIndex).put("minAbi", 1).put("createdAt", 1_800_000_000L)
    .put("layout", layout).put("layers", layers).put("patches", JSONArray(patches))
    .apply { if (baseBuildId != null) put("baseBuildId", baseBuildId) }
    .toString()
}

/** W2 PR-1/PR-2 on the phone: manifest v3, overlay staging + lineage, load order, cached verification, one-fsync arm. */
class HotBundleOverlayTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private var now = 2_000_000L
  private val verifier get() = HotBundleVerifier(signer.trust)

  private fun manager(verity: FsVerity = FsVerity.Unsupported) =
    HotBundleSlotManager(File(tmp.root, "hot_slots"), verifier, { now }, verity, {}, splitSupported = { true })

  private fun source(vararg files: Pair<String, ByteArray>): File = tmp.newFolder().apply {
    files.forEach { (name, bytes) -> File(this, name).writeBytes(bytes) }
  }

  private val vendor = bundleBytes("vendor", 9_000)
  private val app = bundleBytes("app", 5_000)
  private val overlay1 = bundleBytes("overlay-1", 700)
  private val overlay2 = bundleBytes("overlay-2", 900)

  private fun HotBundleSlotManager.shipBase(id: String = "b1"): Slot {
    val staged = stageSplit(signer.sign(signer.splitPayload(id, vendor, app)), source("vendor.hbc" to vendor, "app.hbc" to app))
    assertTrue("$staged", staged is StageResult.Staged)
    now += 10
    val plan = resolveForLaunch()
    assertTrue(commitReady(id) is CommitResult.Committed)
    return plan.slot
  }

  private fun HotBundleSlotManager.stageOverlay(id: String, overlay: ByteArray, base: String = "b1", index: Long = 2): StageResult =
    stageSplit(signer.sign(signer.overlayPayload(id, base, vendor, overlay, app, rollbackIndex = index)), source("overlay.hbc" to overlay))

  // ---------------------------------------------------------------------------------------- manifest v3

  @Test fun v3ManifestParsesWithItsBaseAndLoadOrder() {
    val m = verifier.verifyEnvelope(signer.sign(signer.overlayPayload("o1", "b1", vendor, overlay1, app)))
    assertTrue(m.split && m.overlay)
    assertEquals("b1", m.baseBuildId)
    assertEquals("b1", m.lineage)
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), m.files.map { it.name })
    assertEquals(listOf("reuse", "reuse"), m.patches.map { it.codec })
    assertEquals((vendor.size + overlay1.size + app.size).toLong(), m.size)
    // v2 stays v2: its lineage is itself.
    val v2 = verifier.verifyEnvelope(signer.sign(signer.splitPayload("b1", vendor, app)))
    assertEquals("b1", v2.lineage)
    assertNull(v2.baseBuildId)
    assertFalse(v2.overlay)
  }

  @Test fun malformedV3ManifestsAreRefused() {
    val hpd = hpdPatchEntry("app.hbc", "b1", app, ByteArray(200))
    val cases = mapOf(
      "hpd1 in v3" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, patches = listOf(reuseEntry("vendor.hbc", "b1", vendor), hpd)),
      "patch for the overlay" to signer.overlayPayload("o1", "b1", vendor, overlay1, app,
        patches = listOf(reuseEntry("vendor.hbc", "b1", vendor), reuseEntry("overlay.hbc", "b1", overlay1))),
      "patch from another base" to signer.overlayPayload("o1", "b1", vendor, overlay1, app,
        patches = listOf(reuseEntry("vendor.hbc", "b9", vendor), reuseEntry("app.hbc", "b1", app))),
      "no baseBuildId" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, baseBuildId = null),
      "own base" to signer.overlayPayload("o1", "o1", vendor, overlay1, app,
        patches = listOf(reuseEntry("vendor.hbc", "o1", vendor), reuseEntry("app.hbc", "o1", app))),
      "app before overlay" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, layerOrder = listOf("vendor.hbc", "app.hbc", "overlay.hbc")),
      "two layers" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, layerOrder = listOf("vendor.hbc", "app.hbc")),
      "v3 with the v2 layout" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, layout = HotBundleManifest.LAYOUT_SPLIT),
      "v2 with the v3 layout" to signer.overlayPayload("o1", "b1", vendor, overlay1, app, schema = HotBundleManifest.PAYLOAD_SCHEMA_V2),
    )
    for ((label, payload) in cases) {
      try {
        verifier.verifyEnvelope(signer.sign(payload))
        fail("$label was accepted")
      } catch (e: HotBundleRejected) {
        assertEquals(label, "MALFORMED", e.code)
      }
    }
  }

  // ------------------------------------------------------------------------------------------- staging

  @Test fun overlayStagesFromTheOverlayAloneReusingTheBaseLayersAndLaunchesVendorOverlayApp() {
    val m = manager()
    val baseSlot = m.shipBase()
    val staged = m.stageOverlay("o1", overlay1)
    assertTrue("$staged", staged is StageResult.Staged)
    val slot = (staged as StageResult.Staged).slot
    assertEquals(baseSlot.other, slot)
    val dir = File(m.root, slot.dirName!!)
    for (name in listOf("vendor.hbc", "app.hbc")) {
      assertTrue("$name is a hard link of the base's", Files.isSameFile(File(dir, name).toPath(), File(File(m.root, baseSlot.dirName!!), name).toPath()))
    }
    assertTrue(File(dir, "overlay.hbc").readBytes().contentEquals(overlay1))
    now += 10
    val plan = m.resolveForLaunch()
    assertTrue(plan.trial && plan.split)
    assertNull(plan.bundlePath)
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), plan.layers.map { File(it).name })
    assertEquals("split-hbc-overlay", m.statusJson(plan).getJSONObject("plan").getString("layout"))
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), m.slotFiles(slot).map { it.name })
    assertTrue(m.commitReady("o1") is CommitResult.Committed)
  }

  @Test fun overlaysStayCumulativeOnOneBaseTakingTheBaseLayersFromTheRunningOverlaySlot() {
    val m = manager()
    m.shipBase()
    assertTrue(m.stageOverlay("o1", overlay1) is StageResult.Staged)
    now += 10
    val first = m.resolveForLaunch()
    assertTrue(m.commitReady("o1") is CommitResult.Committed)
    // The next overlay replaces the base's slot (the inactive one); the base layers come from o1's slot.
    val staged = m.stageOverlay("o2", overlay2, index = 3)
    assertTrue("$staged", staged is StageResult.Staged)
    assertEquals(first.slot.other, (staged as StageResult.Staged).slot)
    now += 10
    val plan = m.resolveForLaunch()
    assertEquals("o2", plan.buildId)
    assertTrue(File(plan.layers[1]).readBytes().contentEquals(overlay2))
  }

  @Test fun anOverlayForAnotherBaseIsRefusedEvenWhenTheBytesMatch() {
    val m = manager()
    m.shipBase("b1")
    // Same vendor/app bytes, but signed as an overlay on build b9: the slot is b1's lineage, not b9's.
    val wrong = m.stageOverlay("o1", overlay1, base = "b9")
    assertEquals("BASE_MISMATCH", (wrong as StageResult.Rejected).code)
    assertNull(m.state().pending)
    // No slot holds the base at all.
    val fresh = HotBundleSlotManager(File(tmp.root, "other"), verifier, { now }, splitSupported = { true })
    assertEquals("BASE_MISSING", (fresh.stageOverlay("o1", overlay1) as StageResult.Rejected).code)
    // A full delivery of all three layers needs no base (a phone that never had b1).
    val full = fresh.stageSplit(signer.sign(signer.overlayPayload("o1", "b1", vendor, overlay1, app)),
      source("vendor.hbc" to vendor, "overlay.hbc" to overlay1, "app.hbc" to app))
    assertTrue("$full", full is StageResult.Staged)
  }

  @Test fun aDamagedOverlayOrAStrayOverlayFileIsRefused() {
    val m = manager()
    val baseSlot = m.shipBase()
    val damaged = m.stageSplit(signer.sign(signer.overlayPayload("o1", "b1", vendor, overlay1, app)), source("overlay.hbc" to overlay2))
    assertTrue((damaged as StageResult.Rejected).code in setOf("SIZE_MISMATCH", "SHA_MISMATCH"))
    // An overlay.hbc dropped into a v2 slot is never loaded: the slot no longer verifies.
    File(File(m.root, baseSlot.dirName!!), "overlay.hbc").writeBytes(overlay1)
    now += 10
    val plan = m.resolveForLaunch()
    assertEquals(Slot.BUILTIN, plan.slot)
  }

  @Test fun pythonOverlayFixtureStagesOnItsPythonBase() {
    val dir = resourceDir("python-overlay")
    val trust = TrustAnchors.parse(File(dir, "trust.json").readText())
    val m = HotBundleSlotManager(File(tmp.root, "py"), HotBundleVerifier(trust), { now }, splitSupported = { true })
    assertTrue(m.stageSplit(File(dir, "base/manifest.json").readBytes(), File(dir, "base")) is StageResult.Staged)
    now += 10
    m.resolveForLaunch()
    assertTrue(m.commitReady("py-base") is CommitResult.Committed)
    val staged = m.stageSplit(File(dir, "delta/manifest.json").readBytes(), File(dir, "delta"))
    assertTrue("$staged", staged is StageResult.Staged)
    assertEquals("py-base", (staged as StageResult.Staged).manifest.baseBuildId)
    now += 10
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), m.resolveForLaunch().layers.map { File(it).name })
  }

  // -------------------------------------------------------------------------------- launch fast path

  @Test fun aPromotionVerifiesThePendingSlotOncePerLaunch() {
    val m = manager()
    m.shipBase()
    assertTrue(m.stageOverlay("o1", overlay1) is StageResult.Staged)
    val before = m.slotChecks.get()
    now += 10
    val plan = m.resolveForLaunch()
    assertTrue(plan.trial)
    assertEquals("pending -> active is hashed once, not twice", 1, m.slotChecks.get() - before)
    // A later launch verifies again (files may have changed between processes).
    now += 10
    m.resolveForLaunch(promotePending = false)
    assertEquals(2, m.slotChecks.get() - before)
  }

  @Test fun anArmedPromotionLeavesNothingForTheWatchdogToWrite() {
    val m = manager()
    m.shipBase()
    assertTrue(m.stageOverlay("o1", overlay1) is StageResult.Staged)
    now += 10
    val phases = ArrayList<String>()
    val plan = m.resolveForLaunch(promotePending = true, armed = true) { phases += it }
    assertEquals(listOf(HotBundleSlotManager.PHASE_VERIFIED), phases)
    val launch = m.state().launch!!
    assertTrue(launch.armed && launch.trial)
    val seq = m.state().seq
    m.markArmed(plan.launchAt)
    assertEquals("markArmed is a no-op: no second state write", seq, m.state().seq)
    // Unarmed (cold start in the background) keeps the old two-step behaviour.
    assertTrue(m.commitReady("o1") is CommitResult.Committed)
    assertTrue(m.stageOverlay("o2", overlay2, index = 3) is StageResult.Staged)
    now += 10
    val cold = m.resolveForLaunch()
    assertFalse(m.state().launch!!.armed)
    m.markArmed(cold.launchAt)
    assertTrue(m.state().launch!!.armed)
  }
}

/** The single loader puts an overlay between vendor and app, in one call. */
class HotBundleOverlayLoaderTest {
  private class Recorder(val log: MutableList<String>) : JSBundleLoaderDelegate {
    override fun loadScriptFromAssets(assetManager: android.content.res.AssetManager, assetURL: String, loadSynchronously: Boolean) { log += "asset:$assetURL" }
    override fun loadScriptFromFile(fileName: String, sourceURL: String, loadSynchronously: Boolean) { log += "file:${File(fileName).name}" }
    override fun loadSplitBundleFromFile(fileName: String, sourceURL: String) { log += "split:$fileName" }
    override fun setSourceURLs(deviceURL: String, remoteURL: String) {}
  }

  @Test fun overlayPlanLoadsVendorThenOverlayThenAppAfterMarkingTheInstance() {
    val log = ArrayList<String>()
    val plan = LaunchPlan(Slot.B, null, "o1", trial = true, launchAt = 1, drill = null, reason = "t",
      layers = listOf("/s/slot_b/vendor.hbc", "/s/slot_b/overlay.hbc", "/s/slot_b/app.hbc"))
    val url = HotBundleSplitLoader(null, { plan }, { log += "delivered" }, mark = { log += "mark:$it" }).loadScript(Recorder(log))
    assertEquals(listOf("mark:instance", "file:vendor.hbc", "file:overlay.hbc", "file:app.hbc", "delivered"), log)
    assertEquals("/s/slot_b/app.hbc", url)
  }

  @Test fun aMalformedPlanNeverLoadsHalfABuild() {
    val log = ArrayList<String>()
    val plan = LaunchPlan(Slot.B, null, "x", true, 1, null, "t", layers = listOf("/a", "/b", "/c", "/d"))
    try {
      HotBundleSplitLoader(null, { plan }).loadScript(Recorder(log))
      fail("four layers loaded")
    } catch (_: IllegalStateException) {}
    assertTrue(log.isEmpty())
  }
}

/** Per-phase timeline of one cut (G4 reads it from status JSON and the logcat line). */
class HotCutTimelineSegmentsTest {
  @Test fun segmentsSplitTheCutIntoItsPhases() {
    val t = HotCutTimeline("o1", 1_000)
    val marks = listOf("barrier" to 1_001, "prepared" to 1_002, "verified" to 1_006, "state" to 1_009, "reload" to 1_010,
      "destroy" to 1_030, "instance" to 1_070, "evaluated" to 1_120, "commit" to 1_200, "frame" to 1_216)
    marks.forEach { (name, at) -> t.mark(name, at.toLong()) }
    assertEquals(
      linkedMapOf<String, Long?>("quiesce" to 1, "prepare" to 1, "verify" to 4, "state" to 3, "issue" to 1, "stop" to 20,
        "destroyCreate" to 40, "eval" to 50, "render" to 80, "frame" to 16),
      t.segments(),
    )
    assertEquals(216L, t.photonProxyMs)
    val json = t.toJson()
    assertEquals(50, json.getJSONObject("segments").getInt("eval"))
    assertEquals(120, json.getInt("evaluatedMs"))
    assertTrue(t.logLine(), t.logLine().contains("verify=4 state=3") && t.logLine().contains("eval=50"))
  }

  @Test fun missingMarksLeaveTheirSegmentsOpen() {
    val t = HotCutTimeline(null, 0)
    t.mark("barrier", 2)
    t.mark("commit", 9)
    val s = t.segments()
    assertEquals(2L, s["quiesce"])
    assertNull(s["render"])
    assertTrue(t.toJson().getJSONObject("segments").isNull("verify"))
  }
}

/** The coordinator feeds the timeline (verify, state, outside marks) and arms the promotion when React is in front. */
class HotCutCoordinatorMarksTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private var now = 9_000_000L

  @Test fun aCutRecordsEveryPhaseItOwnsAndOnlyInFlightOutsideMarks() {
    val manager = HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { now })
    fun stage(id: String, index: Long) {
      val bytes = bundleBytes(id)
      assertTrue(manager.stage(signer.envelope(id, bytes, index), bytes.stream()) is StageResult.Staged)
    }
    stage("c1", 1); now += 5; manager.resolveForLaunch(); assertTrue(manager.commitReady("c1") is CommitResult.Committed)
    stage("c2", 2)
    val barrier = HotCutAnimationBarrier({ t, _ -> Thread { barrierRef!!.onQuiesced(t, 0, 0, false) }.start(); true }, 500)
    barrierRef = barrier
    lateinit var coordinator: HotCutCoordinator
    coordinator = HotCutCoordinator(manager, barrier, SurfaceLazyInvalidationRegistry(), null, null, {
      now += 20; coordinator.mark(HotCutTimeline.DESTROY)
      now += 30; coordinator.mark(HotCutTimeline.INSTANCE)
      now += 40; coordinator.mark(HotCutTimeline.EVALUATED)
    }, { now }, foreground = { true })
    coordinator.mark(HotCutTimeline.DESTROY) // no cut in flight: ignored
    assertNull(coordinator.timeline)
    val outcome = coordinator.hotCut()
    assertTrue("$outcome", outcome is HotCutCoordinator.Outcome.Started)
    assertTrue("armed in the promotion's own transaction", manager.state().launch!!.armed)
    val t = coordinator.timeline!!
    for (name in listOf("barrier", "prepared", "verified", "state", "reload", "destroy", "instance", "evaluated")) assertNotNull(name, t.at(name))
    val segments = t.segments()
    assertEquals(20L, segments["stop"])
    assertEquals(30L, segments["destroyCreate"])
    assertEquals(40L, segments["eval"])
    now += 100
    coordinator.onCommitReady()
    coordinator.mark(HotCutTimeline.EVALUATED) // after the commit: ignored (first mark wins anyway)
    assertEquals(100L, coordinator.timeline!!.segments()["render"])
  }

  @Volatile private var barrierRef: HotCutAnimationBarrier? = null
}

/** W2 PR-2: inbox events debounce into one staging pass; links and the app's own outputs are ignored. */
class HotInboxDebouncerTest {
  @get:Rule val tmp = TemporaryFolder()
  private val clock = ManualScheduler()

  @Test fun aBurstOfPushEventsStagesOnceAfterTheInboxSettles() {
    var settled = 0
    val d = HotInboxDebouncer(tmp.root, clock, { settled += 1 }, debounceMs = 150)
    d.onEvent("overlay.hbc"); clock.advance(100)
    d.onEvent("manifest.json"); clock.advance(100)
    d.onEvent("manifest.json") // chown / restorecon ATTRIB
    clock.advance(149)
    assertEquals("still settling", 0, settled)
    clock.advance(1)
    assertEquals(1, settled)
    clock.advance(10_000)
    assertEquals(1, settled)
  }

  @Test fun ownOutputsAndSymlinksNeverTriggerAndRetryLooksAgain() {
    var settled = 0
    val logs = ArrayList<String>()
    val d = HotInboxDebouncer(tmp.root, clock, { settled += 1 }, debounceMs = 150, log = { logs += it })
    d.onEvent("last_result.json")
    d.onEvent("last_result.json.tmp-3-91827364")
    Files.createSymbolicLink(File(tmp.root, "manifest.json").toPath(), File("/etc/hosts").toPath())
    d.onEvent("manifest.json")
    clock.advance(1_000)
    assertEquals(0, settled)
    assertTrue(logs.single().contains("symbolic link"))
    d.retry(250)
    clock.advance(250)
    assertEquals(1, settled)
    d.onEvent(null)
    d.cancel()
    clock.advance(1_000)
    assertEquals(1, settled)
  }

  @Test fun aLinkedPushIsReadySoStagingRefusesItInsteadOfRetryingForever() {
    val target = File(tmp.newFolder(), "elsewhere.hbc").apply { writeBytes(ByteArray(8)) }
    val manifest = File(tmp.root, "manifest.json").apply { writeText("{}") }
    val linked = File(tmp.root, "overlay.hbc")
    Files.createSymbolicLink(linked.toPath(), target.toPath())
    val dangling = File(tmp.root, "app.hbc")
    Files.createSymbolicLink(dangling.toPath(), File(tmp.root, "missing").toPath())
    assertTrue(HotInboxDebouncer.readable(listOf(manifest, linked, dangling)))
    // ...and the staging that follows refuses the link outright.
    try {
      BoundedFiles.rejectSymlink(linked)
      fail("link accepted")
    } catch (e: HotBundleRejected) {
      assertEquals("SYMLINK", e.code)
    }
  }

  @Test fun unreadablePushesAreNotReady() {
    val ok = File(tmp.root, "manifest.json").apply { writeText("{}") }
    val locked = File(tmp.root, "overlay.hbc").apply { writeBytes(ByteArray(4)) }
    assertTrue(HotInboxDebouncer.readable(listOf(ok, locked, File(tmp.root, "absent"))))
    locked.setReadable(false, false)
    try {
      if (locked.canRead()) return // running as root: permissions cannot be withheld here
      assertFalse(HotInboxDebouncer.readable(listOf(ok, locked)))
    } finally {
      locked.setReadable(true, false)
    }
  }
}

/** Level-triggered auto hot cut: busy barriers back off and retry instead of parking the build forever. */
class HotCutAutoTriggerTest {
  private val clock = ManualScheduler()
  private val outcomes = ArrayDeque<HotCutCoordinator.Outcome>()
  private val attemptsAt = ArrayList<Long>()
  private var allowed = true
  private val started = HotCutCoordinator.Outcome.Started(
    LaunchPlan(Slot.A, null, "o1", true, 1, null, "t"), HotCutAnimationBarrier.Result.Skipped(0.0), SurfaceLazyInvalidationRegistry().beginCut(),
  )
  private val busy = HotCutCoordinator.Outcome.Postponed("gesture-active", null)

  private fun trigger(giveUpMs: Long = 120_000) = HotCutAutoTrigger(clock, { allowed }, {
    attemptsAt += clock.now
    outcomes.removeFirstOrNull() ?: HotCutCoordinator.Outcome.Skipped("nothing-pending")
  }, clock = { clock.now }, firstBackoffMs = 100, maxBackoffMs = 400, trialWaitMs = 300, giveUpMs = giveUpMs)

  @Test fun busyBarrierRetriesWithBackoffUntilTheCutStarts() {
    outcomes += listOf(busy, busy, busy, busy, started)
    val t = trigger()
    val t0 = clock.now
    t.poke()
    clock.advance(10_000)
    assertEquals(listOf(0L, 100, 300, 700, 1_100), attemptsAt.map { it - t0 })
    assertEquals(started, t.lastOutcome)
    assertEquals(5, t.attempts)
    assertEquals("nothing scheduled after a start", 0, clock.pending)
  }

  @Test fun aRunningTrialIsWaitedOutAndDefinitiveSkipsStop() {
    outcomes += listOf(HotCutCoordinator.Outcome.Skipped("trial-in-progress"), started)
    val t = trigger()
    val t0 = clock.now
    t.poke()
    clock.advance(5_000)
    assertEquals(listOf(0L, 300), attemptsAt.map { it - t0 })
    outcomes += HotCutCoordinator.Outcome.Skipped("promotion-failed")
    t.poke()
    clock.advance(5_000)
    assertEquals(3, attemptsAt.size)
    assertEquals(0, clock.pending)
  }

  @Test fun thePolicyGatesEveryAttemptAndASeriesGivesUp() {
    allowed = false
    outcomes += started
    val t = trigger(giveUpMs = 1_000)
    t.poke()
    clock.advance(1_000)
    assertTrue("policy off: no cut", attemptsAt.isEmpty())
    allowed = true
    outcomes.clear()
    repeat(50) { outcomes += busy }
    t.poke()
    clock.advance(60_000)
    assertTrue("gave up within the window: ${attemptsAt.size}", attemptsAt.size in 3..6)
    assertEquals(0, clock.pending)
    // A new poke starts a new series.
    val before = attemptsAt.size
    t.poke()
    clock.advance(1)
    assertEquals(before + 1, attemptsAt.size)
  }
}
