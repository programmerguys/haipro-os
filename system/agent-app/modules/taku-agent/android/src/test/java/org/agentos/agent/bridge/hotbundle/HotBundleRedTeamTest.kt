package org.agentos.agent.bridge.hotbundle

import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Regression tests for the M1.1 / M1.3 red-team findings (one section per finding). */
class HotBundleRedTeamTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val time = ManualScheduler()
  private val rollbacks = ArrayList<RollbackEvent>()
  private val verity = ThrowingVerity()
  private val root by lazy { File(tmp.root, "hot_slots") }
  private val manager by lazy { HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { time.now }, verity) }
  private val dog by lazy { HotBundleWatchdog(manager, time, { rollbacks += it }, { time.now }) }

  /** Runs nothing until [drain]: shows what a call did synchronously versus what it only scheduled. */
  private class QueueExecutor : Executor {
    val queue = ArrayList<Runnable>()
    override fun execute(command: Runnable) { queue += command }
    fun drain() { while (queue.isNotEmpty()) queue.removeAt(0).run() }
  }

  /** fs-verity fake that can be told to throw an Error (not an Exception) from `digest`. */
  class ThrowingVerity : FsVerity {
    private val inner = FakeVerity()
    var error: Throwable? = null
    override fun enable(file: File): String? = inner.enable(file)
    override fun digest(file: File): String? { error?.let { throw it }; return inner.digest(file) }
  }

  private class NativeActivity
  private class ReactLikeActivity : DefaultHardwareBackBtnHandler { override fun invokeDefaultOnBackPressed() {} }
  private class MarkedActivity : HotBundleReactHostActivity

  private fun trialPlan(tag: String = "t"): LaunchPlan {
    val bytes = bundleBytes(tag)
    val staged = manager.stage(signer.envelope(tag, bytes), bytes.stream())
    assertTrue(staged.toString(), staged is StageResult.Staged)
    return manager.resolveForLaunch().also { assertTrue(it.trial) }
  }

  private fun slotDir(plan: LaunchPlan) = File(root, plan.slot.dirName!!)

  // ------------------------------------------------------------- P0-1: React foreground, not any Activity

  @Test fun p0_1_onlyReactHostActivitiesCountAsTheReactForeground() {
    assertFalse(ReactForegroundTracker.hostsReact(NativeActivity()))
    assertTrue(ReactForegroundTracker.hostsReact(ReactLikeActivity()))
    assertTrue(ReactForegroundTracker.hostsReact(MarkedActivity()))
    val tracker = ReactForegroundTracker()
    assertFalse(tracker.onResumed(NativeActivity()))
    assertFalse("a native page never makes React foreground", tracker.foreground)
  }

  @Test fun p0_1_foregroundResetsWhenTheLastReactHostLeaves() {
    val tracker = ReactForegroundTracker()
    val home = ReactLikeActivity()
    val chat = ReactLikeActivity()
    assertTrue(tracker.onResumed(home))
    assertTrue(tracker.onResumed(chat))
    assertFalse("another React host is still in front", tracker.onLeft(home))
    assertTrue(tracker.foreground)
    assertFalse("leaving twice is not a second transition", tracker.onLeft(home))
    assertTrue(tracker.onLeft(chat))
    assertFalse(tracker.foreground)
    assertFalse("a native Activity leaving changes nothing", tracker.onLeft(NativeActivity()))
  }

  @Test fun p0_1_activitiesAreTrackedByIdentityNotEquals() {
    class EqualAll : DefaultHardwareBackBtnHandler {
      override fun invokeDefaultOnBackPressed() {}
      override fun equals(other: Any?) = other is EqualAll
      override fun hashCode() = 1
    }
    val tracker = ReactForegroundTracker()
    val a = EqualAll()
    val b = EqualAll()
    tracker.onResumed(a)
    tracker.onResumed(b)
    assertFalse(tracker.onLeft(a))
    assertTrue("b is still a live React host", tracker.foreground)
  }

  @Test fun p0_1_goingToAnativePageOrBackgroundNeverTimesOutAhealthyTrial() {
    val plan = trialPlan()
    val tracker = ReactForegroundTracker()
    val direct = Executor { it.run() }
    val armer = HotBundleArmer(direct, { plan }, { tracker.foreground }, { dog.arm(it) }, { dog.disarm() })
    // A native settings page alone: nothing armed.
    tracker.onResumed(NativeActivity())
    armer.request()
    assertEquals(0, time.pending)
    // React shows up, then the user leaves to a native page / home before the first frame.
    val react = ReactLikeActivity()
    tracker.onResumed(react); armer.request()
    assertEquals(2, time.pending)
    if (tracker.onLeft(react)) armer.background()
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS * 10)
    assertTrue("no rollback while React is not in front", rollbacks.isEmpty())
    assertTrue(manager.quarantined().isEmpty())
    // Back in front: a fresh deadline, and a commit settles it.
    tracker.onResumed(react); armer.request()
    assertTrue(dog.commitReady(plan) is CommitResult.Committed)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS * 2)
    assertTrue(rollbacks.isEmpty())
  }

  // ---------------------------------------------------------- P0-2: bounded, link-refusing manifest reads

  @Test fun p0_2_manifestReadIsBoundedAtExactlyTheEnvelopeLimit() {
    val max = HotBundleManifest.MAX_ENVELOPE_BYTES
    val ok = tmp.newFile("ok.json").apply { writeBytes(ByteArray(max) { 'x'.code.toByte() }) }
    assertEquals(max, BoundedFiles.readManifest(ok).size)
    val over = tmp.newFile("over.json").apply { writeBytes(ByteArray(max + 1)) }
    assertRejected("MALFORMED") { BoundedFiles.readManifest(over) }
  }

  @Test fun p0_2_aHugeSparseManifestIsRefusedBeforeAnyByteIsBuffered() {
    // 3 GiB: `readBytes()` would throw OutOfMemoryError (an Error, past every catch (Exception)).
    val huge = tmp.newFile("huge.json")
    RandomAccessFile(huge, "rw").use { it.setLength(3L shl 30) }
    assertRejected("MALFORMED") { BoundedFiles.readManifest(huge) }
  }

  @Test fun p0_2_aHugeSlotManifestFallsBackToTheApkBundleWithoutQuarantine() {
    val plan = trialPlan()
    RandomAccessFile(File(slotDir(plan), HotBundleSlotManager.MANIFEST_FILE), "rw").use { it.setLength(3L shl 30) }
    val next = manager.resolveForLaunch()
    assertEquals(Slot.BUILTIN, next.slot)
    assertTrue("damaged files do not prove the build bad", manager.quarantined().isEmpty())
  }

  @Test fun p0_2_symlinkedManifestsAndSlotDirectoriesAreRefused() {
    val plan = trialPlan()
    val manifest = File(slotDir(plan), HotBundleSlotManager.MANIFEST_FILE)
    val elsewhere = File(tmp.root, "elsewhere.json").apply { writeBytes(manifest.readBytes()) }
    manifest.delete()
    Files.createSymbolicLink(manifest.toPath(), elsewhere.toPath())
    assertRejected("SYMLINK") { BoundedFiles.readManifest(manifest) }
    assertEquals(Slot.BUILTIN, manager.resolveForLaunch().slot)

    val dirLink = File(tmp.root, "linked")
    val real = File(tmp.root, "real").apply { mkdirs() }
    File(real, "manifest.json").writeBytes(elsewhere.readBytes())
    Files.createSymbolicLink(dirLink.toPath(), real.toPath())
    assertRejected("SYMLINK") { BoundedFiles.readManifest(File(dirLink, "manifest.json")) }
  }

  @Test fun p0_2_symlinkedInboxSourcesAreRejectedNotFollowed() {
    val vendor = bundleBytes("vendor")
    val app = bundleBytes("app")
    val envelope = signer.sign(signer.splitPayload("s1", vendor, app))
    val real = tmp.newFolder("real-inbox").apply {
      File(this, HotBundleManifest.VENDOR_FILE).writeBytes(vendor)
      File(this, HotBundleManifest.APP_FILE).writeBytes(app)
    }
    val linkedInbox = File(tmp.root, "hot_inbox")
    Files.createSymbolicLink(linkedInbox.toPath(), real.toPath())
    assertRejectedStage("SYMLINK", manager.stageSplit(envelope, linkedInbox))

    val inbox = tmp.newFolder("inbox")
    File(inbox, HotBundleManifest.VENDOR_FILE).writeBytes(vendor)
    Files.createSymbolicLink(File(inbox, HotBundleManifest.APP_FILE).toPath(), File(real, HotBundleManifest.APP_FILE).toPath())
    assertRejectedStage("SYMLINK", manager.stageSplit(envelope, inbox))
  }

  @Test fun p0_2_anErrorWhileResolvingDegradesToTheApkBundle() {
    trialPlan()
    verity.error = OutOfMemoryError("simulated")
    val plan = manager.resolveForLaunch()
    assertEquals(Slot.BUILTIN, plan.slot)
    assertEquals("resolve-error", plan.reason)
  }

  // ------------------------------------------------- P1-1: arming has its own queue and drops stale plans

  @Test fun p1_1_armIsNotQueuedBehindSlowIoAndStaleArmsAreDropped() {
    val first = trialPlan()
    var current: LaunchPlan? = first
    val control = QueueExecutor()
    val armed = ArrayList<LaunchPlan>()
    val armer = HotBundleArmer(control, { current }, { true }, { armed += it }, {})
    armer.request()
    // A rollback / hot cut replaced the plan before the queued arm ran: it must not arm the old launch.
    current = first.copy(launchAt = first.launchAt + 1)
    control.drain()
    assertTrue(armed.isEmpty())
    armer.request()
    control.drain()
    assertEquals(listOf(current), armed)
  }

  @Test fun p1_1_anArmQueuedBeforeReactLeftIsDroppedAndBackgroundOnlyDisarmsWhenStillAway() {
    val plan = trialPlan()
    var fg = true
    val control = QueueExecutor()
    var arms = 0
    var disarms = 0
    val armer = HotBundleArmer(control, { plan }, { fg }, { arms++ }, { disarms++ })
    armer.request()
    fg = false
    control.drain()
    assertEquals(0, arms)
    // React → React hand-over: background() queued, but React is back in front when it runs.
    armer.background()
    fg = true
    control.drain()
    assertEquals(0, disarms)
    fg = false
    armer.background()
    control.drain()
    assertEquals(1, disarms)
    // The APK bundle and a non-foreground request never even queue.
    HotBundleArmer(control, { LaunchPlan.builtin(0, "t") }, { true }, { arms++ }, {}).request()
    assertTrue(control.queue.isEmpty())
  }

  // ------------------------------------------------------------ P1-2: a faulted reload is never silent

  @Test fun p1_2_aFailedRollbackReloadFallsBackToTheApkBundleOnce() {
    val reasons = ArrayList<String>()
    val logs = ArrayList<String>()
    var fallbacks = 0
    val failures = ArrayDeque(listOf<Throwable?>(IllegalStateException("bundle load failed"), null))
    val guard = HotBundleReloadGuard({ reason, done -> reasons += reason; done(failures.removeFirst()) }, { fallbacks++; true }) { m, _ -> logs += m }
    guard.reload("hot-bundle rollback: watchdog-timeout")
    assertEquals(1, fallbacks)
    assertEquals(2, reasons.size)
    assertTrue(reasons[1].startsWith("hot-bundle fallback to the APK bundle"))
    assertEquals(1, logs.size)
  }

  @Test fun p1_2_aFailingApkBundleReloadIsLoggedAndNotRetriedForever() {
    var attempts = 0
    val logs = ArrayList<String>()
    val guard = HotBundleReloadGuard({ _, done -> attempts++; done(RuntimeException("boom")) }, { false }) { m, _ -> logs += m }
    guard.reload("x")
    assertEquals(1, attempts)
    assertEquals(2, logs.size)
    // Fallback available but the APK reload fails as well: exactly two attempts, three log lines.
    attempts = 0; logs.clear()
    HotBundleReloadGuard({ _, done -> attempts++; done(RuntimeException("boom")) }, { true }) { m, _ -> logs += m }.reload("y")
    assertEquals(2, attempts)
    assertEquals(2, logs.size)
    assertTrue(logs.last().contains("fallback reload failed too"))
  }

  @Test fun p1_2_aSuccessfulReloadDoesNothingElse() {
    var fallbacks = 0
    HotBundleReloadGuard({ _, done -> done(null) }, { fallbacks++; true }) { _, _ -> fail("no log") }.reload("ok")
    assertEquals(0, fallbacks)
  }

  // ----------------------------------------------- P1-3: commits admitted only for a live, foreground TRIAL

  @Test fun p1_3_commitIsRefusedOutsideAdeliveredTrial() {
    val control = QueueExecutor()
    val gate = HotBundleCommitGate(control) { fail("must not commit") }
    val plan = trialPlan()
    assertEquals(HotBundleCommitGate.BUILTIN, gate.request(null, null, true))
    assertEquals(HotBundleCommitGate.BUILTIN, gate.request(LaunchPlan.builtin(1, "t"), null, true))
    assertEquals(HotBundleCommitGate.NOT_TRIAL, gate.request(plan.copy(trial = false), plan, true))
    assertEquals(HotBundleCommitGate.UNDELIVERED, gate.request(plan, null, true))
    assertEquals(HotBundleCommitGate.UNDELIVERED, gate.request(plan, plan.copy(launchAt = plan.launchAt - 1), true))
    assertEquals(HotBundleCommitGate.WITHHELD, gate.request(plan.copy(drill = "withhold-commit"), plan, true))
    assertTrue(control.queue.isEmpty())
  }

  @Test fun p1_3_theCommitFsyncRunsOffTheCallingThread() {
    val control = QueueExecutor()
    val committed = ArrayList<LaunchPlan>()
    val gate = HotBundleCommitGate(control) { committed += it; dog.commitReady(it) }
    val plan = trialPlan()
    dog.arm(plan)
    assertEquals(HotBundleCommitGate.SCHEDULED, gate.request(plan, plan, true))
    assertTrue("nothing written on the JS thread", committed.isEmpty())
    assertEquals(SlotStatus.TRIAL, manager.state().status)
    control.drain()
    assertEquals(SlotStatus.COMMITTED, manager.state().status)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS * 2)
    assertTrue(rollbacks.isEmpty())
  }

  @Test fun p1_3_aReportBeforeReactResumedIsHeldThenReplayedOnlyForTheSameLaunch() {
    val control = QueueExecutor()
    val committed = ArrayList<LaunchPlan>()
    val gate = HotBundleCommitGate(control) { committed += it }
    val plan = trialPlan()
    assertEquals(HotBundleCommitGate.DEFERRED, gate.request(plan, plan, false))
    control.drain()
    assertTrue(committed.isEmpty())
    assertTrue(gate.onForeground(plan))
    control.drain()
    assertEquals(listOf(plan), committed)
    assertFalse("replayed once", gate.onForeground(plan))
    // A held report for a launch that was replaced (rollback / hot cut) is dropped.
    gate.request(plan, plan, false)
    assertFalse(gate.onForeground(plan.copy(launchAt = plan.launchAt + 1)))
    gate.request(plan, plan, false)
    gate.reset()
    assertFalse(gate.onForeground(plan))
    control.drain()
    assertEquals(1, committed.size)
  }

  // ------------------------------------------------------------------- P1-4: strict integer manifest fields

  @Test fun p1_4_minAbiMustBeAnInRangeJsonInteger() {
    val verifier = HotBundleVerifier(signer.trust)
    val bytes = bundleBytes("abi")
    val base = signer.payload("abi", bytes, minAbi = 1)
    assertEquals(1, verifier.verifyEnvelope(signer.sign(base)).minAbi)
    // 4294967297 = 2^32 + 1: optInt wraps it to 1 and an ABI-2^32 bundle would pass on host ABI 1.
    for (bad in listOf("1.5", "1.0", "1e0", "4294967297", "-1", "\"1\"", "true", "null", "99999999999999999999")) {
      val payload = base.replace("\"minAbi\":1", "\"minAbi\":$bad")
      assertTrue(payload, payload != base)
      assertRejected("MALFORMED") { verifier.verifyEnvelope(signer.sign(payload)) }
    }
  }

  @Test fun p1_4_rollbackIndexAndSizesRefuseFractionsInsteadOfTruncating() {
    val verifier = HotBundleVerifier(signer.trust)
    val bytes = bundleBytes("ri")
    val base = signer.payload("ri", bytes, rollbackIndex = 7)
    assertEquals(7L, verifier.verifyEnvelope(signer.sign(base)).rollbackIndex)
    assertRejected("MALFORMED") { verifier.verifyEnvelope(signer.sign(base.replace("\"rollbackIndex\":7", "\"rollbackIndex\":7.9"))) }
    val size = "\"size\":${bytes.size}"
    assertTrue(base.contains(size))
    assertRejected("MALFORMED") { verifier.verifyEnvelope(signer.sign(base.replace(size, "\"size\":${bytes.size}.5"))) }
  }

  // ---------------------------------------------------------------- M1.3 QA: bounded control stream

  @Test fun m1_3_controlStreamCapNeverExceedsTheBundleLimit() {
    // Tightened in the M1.3 red-team round: min(4 * newSize + 64, 16 MiB).
    assertEquals(4L * 100 + 64, HotBundleDelta.ctrlCap(100))
    assertEquals(HotBundleDelta.MAX_CTRL_BYTES, HotBundleDelta.ctrlCap(HotBundleManifest.MAX_BUNDLE_BYTES))
    assertTrue(HotBundleDelta.ctrlCap(HotBundleManifest.MAX_BUNDLE_BYTES / 2) <= HotBundleManifest.MAX_BUNDLE_BYTES)
  }

  @Test fun m1_3_aPatchStillAppliesUnderTheTighterCap() {
    val old = bundleBytes("old", 8192)
    val new = bundleBytes("new", 9000)
    val base = tmp.newFile("base").apply { writeBytes(old) }
    val out = File(tmp.root, "out")
    HotBundleDelta.apply(base, TestHpd.simple(old, new), out, sha256Hex(new), new.size.toLong())
    assertArrayEquals(new, out.readBytes())
  }

  // ------------------------------------------------------------------------------------------ helpers

  private fun assertRejected(code: String, block: () -> Unit) {
    try {
      block()
      fail("expected $code")
    } catch (e: HotBundleRejected) {
      assertEquals(e.message, code, e.code)
    }
  }

  private fun assertRejectedStage(code: String, result: StageResult) {
    assertTrue(result.toString(), result is StageResult.Rejected)
    assertEquals(result.toString(), code, (result as StageResult.Rejected).code)
    assertNull(manager.state().pending)
  }
}
