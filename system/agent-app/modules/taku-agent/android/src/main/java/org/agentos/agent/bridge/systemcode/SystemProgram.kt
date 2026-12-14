// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.agentos.agent.bridge.hotbundle.AtomicFile
import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.agentos.agent.bridge.regions.RegionSlots
import org.json.JSONObject
import java.io.File
import java.util.UUID
import org.json.JSONArray
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One serial writer per owner. Ordinary service reads never traverse this executor or wait for
 * user code. Only a validated immutable result crosses back through the owner's publication gate.
 * Code and inverse records live outside both the service's facts and the React application.
 */
internal class SystemProgram(
  private val binding: ProgramOwner,
  dir: File,
  private val evaluate: (String, String) -> String,
  private val enabled: () -> Boolean,
  private val authorized: (JSONObject) -> Boolean,
  private val slots: RegionSlots = RegionSlots(File(dir, "slots")),
  private val callTimeoutMs: Long = 12_000L,
  private val claims: ProgramClaims? = null,
  private val onOrderChanged: (String) -> Unit = {},
) {
  private val writer = Executors.newSingleThreadScheduledExecutor { Thread(it, "Live-${binding.name}").apply { isDaemon = true } }
  private val inverse = AtomicFile(File(dir, "undo.json"))
  private val closed = AtomicBoolean()
  private val scheduled = AtomicBoolean()
  private val revoked = AtomicLong()
  private var permissionCheck: java.util.concurrent.ScheduledFuture<*>? = null
  @Volatile private var subscription: (() -> Unit)? = null
  private var candidate: RegionSlots.Candidate? = null
  private val orderMembers = (if (binding is ProjectionGroup) binding.targets else listOf(binding.name))
    .filter { it == AssistantThreadOrder.TARGET || it == IslandOrder.TARGET }
  // Only the writer changes receipts. A probe, a rejected publication and an identical
  // read-back must never cause a new directory request. A reset is itself a visible change.
  private var served: Receipt? = null
    set(next) {
      val prior = field
      field = next
      for (target in orderMembers) {
        fun order(receipt: Receipt?): String? {
          val output = receipt?.output ?: return null
          val decision = if (binding is ProjectionGroup) output.optJSONObject(target) else output
          return decision?.optJSONArray("order")?.toString()
        }
        if (prior?.activation != next?.activation || order(prior) != order(next)) {
          // Consumer signalling cannot reject an already verified program.
          try { onOrderChanged(target) } catch (_: Exception) { }
        }
      }
    }
  private var lastError: String? = null
  private var rollbacks = 0L
  private var rollbackReason: String? = null
  private var sequence = 0L
  // Content equality does not authorize an edit after A -> B -> A. Also changes on cold restore.
  @Volatile private var activation = UUID.randomUUID().toString()

  /** On this owner's serial executor. Do not hold a registry lock across JS, I/O or a callback. */
  private inline fun <T> reserved(block: () -> T): T {
    claims?.reserve(binding.name)
    try {
      return block()
    } finally {
      if (claims != null && subscription == null) {
        val slot = candidate
        val bytes = if (slot == null || !slot.isCurrent()) slots.current() else slot.program
        if (decode(bytes)?.getString("source").isNullOrEmpty()) claims.release(binding.name)
      }
    }
  }

  // The pointer, not a mutable slot filename, owns an in-flight request. A normal update may
  // reuse the slot while a previous consumer still computes from its authenticated bytes.
  private class Generation(val slot: RegionSlots.Candidate, val token: Long) {
    val evaluations = AtomicLong()
    val failed = AtomicBoolean()
  }
  @Volatile private var published: Generation? = null

  private data class Receipt(val revision: String, val epoch: Long, val output: JSONObject?, val serial: Long,
    val activation: String)

  private fun valid() = !closed.get() && enabled()
  private fun checkLive() = check(valid()) { "RECOVERY_LOCKED" }
  private fun revision() = candidate?.buildId ?: "builtin"
  private fun record(source: String, publisher: JSONObject?) =
    JSONObject().put("schema", "liveos.system-code/1").put("owner", binding.name)
      .put("source", source).apply { if (publisher != null) put("publisher", publisher) }.toString()

  private fun decode(raw: String?): JSONObject? {
    if (raw == null) return null
    val program = JSONObject(raw)
    require(program.optString("schema") == "liveos.system-code/1" &&
      program.optString("owner") == binding.name && program.opt("source") is String) { "DOMAIN_MISMATCH" }
    return program
  }

  private fun run(raw: String?, frame: InputFrame): JSONObject? {
    val program = decode(raw) ?: return null
    val source = program.getString("source")
    if (source.isEmpty()) return null
    check(authorized(program)) { "PERMISSION_DENIED" }
    val result = evaluate(source, frame.facts.toString())
    check(authorized(program)) { "PERMISSION_DENIED" }
    return binding.validate(frame, JSONObject(result))
  }

  private fun checkPermission(raw: String?) {
    val program = decode(raw) ?: return
    check(authorized(program)) { "PERMISSION_DENIED" }
  }

  /** The consumer has already supplied its facts; any invalidation is now ahead of this
   * read in the same serial queue. Read the full vector once, then return just that member.
   * Never send a sibling's data, reuse an answer for different inputs or block UI locks. */
  fun readForOwner(target: String, input: Long, waitMs: Long = 600L): JSONObject {
    check(!closed.get()) { "RECOVERY_LOCKED" }
    val job = writer.submit<JSONObject> {
      checkLive()
      check(claims?.writerFor(target) == binding.name) { "NO_PROGRAM" }
      check(binding is SystemBinding) { "NOT_PROJECTED" }
      // On a cold launch, the remote read can precede listener registration.
      if (candidate == null && subscription == null) refreshIfPossible()
      val installed = candidate ?: error("NO_PROGRAM")
      val ticket = revoked.get()
      val version = activation
      val receipt = served ?: error("UNVERIFIED")
      checkPermission(installed.program)
      val frame = binding.capture()
      val member = if (binding.name == target) frame else frame.children[target] ?: error("UNKNOWN_OWNER")
      check(member.epoch == input && frame.epoch == receipt.epoch) { "INPUT_CHANGED" }
      val actual = binding.effective(frame) ?: error("INPUT_CHANGED")
      val output = if (binding.name == target) actual else actual.getJSONObject(target)
      check(receipt.revision == installed.buildId && receipt.output != null &&
        binding.agrees(receipt.output, actual) && installed.isCurrent() &&
        version == activation && ticket == revoked.get() && valid()) { "STALE_COMMIT" }
      JSONObject().put("revision", receipt.revision).put("activation", version).put("output", output)
    }
    return try { job.get(waitMs, TimeUnit.MILLISECONDS) }
    catch (e: TimeoutException) { job.cancel(false); throw e }
    catch (e: ExecutionException) { throw e.cause ?: e }
    catch (e: InterruptedException) { job.cancel(false); Thread.currentThread().interrupt(); throw e }
  }

  /** Called only by the authenticated broker transport. Never queue an actual turn on the
   * publisher, retain its prompt, or blame a successor for a previous generation's error. */
  fun invoke(facts: JSONObject): JSONObject {
    val owner = binding as? RequestBinding ?: error("NOT_CALLABLE")
    val frame = owner.request(facts)
    val lease = published ?: error("NO_PROGRAM")
    // A fault in B must not cancel calls already leased from A. Global recovery is checked by
    // valid(), publisher revocation by run(), and a program fault by that generation alone.
    fun available() = valid() && !lease.failed.get()
    check(available()) { "NOT_AVAILABLE" }
    val output = try {
      checkNotNull(run(lease.slot.program, frame)) { "NO_PROGRAM" }
    } catch (failure: Exception) {
      if (available() && failure.message != "PERMISSION_DENIED" && lease.failed.compareAndSet(false, true)) {
        submitChange {
          if (published === lease && lease.slot.isCurrent()) {
            // A transport interruption cannot poison a healthy committed implementation.
            if (!lease.slot.fail(failure)) lease.failed.set(false)
          }
        }
      }
      throw failure
    }
    check(available()) { "NOT_AVAILABLE" }
    lease.evaluations.incrementAndGet()
    return JSONObject().put("revision", lease.slot.buildId).put("output", output)
  }

  private fun observe() {
    if (binding is RequestBinding && !binding.listening) {
      subscription?.invoke()
      subscription = null
    }
    if (!closed.get() && subscription == null) subscription = binding.listen(::invalidate)
  }

  private fun monitorPublisher(program: String?) {
    permissionCheck?.cancel(false)
    permissionCheck = null
    if (decode(program)?.has("publisher") != true || closed.get()) return
    permissionCheck = writer.scheduleWithFixedDelay({
      if (!closed.get() && runCatching { checkPermission(program); valid() }.getOrDefault(false).not()) {
        lastError = "PERMISSION_DENIED"
        stop()
      }
    }, 2, 2, TimeUnit.SECONDS)
  }

  private fun submitChange(onDequeued: () -> Unit = {}, block: () -> Unit) {
    if (closed.get()) return
    try {
      writer.execute {
        // An old invalidation can be queued just before unsubscribe. Clear its coalescing
        // flag even when the previous lease has been released and this callback is discarded.
        onDequeued()
        if (!closed.get() && claims?.holds(binding.name) != false) reserved(block)
      }
    } catch (e: RejectedExecutionException) {
      if (!closed.get()) throw e
    }
  }

  private fun stop() {
    published = null
    permissionCheck?.cancel(false)
    permissionCheck = null
    subscription?.invoke()
    subscription = null
    if (!closed.get()) binding.reset()
    served = null
  }

  // Listener callbacks may arrive on a Binder, UI or data producer thread. Capture facts only
  // when the queued job starts, and keep at most one successor while an evaluation is running.
  private fun invalidate() {
    if (closed.get() || !scheduled.compareAndSet(false, true)) return
    submitChange(onDequeued = { scheduled.set(false) }) {
      if (!valid()) { stop(); return@submitChange }
      try { refresh() } catch (e: Exception) { lastError = errorCode(e) }
    }
  }

  /** Called only for owners with a slot ledger, never to create trust on a status read. */
  fun restore() = invalidate()

  fun retire() {
    if (!closed.compareAndSet(false, true)) return
    revoked.incrementAndGet()
    published = null
    if (claims?.holds(binding.name) != false) binding.reset()
    writer.execute { stop() }
    writer.shutdown()
  }

  private fun rollback(reason: String) {
    // This may run from the independent watchdog while the writer is blocked. Invalidate any
    // publication ticket before reverting the native projection. No untrusted code runs here.
    if (closed.get()) return
    revoked.incrementAndGet()
    activation = UUID.randomUUID().toString()
    published = null
    binding.reset()
    submitChange {
      rollbacks++
      rollbackReason = reason
      permissionCheck?.cancel(false)
      permissionCheck = null
      served = null
      lastError = reason
      if (valid()) refreshIfPossible()
    }
  }

  private fun active(): RegionSlots.Candidate {
    val held = candidate
    if (held != null && held.isCurrent()) return held
    return slots.start(::rollback).also { candidate = it }
  }

  private fun refreshIfPossible() {
    try { refresh() } catch (e: Exception) { lastError = errorCode(e) }
  }

  private fun refresh() {
    checkLive()
    // A read of an inactive slot must not subscribe to unavailable sources or reset their
    // siblings. A rollback can also land on the built-in implementation while disconnected.
    val held = candidate?.takeIf { it.isCurrent() }
    val raw = if (held == null) slots.current() else held.program
    if (decode(raw)?.getString("source").isNullOrEmpty()) {
      val slot = active()
      if (decode(slot.program)?.getString("source").isNullOrEmpty()) {
        if (slot.program != null) check(slot.commit()) { "STALE_COMMIT" }
        if (subscription != null || served != null) stop()
        lastError = null
        return
      }
    }
    observe()
    // A disconnected owner cannot acknowledge a revision. Do not arm a trial merely because
    // the phone booted or an Agent queried a service for which access has not been granted.
    val frame = try { binding.capture() } catch (e: Exception) {
      binding.reset()
      served = null
      throw e
    }
    val slot = active()
    val source = slot.program
    if (source == null || decode(source)?.getString("source").isNullOrEmpty()) {
      if (source != null) check(slot.commit()) { "STALE_COMMIT" }
      lastError = null
      stop()
      return
    }
    try {
      val output = run(source, frame)
      deliver(slot, frame, output)
      if (permissionCheck == null) monitorPublisher(source)
      lastError = null
    } catch (e: Exception) {
      if (closed.get()) throw e
      val current = runCatching { binding.capture().epoch }.getOrNull()
      when {
        e.message in setOf("PERMISSION_DENIED", "RECOVERY_LOCKED") -> stop()
        current == null -> { binding.reset(); served = null }
        current != frame.epoch || e.message == "INPUT_CHANGED" -> invalidate()
        else -> {
          if (slot.isCurrent()) slot.fail(e)
          binding.reset()
          served = null
        }
      }
      throw e
    }
  }

  private fun deliver(slot: RegionSlots.Candidate, frame: InputFrame, output: JSONObject?, claim: () -> Boolean = { true }) {
    checkLive()
    checkPermission(slot.program)
    check(slot.isCurrent()) { "STALE_COMMIT" }
    val ticket = revoked.get()
    val receipt = Receipt(slot.buildId, frame.epoch, output, ++sequence, activation)
    if (binding is RequestBinding) {
      // The ABI check and live listener must both succeed before this generation accepts an
      // invocation. Neither is evidence that a real turn was served. Only the broker owns that.
      check(subscription != null && binding.listening) { "BROKER_BIND_FAILED" }
      check(output != null && claim()) { "CANCELLED" }
      check(valid() && revoked.get() == ticket && slot.commit()) { "STALE_COMMIT" }
      if (published?.slot !== slot) published = Generation(slot, ticket)
      served = receipt
      return
    }
    check(binding is SystemBinding)
    val accepted = AtomicBoolean()
    val installed = binding.publish(frame, output) {
      !closed.get() && revoked.get() == ticket && accepted.compareAndSet(false, true) && claim()
    }
    check(installed && accepted.get()) { "INPUT_CHANGED" }
    val actual = binding.effective(frame) ?: error("INPUT_CHANGED")
    check(output != null && binding.agrees(output, actual)) { "OWNER_MISMATCH" }
    if (closed.get() || revoked.get() != ticket || !valid() || !slot.commit()) {
      if (!closed.get()) binding.reset()
      error("STALE_COMMIT")
    }
    served = receipt
  }

  private fun journal(): JSONObject {
    if (!inverse.file.exists()) return JSONObject()
    require(inverse.file.length() in 1..524288L) { "INVALID_UNDO" }
    return JSONObject(String(org.agentos.agent.bridge.hotbundle.BoundedFiles.readManifest(inverse.file, 524288), Charsets.UTF_8))
  }

  private fun replace(source: String, publisher: JSONObject?, undo: Boolean, pending: AtomicBoolean) {
    checkLive()
    val raw = if (undo) {
      val prior = journal().optJSONObject(revision()) ?: error("NOTHING_TO_UNDO")
      slots.predecessor(revision(), prior) ?: record("", null)
    } else record(source, publisher)
    checkPermission(raw)
    val nextId = sha256Hex(raw.toByteArray())
    require(nextId != revision()) { "SAME_REVISION" }
    // A bad preflight cannot discard the previous inverse or poison an unrelated live version.
    val checkpoint = slots.checkpoint(nextId)
    val (id, preview) = slots.stageChecked(raw) { signed ->
      val clearing = decode(signed)?.getString("source").isNullOrEmpty()
      val frame = if (clearing) null else binding.capture()
      val output = frame?.let { run(signed, it) }
      checkLive()
      checkPermission(signed)
      check(pending.get()) { "CANCELLED" }
      if (frame != null) check(binding.capture().epoch == frame.epoch) { "INPUT_CHANGED" }
      frame to output
    }
    var promoted: RegionSlots.Candidate? = null
    try {
      val (frame, output) = preview
      val verified = slots.prepared(id)
      check(verified == raw && nextId == id) { "STAGED_BYTES_CHANGED" }
      val old = runCatching { journal() }.getOrElse { JSONObject() }
      val inverseSet = JSONObject().put(id, checkpoint)
      old.optJSONObject(revision())?.let { inverseSet.put(revision(), it) }
      inverse.write(inverseSet.toString().toByteArray())
      checkLive()
      checkPermission(raw)
      check(pending.get()) { "CANCELLED" }
      if (frame != null) check(binding.capture().epoch == frame.epoch) { "INPUT_CHANGED" }
      // Bind before promotion. An unavailable IPC endpoint is a host problem and may be
      // retried with the exact same signed bytes.
      if (binding is RequestBinding && frame != null) observe()
      val picked = slots.launch(::rollback)
      candidate = picked
      promoted = picked.requirePromotion(id, verified)
      activation = UUID.randomUUID().toString()
      if (frame != null) {
        observe()
        deliver(picked, frame, output) { pending.compareAndSet(true, false) }
        monitorPublisher(picked.program)
        // Close the interval between capture and subscribing, without forcing a second commit.
        if (runCatching { binding.capture().epoch }.getOrNull() != frame.epoch) invalidate()
      } else {
        checkLive()
        checkPermission(picked.program)
        check(pending.compareAndSet(true, false)) { "CANCELLED" }
        stop()
        check(valid() && picked.commit()) { "STALE_COMMIT" }
      }
      lastError = null
    } catch (e: Exception) {
      if (promoted == null) slots.abandon(id)
      else if (promoted.isCurrent()) {
        if (e.message in setOf("INPUT_CHANGED", "PERMISSION_DENIED", "RECOVERY_LOCKED", "CANCELLED")) {
          promoted.fail(IllegalStateException("LOST_TARGET"))
        } else promoted.fail(e)
      }
      throw e
    }
  }

  private fun describe(read: Boolean): JSONObject {
    val record = decode(candidate?.program)
    if (record != null && !authorized(record)) {
      lastError = "PERMISSION_DENIED"
      stop()
    }
    val frame = runCatching { binding.capture() }
    val receipt = served
    val now = frame.getOrNull()
    val projection = binding as? SystemBinding
    val actual = now?.let { runCatching { projection?.effective(it) }.getOrNull() }
    val current = receipt != null && receipt.revision == revision() &&
      now?.epoch == receipt.epoch && valid() && candidate?.isCurrent() == true &&
      actual != null && receipt.output != null && binding is SystemBinding && binding.agrees(receipt.output, actual)
    val result = JSONObject().put("target", binding.name).put("revision", revision())
      .put("active", !record?.optString("source").isNullOrEmpty())
      .put("available", now != null).put("verified", current)
      .put("epoch", now?.epoch ?: JSONObject.NULL)
      .put("commit", receipt?.serial ?: 0L).put("rollbacks", rollbacks)
      .put("rollbackReason", rollbackReason ?: JSONObject.NULL)
      .put("error", frame.exceptionOrNull()?.let(::errorCode) ?: lastError ?: JSONObject.NULL)
    if (binding is RemoteOrderBinding) result.put("activation", activation)
    if (binding is ProjectionGroup) {
      result.put("activation", activation).put("targets", JSONArray(binding.targets))
    }
    if (binding is RequestBinding) {
      val lease = published
      val ready = lease != null && lease.slot === candidate && binding.listening && valid() &&
        lease.token == revoked.get() && !lease.failed.get() && lease.slot.isCurrent()
      result.put("mode", "perRequest").put("ready", ready)
        .put("evaluations", if (ready) lease!!.evaluations.get() else 0L)
    }
    if (read) {
      result.put("source", record?.getString("source").orEmpty())
      if (current) result.put("output", receipt?.output ?: JSONObject.NULL)
      result.put("effective", actual ?: JSONObject.NULL)
    }
    return result
  }

  fun call(method: String, args: JSONObject, publisher: JSONObject? = null): JSONObject {
    check(!closed.get()) { "RECOVERY_LOCKED" }
    val pending = AtomicBoolean(true)
    val job = writer.submit<JSONObject> {
      reserved {
        checkLive()
        check(pending.get()) { "CANCELLED" }
        if (candidate == null || candidate?.isCurrent() != true) {
          val raw = slots.current()
          if (raw == null) {
            if (active().program != null) refreshIfPossible()
          } else if (decode(raw)?.getString("source").isNullOrEmpty()) {
            // An inactive signed tombstone needs no listener and cannot reset another member.
            active()
          } else if (runCatching { binding.capture() }.isSuccess) refreshIfPossible()
          else {
            observe()
            if (method == "read" || method == "status") {
              return@reserved describe(false).put("revision", sha256Hex(raw.toByteArray()))
                .put("active", decode(raw)?.optString("source")?.isNotEmpty() == true)
                .apply { if (method == "read") put("source", decode(raw)?.getString("source").orEmpty()) }
            }
            check(method == "reset" || method == "undo") { "OWNER_UNAVAILABLE" }
            active()
          }
        }
        when (method) {
          "status", "read" -> describe(method == "read")
          "snapshot" -> binding.capture().let { JSONObject().put("epoch", it.epoch).put("facts", it.facts) }
          "verify" -> { refresh(); describe(true) }
          "apply", "probe", "reset", "undo" -> {
            check(pending.get()) { "CANCELLED" }
            require(args.optString("base") == revision()) { "STALE_REVISION" }
            if (binding is ProjectionGroup || binding is RemoteOrderBinding)
              require(args.opt("activation") == activation) { "STALE_ACTIVATION" }
            val source = if (method in setOf("apply", "probe")) {
              val value = (args.opt("source") as? String)?.trim().orEmpty()
              require(value.length in 3..32768 && value.toByteArray().size <= 49152) { "INVALID_SOURCE" }
              value
            } else ""
            if (method == "probe") {
              val frame = if (binding is RequestBinding && args.has("facts"))
                binding.request(args.getJSONObject("facts")) else binding.capture()
              val output = run(record(source, publisher), frame)
              JSONObject().put("epoch", frame.epoch).put("output", output).put("trialOnly", true)
            } else {
              replace(source, publisher, method == "undo", pending)
              describe(true)
            }
          }
          else -> error("UNKNOWN_METHOD")
        }
      }
    }
    return try { job.get(callTimeoutMs, TimeUnit.MILLISECONDS) }
    catch (e: ExecutionException) { throw e.cause ?: e }
    catch (e: TimeoutException) {
      if (pending.compareAndSet(true, false)) job.cancel(false)
      throw e
    } catch (e: InterruptedException) {
      if (pending.compareAndSet(true, false)) job.cancel(false)
      Thread.currentThread().interrupt()
      throw e
    }
  }

  private fun errorCode(e: Throwable) = e.message?.takeIf { it.matches(Regex("[A-Z0-9_]{2,64}")) } ?: "PROGRAM_FAILED"
}
