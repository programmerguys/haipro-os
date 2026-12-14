// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.agentos.agent.bridge.regions.RegionSlots
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real signed slots and serial writer. Only the service and its isolated evaluator are stand-ins. */
class SystemProgramRaceTest {
  @get:Rule val tmp = TemporaryFolder()

  private class Owner : SystemBinding {
    override val name = "test.order"
    private var epoch = 0L
    @Volatile var value: String? = null
    @Volatile var beforePublish: () -> Unit = {}
    @Volatile var afterReset: (String?) -> Unit = {}
    @Volatile var beforeUnsubscribe: () -> Unit = {}
    @Volatile private var changed: (() -> Unit)? = null
    val applied = CopyOnWriteArrayList<String>()

    @Synchronized override fun capture() = InputFrame(epoch, JSONObject().put("epoch", epoch))
    @Synchronized override fun effective(frame: InputFrame): JSONObject? =
      if (frame.epoch != epoch) null else value?.let { JSONObject().put("value", it) }

    override fun validate(frame: InputFrame, output: JSONObject): JSONObject {
      require(output.opt("value") is String) { "INVALID_OUTPUT" }
      return output
    }
    override fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean {
      val next = validated?.getString("value")
      beforePublish()
      synchronized(this) {
        if (frame.epoch != epoch || !accept()) return false
        value = next
        if (next != null) applied.add(next)
        return true
      }
    }
    override fun listen(changed: () -> Unit): () -> Unit {
      this.changed = changed
      return { beforeUnsubscribe(); this.changed = null }
    }
    @Synchronized override fun reset() { val previous = value; value = null; afterReset(previous) }
    fun advance() {
      synchronized(this) { epoch++; value = null }
      changed?.invoke()
    }
  }

  private class Pause {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    fun block() {
      entered.countDown()
      check(release.await(10, TimeUnit.SECONDS)) { "TEST_BARRIER_STALLED" }
    }
    fun awaitStart() = assertTrue("evaluator did not run", entered.await(5, TimeUnit.SECONDS))
    fun unblock() = release.countDown()
  }

  private val owner = Owner()
  private val pause = Pause()
  private val slots by lazy { RegionSlots(File(tmp.root, "slots")) }
  private val evaluated = CopyOnWriteArrayList<String>()
  @Volatile private var permitted = true
  @Volatile private var deniedUid = -1
  @Volatile private var beforeResult: (String, Long) -> Unit = { _, _ -> }
  private lateinit var program: SystemProgram

  private fun start(timeout: Long = 12_000L): String {
    program = SystemProgram(owner, tmp.root, { source, input ->
      val epoch = JSONObject(input).getLong("epoch")
      evaluated += source
      beforeResult(source, epoch)
      JSONObject().put("value", "$source@$epoch").toString()
    }, { true }, { !it.has("publisher") || permitted && it.getJSONObject("publisher").getInt("uid") != deniedUid },
      slots = slots, callTimeoutMs = timeout, claims = ProgramClaims())
    return apply("builtin", "first").getString("revision")
  }

  private fun apply(base: String, source: String) =
    program.call("apply", JSONObject().put("base", base).put("source", source),
      JSONObject().put("uid", if (source == "first") 12345 else 12346))

  private fun status() = program.call("status", JSONObject())
  private fun durableSource() = JSONObject(requireNotNull(slots.current())).getString("source")

  private fun asyncApply(base: String) = FutureTask {
    runCatching { apply(base, "second") }.exceptionOrNull()
  }.also { Thread(it, "SystemProgramRaceCaller").apply { isDaemon = true }.start() }

  @After fun done() {
    pause.unblock()
    if (::program.isInitialized) program.retire()
  }

  @Test fun queuedApplyThatTimesOutMustNotRunWhenWriterIsReleased() {
    val revision = start(timeout = 750)
    beforeResult = { source, epoch -> if (source == "first" && epoch == 1L) pause.block() }
    owner.advance() // Keep the writer busy without putting a deadline on this refresh.
    pause.awaitStart()
    val timeout = runCatching { apply(revision, "second") }.exceptionOrNull()
    assertTrue("expected deadline, got $timeout", timeout is TimeoutException)
    pause.unblock()
    assertEquals(revision, status().getString("revision")) // FIFO fence after cancelled work
    assertFalse("cancelled code was evaluated", "second" in evaluated)
    assertEquals("first@1", owner.value)
    assertEquals("first", durableSource())
  }

  @Test fun deadlineDuringPreflightCannotPublishLater() {
    val revision = start(timeout = 750)
    beforeResult = { source, _ -> if (source == "second") pause.block() }
    val pending = asyncApply(revision)
    pause.awaitStart()
    val timeout = pending.get(4, TimeUnit.SECONDS)
    assertTrue("expected deadline, got $timeout", timeout is TimeoutException)
    pause.unblock()
    assertEquals(revision, status().getString("revision"))
    assertEquals("first", durableSource())
    assertEquals(listOf("first@0"), owner.applied)
  }

  @Test fun queuedInputDuringReleaseCannotDisableNextInstallation() {
    val initial = start()
    owner.beforeUnsubscribe = { pause.block() }
    val reset = FutureTask { program.call("reset", JSONObject().put("base", initial)) }
    Thread(reset).start()
    pause.awaitStart()
    owner.advance()
    pause.unblock()
    val base = reset.get(4, TimeUnit.SECONDS).getString("revision")
    assertFalse(status().getBoolean("active"))
    apply(base, "second")
    owner.advance()
    assertTrue(status().getBoolean("verified"))
    assertEquals("second@2",owner.value)
  }

  @Test fun retirementDuringPreflightIsFinal() {
    val revision = start()
    beforeResult = { source, _ -> if (source == "second") pause.block() }
    val pending = asyncApply(revision)
    pause.awaitStart()
    program.retire()
    assertNull(owner.value)
    pause.unblock()
    assertNotNull(pending.get(4, TimeUnit.SECONDS))
    assertNull(owner.value)
    assertEquals(listOf("first@0"), owner.applied)
    assertEquals("first", durableSource())
    assertEquals("RECOVERY_LOCKED", assertThrows(IllegalStateException::class.java) { status() }.message)
  }

  @Test fun failedEvaluationOfAnObsoleteFrameDoesNotQuarantineTheActiveProgram() {
    val revision = start()
    beforeResult = { _, epoch ->
      if (epoch == 1L) {
        pause.block()
        throw IllegalArgumentException("INVALID_OUTPUT")
      }
    }
    owner.advance()
    pause.awaitStart()
    owner.advance()
    pause.unblock()
    val live = status()
    assertEquals(revision, live.getString("revision"))
    assertTrue(live.getBoolean("verified"))
    assertEquals(0L, live.getLong("rollbacks"))
    assertEquals("first@2", owner.value)
    assertEquals("first", durableSource())
  }

  @Test fun inputChangeAtPublicationRollsBackTrialWithoutPoisoningRetry() {
    val revision = start()
    owner.beforePublish = {
      owner.beforePublish = {}
      owner.advance()
    }
    assertEquals("INPUT_CHANGED", assertThrows(IllegalStateException::class.java) {
      apply(revision, "second")
    }.message)
    assertEquals(revision, status().getString("revision"))
    assertEquals("first", durableSource())
    assertFalse("second@0" in owner.applied)
    assertTrue(apply(revision, "second").getBoolean("verified"))
    assertEquals("second@1", owner.value)
  }

  @Test fun revokedPublisherCannotCompleteInFlightEvaluation() {
    val revision = start()
    beforeResult = { source, _ -> if (source == "second") pause.block() }
    val pending = asyncApply(revision)
    pause.awaitStart()
    permitted = false
    pause.unblock()
    assertEquals("PERMISSION_DENIED", pending.get(4, TimeUnit.SECONDS)?.message)
    assertEquals(listOf("first@0"), owner.applied)
    assertEquals("first", durableSource())
  }

  @Test fun statusCannotKeepARevokedProjectionVerifiedWithoutInputChanges() {
    start()
    assertEquals("first@0", owner.value)
    permitted = false
    assertFalse(status().getBoolean("verified"))
    assertNull(owner.value)
    assertEquals("first", durableSource())
  }

  @Test fun rollbackWatchesTheRestoredPublisherWithoutRequiringAnotherCall() {
    val first = start()
    apply(first, "second")
    beforeResult = { source, epoch ->
      if (source == "second" && epoch == 1L) throw IllegalArgumentException("INVALID_OUTPUT")
    }
    owner.advance()
    // The failed refresh can enqueue its rollback behind our first fence.
    status()
    assertEquals(first, status().getString("revision"))
    assertEquals("first@1", owner.value)
    val reset = CountDownLatch(1)
    owner.afterReset = { previous -> if (previous == "first@1") reset.countDown() }
    deniedUid = 12345
    assertTrue("the retired publisher's timer still owns the rollback", reset.await(6, TimeUnit.SECONDS))
    assertNull(owner.value)
    assertEquals("first", durableSource())
  }
}
