// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.agentos.agent.bridge.hotbundle.Cancellable
import org.agentos.agent.bridge.hotbundle.HotBundleManifest
import org.agentos.agent.bridge.hotbundle.HotBundleScheduler
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RegionSlotsTest {
  @get:Rule val tmp = TemporaryFolder()
  private class Timers : HotBundleScheduler {
    data class Task(val ms: Long, val run: Runnable, var stopped: Boolean = false)
    val calls = mutableListOf<Task>()
    override fun schedule(delayMs: Long, task: Runnable): Cancellable {
      val entry = Task(delayMs, task)
      calls.add(entry)
      return Cancellable { entry.stopped = true }
    }
    fun deadline() = calls.last { it.ms == 3000L }
  }

  private val timers = Timers()
  private val root by lazy { tmp.newFolder("reg") }
  private val slots by lazy { RegionSlots(root, timers) }
  private val first = """{"code":"(state) => '入口 ' + state.x"}"""
  private val other = """{"code":"(state) => 1 + state.x"}"""
  private val broken = """{"code":"() => { throw Error('bad') }"}"""
  private val rollbacks = mutableListOf<String>()
  private fun state() = JSONObject(File(root, HotBundleSlotManager.STATE_FILE).readText())
  private fun install(source: String): RegionSlots.Candidate {
    val hash = slots.stage(source)
    val candidate = slots.launch { rollbacks.add(it) }
    assertEquals(hash, candidate.buildId)
    assertTrue(candidate.trial)
    assertEquals(source, candidate.program)
    assertTrue(candidate.commit())
    assertEquals(source, slots.current())
    return candidate
  }

  @Test fun reopeningTheHomeCatalogDoesNotLaunchPendingCodeOrChangeRollbackState() {
    val prior = install("""{"abi":1,"target":"feed","source":"() => 1","title":"航班"}""")
    slots.stage("""{"abi":1,"target":"feed","source":"() => 2","title":"替换"}""")
    val before = state().toString()
    val restored = RegionSlots(root, timers)
    val count = timers.calls.size
    val entry = RegionSummary.read("feed", restored.current(), null)
    assertEquals("航班", entry.title)
    assertEquals(prior.buildId, entry.revision)
    assertEquals(before, state().toString())
    assertEquals(count, timers.calls.size)
  }

  @Test fun stageDoesNotPromoteAndReadsDoNotActLikeAnotherLaunch() {
    val base = slots.launch { fail() }
    assertNull(base.program)
    assertFalse(base.trial)
    assertTrue(base.commit())
    assertEquals(sha256Hex(first.toByteArray()), slots.stage(first))
    assertNull(slots.current())
    assertThrows(IllegalArgumentException::class.java) { slots.stage(other) }
    val trial = slots.launch { fail() }
    assertNull(slots.current())
    assertTrue(trial.commit())
    assertTrue(timers.deadline().stopped)
    assertTrue(trial.commit())
    assertFalse(base.reject("stale"))
    slots.stage(other)
    assertEquals(first, slots.current())
    val next = slots.launch { fail() }
    assertEquals(first, slots.current())
    assertFalse(trial.commit())
    assertTrue(next.commit())
    assertEquals(other, RegionSlots(root, timers).current())
  }

  @Test fun actualDeadlineRollsBackAndLateCallbacksCannotResurrectTheTrial() {
    install(first)
    slots.stage(broken)
    val trial = slots.launch { rollbacks.add(it) }
    assertFalse(timers.deadline().stopped)
    timers.deadline().run.run()
    assertEquals(listOf("watchdog-timeout"), rollbacks)
    assertFalse(trial.commit())
    assertFalse(trial.reject("too-late"))
    assertEquals(first, slots.current())
    assertEquals(first, slots.launch { fail() }.program)
    val retry = assertThrows(IllegalArgumentException::class.java) { RegionSlots(root, timers).stage(broken) }
    assertEquals("QUARANTINED", retry.message)
    assertEquals(first, slots.current())
  }

  @Test fun earlyFailureAndSubsequentHealthFailureUseTheSameRollbackGate() {
    val old = install(first)
    val next = install(other)
    assertFalse(old.reject("superseded"))
    assertTrue(next.reject("bad-click"))
    assertEquals(first, slots.current())
    assertEquals(listOf("bad-click"), rollbacks)
    assertFalse(next.reject("twice"))
    assertFalse(next.commit())
    val back = slots.launch { fail() }
    assertTrue(back.commit())
    assertEquals(first, back.program)
    assertFalse(back.trial)
    slots.stage(broken)
    val bad = slots.launch { rollbacks.add(it) }
    assertTrue(bad.reject("bad-render"))
    assertFalse(bad.commit())
    assertNull(slots.current())
    assertTrue(slots.launch { fail() }.reason.contains("golden-locked"))
    assertThrows(IllegalArgumentException::class.java) { slots.stage(other) }
    val replacement = install(first)
    assertTrue(replacement.commit())
    assertFalse(old.reject("same-content-stale"))
    assertEquals(first, slots.current())
  }

  @Test fun restagingAnEarlierHealthyProgramUsesAFreshMonotoneIndex() {
    val original = install(first)
    install(other)
    val before = state().getLong("rollbackFloor")
    val reverted = install(first)
    assertTrue(state().getLong("rollbackFloor") > before)
    assertEquals(original.buildId, reverted.buildId)
    assertFalse(original.commit())
    assertFalse(original.reject("late"))
    assertEquals(first, slots.current())
    assertEquals("SAME_BUILD", assertThrows(IllegalArgumentException::class.java) { slots.stage(first) }.message)
    assertEquals(first, slots.current())
  }

  @Test fun inspectionAndAbandonAreReadOnlyForTheActiveProgram() {
    val live = install(first)
    val id = slots.stage(other)
    val before = state().toString()
    assertEquals(other, slots.prepared(id))
    assertTrue(live.isCurrent())
    assertEquals(first, slots.current())
    assertEquals(before, state().toString())
    assertThrows(IllegalArgumentException::class.java) { slots.prepared(live.buildId) }
    assertFalse(slots.abandon(live.buildId))
    assertEquals(other, slots.prepared(id))
    assertTrue(slots.abandon(id))
    assertFalse(slots.abandon(id))
    assertThrows(IllegalArgumentException::class.java) { slots.prepared(id) }
    assertTrue(live.isCurrent())
    assertEquals(first, slots.current())
    val newer = install(other)
    assertEquals(id, newer.buildId)
    assertFalse(live.isCurrent())
    assertTrue(newer.isCurrent())
    assertFalse(slots.abandon(id))
  }

  @Test fun aColdStartNeverPromotesUnfinishedPreflightEvenWhenThereIsNoPreviousProgram() {
    val initial = slots.start { fail() }
    assertTrue(initial.isCurrent())
    val interrupted = slots.stage(broken)
    assertEquals(broken, slots.prepared(interrupted))
    val recovered = RegionSlots(root, timers).start { fail() }
    assertTrue(recovered.isCurrent())
    assertFalse(initial.isCurrent())
    assertNull(recovered.program)
    assertThrows(IllegalArgumentException::class.java) { slots.prepared(interrupted) }
    val original = install(first)
    slots.stage(other)
    val restarted = RegionSlots(root, timers).start { fail() }
    assertFalse(original.isCurrent())
    assertTrue(restarted.isCurrent())
    assertFalse(restarted.trial)
    assertEquals(first, restarted.program)
    assertEquals(first, slots.current())
    assertEquals(other, install(other).program)
  }

  @Test fun tamperingWithEitherPendingFileIsRejectedBeforeAnyPreflight() {
    val live = install(first)
    for (name in listOf(HotBundleManifest.BUNDLE_FILE, HotBundleSlotManager.MANIFEST_FILE)) {
      val id = slots.stage(other)
      File(root, "slot_b/" + name).writeText("{}")
      assertEquals("PENDING_VERIFICATION_FAILED",
        assertThrows(IllegalArgumentException::class.java) { slots.prepared(id) }.message)
      assertTrue(slots.abandon(id))
      assertEquals(first, slots.current())
      assertTrue(live.isCurrent())
    }
  }

  @Test fun corruptionAfterPreflightNeverCondemnsTheHealthyFallback() {
    install(first)
    for (name in listOf(HotBundleManifest.BUNDLE_FILE, HotBundleSlotManager.MANIFEST_FILE)) {
      val id = slots.stage(other)
      val signed = slots.prepared(id)
      File(root, "slot_b/" + name).writeText("{}")
      val fallback = slots.launch { rollbacks += it }
      assertEquals(first, fallback.program)
      assertFalse(fallback.trial)
      assertTrue(fallback.reason.contains("pending-dropped"))
      assertEquals("ACTIVATION_FAILED", assertThrows(IllegalStateException::class.java) {
        fallback.requirePromotion(id, signed)
      }.message)
      assertFalse(slots.abandon(id))
      assertTrue(fallback.isCurrent())
      assertEquals(first, RegionSlots(root, timers).current())
      assertTrue(rollbacks.isEmpty())
    }
    install(other)
    install(first)
  }

  @Test fun hostInterruptsDoNotPoisonIdenticalBytesOrTripTheCrashFuse() {
    install(first)
    for (event in listOf(
      ExecutionException(IllegalStateException("INPUT_BUSY")), IllegalStateException("LOST_TARGET"),
      IllegalStateException("RECOVERY_LOCKED"), IllegalStateException("TARGET_NOT_VISIBLE"),
      TimeoutException(), InterruptedException(),
    )) {
      val id = slots.stage(other)
      val signed = slots.prepared(id)
      val trial = slots.launch { rollbacks += it }.requirePromotion(id, signed)
      val timer = timers.deadline()
      assertTrue(trial.fail(event))
      assertTrue(timer.stopped)
      timer.run.run() // even a stale, already dequeued timer cannot poison this trial
      assertFalse(trial.isCurrent())
      assertFalse(trial.commit())
      assertEquals(first, slots.current())
      assertEquals("region-interrupted", rollbacks.last())
      assertEquals(first, slots.launch { fail() }.program)
    }
    assertTrue(state().isNull("goldenLock"))
    assertEquals(6, rollbacks.size)
    assertEquals(other, install(other).program)
  }

  @Test fun aCommittedProgramSurvivesTemporaryTransportAndWindowFailures() {
    install(first)
    val committed = install(other)
    val before = state().toString()
    for (reason in listOf("REGION_BIND", "REGION_SEND", "REGION_CANCELLED", "REGION_UNAVAILABLE",
      "REGION_UNSUPPORTED", "LOST_TARGET", "INPUT_BUSY")) {
      assertFalse(committed.fail(IllegalStateException(reason)))
      assertTrue(committed.isCurrent())
    }
    assertEquals(before, state().toString())
    assertEquals(other, slots.current())
    assertTrue(rollbacks.isEmpty())
    assertTrue(committed.fail(IllegalStateException("REGION_EVALUATION")))
    assertEquals(first, slots.current())
    assertEquals("QUARANTINED", assertThrows(IllegalArgumentException::class.java) { slots.stage(other) }.message)
  }

  @Test fun anInterruptCannotOverrideTheWatchdogOrAReplacement() {
    install(first)
    val id = slots.stage(other)
    val trial = slots.launch { rollbacks += it }
    timers.deadline().run.run()
    assertFalse(trial.fail(IllegalStateException("LOST_TARGET")))
    assertEquals(listOf("watchdog-timeout"), rollbacks)
    assertEquals(first, slots.current())
    assertEquals("QUARANTINED", assertThrows(IllegalArgumentException::class.java) { slots.stage(other) }.message)
    val next = slots.stage(broken)
    val newer = slots.launch { rollbacks += it }
    assertNotEquals(id, next)
    assertFalse(trial.fail(IllegalStateException("INPUT_BUSY")))
    assertTrue(newer.isCurrent())
    assertTrue(newer.commit())
  }

  @Test fun interpreterAndVisibleFrameTimeoutsAreStillHardFaults() {
    for ((n, code) in listOf("REGION_TIMEOUT", "REGION_FRAME_TIMEOUT", "REGION_CRASH").withIndex()) {
      val group = RegionSlots(tmp.newFolder("hard" + n), Timers())
      group.stage(first)
      assertTrue(group.launch { fail() }.commit())
      group.stage(broken)
      assertTrue(group.launch { rollbacks += it }.fail(IllegalStateException(code)))
      assertEquals(first, group.current())
      assertEquals("QUARANTINED", assertThrows(IllegalArgumentException::class.java) { group.stage(broken) }.message)
    }
  }

  @Test fun isCurrentReflectsTheWatchdogAndDisabledFlagInsteadOfTheCandidateHandle() {
    val live = install(first)
    val kill = File(root, HotBundleSlotManager.DISABLED_FILE)
    kill.writeText("")
    assertFalse(live.isCurrent())
    assertTrue(kill.delete())
    val id = slots.stage(other)
    assertEquals(other, slots.prepared(id))
    val trial = slots.launch { rollbacks += it }
    assertTrue(trial.isCurrent())
    assertFalse(live.isCurrent())
    assertFalse(slots.abandon(id))
    timers.deadline().run.run()
    assertFalse(trial.isCurrent())
    assertFalse(live.isCurrent())
    val back = slots.launch { fail() }
    assertTrue(back.isCurrent())
    assertEquals(first, back.program)
  }

  @Test fun processDeathAfterExplicitPromotionRestoresLastGood() {
    install(first)
    slots.prepared(slots.stage(other))
    assertEquals(first, slots.current())
    val interrupted = slots.launch { fail() }
    assertEquals(other, interrupted.program)
    assertTrue(interrupted.trial)
    val recovering = RegionSlots(root, timers)
    val restored = recovering.start { fail() }
    assertTrue(restored.reason.contains("trial-died-uncommitted"))
    assertEquals(first, restored.program)
    assertFalse(interrupted.commit())
    assertFalse(interrupted.reject("stale"))
    assertEquals("QUARANTINED", assertThrows(IllegalArgumentException::class.java) { recovering.stage(other) }.message)
  }

  @Test fun corruptPayloadDoesNotRenderOrPoisonTheSignedHealthyBuild() {
    install(first)
    install(other)
    val slot = File(root, "slot_b")
    val file = File(slot, HotBundleManifest.BUNDLE_FILE)
    val payload = file.readText()
    file.writeText(payload.replace("1 +", "2 +"))
    assertNull(slots.current())
    val back = RegionSlots(root, timers).launch { fail() }
    assertEquals(first, back.program)
    assertTrue(back.reason.contains("verify-failed"))
    assertEquals(other, install(other).program)
  }

  @Test fun anotherDomainCannotSupplyAValidSignatureEvenForIdenticalBytes() {
    install(first)
    val elsewhere = tmp.newFolder("other")
    val foreign = RegionSlots(elsewhere, timers)
    foreign.stage(first)
    assertTrue(foreign.launch { fail() }.commit())
    val manifest = "slot_a/" + HotBundleSlotManager.MANIFEST_FILE
    File(elsewhere, manifest).copyTo(File(root, manifest), overwrite = true)
    assertNull(slots.current())
    assertNull(RegionSlots(root, timers).launch { fail() }.program)
    assertEquals(first, foreign.current())
  }

  @Test fun disabledOrMissingKeyCannotSilentlyRekeyAnEstablishedDomain() {
    install(first)
    val kill = File(root, HotBundleSlotManager.DISABLED_FILE)
    kill.writeText("")
    assertNull(slots.current())
    assertNull(slots.launch { fail() }.program)
    assertThrows(IllegalArgumentException::class.java) { slots.stage(other) }
    assertTrue(kill.delete())
    val key = File(root, "region.ed25519")
    assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
    assertTrue(key.delete())
    assertThrows(IllegalArgumentException::class.java) { RegionSlots(root, timers).stage(other) }
    assertFalse(key.exists())
  }

  @Test fun rejectedDataNeverChangesTheRunningProgram() {
    install(first)
    for (s in listOf("", "[]", "not json", "{}junk", "{}\u0000junk", "{\"code\":\"\uD800\"}", " ".repeat(1024 * 1024 + 1))) {
      assertThrows(IllegalArgumentException::class.java) { slots.stage(s) }
    }
    assertEquals(first, slots.current())
    assertNotNull(slots.launch { fail() }.program)
  }

  @Test fun aConcurrentDeadlineCannotLeaveAReportedCommitOnARolledBackSlot() {
    val workers = Executors.newFixedThreadPool(2)
    try {
      repeat(8) { index ->
        val clock = Timers()
        val current = RegionSlots(tmp.newFolder("race" + index), clock)
        current.stage(first)
        var rejected = false
        val launch = current.launch { rejected = true }
        val latch = CountDownLatch(1)
        val commit = workers.submit<Boolean> { latch.await(); launch.commit() }
        val timeout = workers.submit { latch.await(); clock.deadline().run.run() }
        latch.countDown()
        timeout.get(5, TimeUnit.SECONDS)
        assertEquals(!rejected, commit.get(5, TimeUnit.SECONDS))
        assertEquals(if (rejected) null else first, current.current())
      }
    } finally { workers.shutdownNow() }
  }

  @Test fun publicKeyDerivationMatchesRfc8032TestVector() {
    fun hex(input: String) = input.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    val public = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    assertArrayEquals(public, RegionKey.publicKey(seed))
    // Exercise exactly the stored key format on providers without an exported key generator.
    val prefix = Base64.getDecoder()
    File(root, "region.ed25519").writeBytes(prefix.decode("MCowBQYDK2VwAyEA") + public +
      prefix.decode("MC4CAQAwBQYDK2VwBCIEIA==") + seed)
    assertEquals(first, install(first).program)
  }
}
