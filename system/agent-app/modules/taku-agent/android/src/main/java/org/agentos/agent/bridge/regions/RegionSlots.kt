// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

import java.io.File
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import org.agentos.agent.bridge.hotbundle.*
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Worker-thread API for one complete region program. The owner supplies a distinct private
 * directory per user/region. No main-host signing key, inbox or React module registry is used.
 * The ingress authorizes the author and validates the program contract before calling stage().
 */
class RegionSlots internal constructor(
  private val root: File,
  private val scheduler: HotBundleScheduler,
) {
  constructor(root: File) : this(root, timer)

  private val gate = gates.computeIfAbsent(root.canonicalPath) { Gate() }
  private val pair by lazy { loadKey(root) }
  private val verifier by lazy { HotBundleVerifier(TrustAnchors.fromSpki(pair.public.encoded)) }
  private val manager by lazy {
    HotBundleSlotManager(root, verifier, clock = gate::now, splitSupported = { false })
  }

  /** Content identity is independent of the revision. Retrying a poisoned package stays banned.
   * Undoing to an earlier healthy program signs its original bytes at a fresh rollback index. */
  fun stage(program: String): String = stageChecked(program) { Unit }.first

  /** Trial the exact authenticated bytes before displacing any usable fallback. */
  internal fun <T : Any> stageChecked(program: String, inspect: (String) -> T): Pair<String, T> = synchronized(gate) {
    var failed: Exception? = null
    var checked: T? = null
    try {
      val bytes = program.toByteArray()
      require(bytes.size in 1..MAX_BYTES && '\u0000' !in program && String(bytes, Charsets.UTF_8) == program) {
        "INVALID_PROGRAM_SIZE_OR_ENCODING"
      }
      val json = JSONTokener(program)
      require(json.nextValue() is JSONObject && json.nextClean() == '\u0000') { "INVALID_PROGRAM_JSON" }
      val id = sha256Hex(bytes)
      val state = manager.state()
      require(manager.enabled) { "DISABLED" }
      require(state.pending == null) { "PENDING_IN_PROGRESS" }
      val highest = maxOf(state.rollbackFloor, state.goldenLock?.indexAtLock ?: 0L,
        state.slots.values.maxOfOrNull { it.rollbackIndex } ?: 0L)
      require(highest < Long.MAX_VALUE) { "ROLLBACK_INDEX_EXHAUSTED" }
      val payload = JSONObject().put("schema", HotBundleManifest.PAYLOAD_SCHEMA)
        .put("buildId", id).put("rollbackIndex", highest + 1).put("minAbi", HotBundleAbi.HOST)
        .put("bundle", JSONObject().put("file", HotBundleManifest.BUNDLE_FILE)
          .put("size", bytes.size).put("sha256", id)).toString()
      val signature = Signature.getInstance(ALGORITHM).run {
        initSign(pair.private)
        update(payload.toByteArray())
        sign()
      }
      val envelope = JSONObject().put("schema", HotBundleManifest.ENVELOPE_SCHEMA)
        .put("payload", payload).put("signature", JSONObject().put("alg", "ed25519")
          .put("keyId", TrustAnchors.keyId(pair.public.encoded))
          .put("value", Base64.getEncoder().encodeToString(signature))).toString()
      val result = manager.stageChecked(envelope.toByteArray(), bytes.inputStream()) { manifest, file ->
        val data = BoundedFiles.readManifest(file, MAX_BYTES)
        require(manifest.buildId == id && manifest.sha256 == id && data.contentEquals(bytes)) { "STAGED_BYTES_CHANGED" }
        try {
          checked = inspect(String(data, Charsets.UTF_8))
        } catch (error: Exception) {
          failed = error
          throw HotBundleRejected("PREFLIGHT_FAILED", "owner rejected candidate")
        }
      }
      when (result) {
        is StageResult.Staged -> result.manifest.buildId to checkNotNull(checked)
        is StageResult.Rejected -> throw IllegalArgumentException(result.code)
      }
    } catch (e: Exception) {
      failed?.let { throw it }
      if (e is IllegalArgumentException) throw e
      throw IllegalArgumentException("REGION_STAGE_FAILED", e)
    }
  }

  /** A read does not promote a pending package, count as a restart or acknowledge a trial. */
  fun current(): String? = synchronized(gate) {
    if (!manager.enabled) return null
    val state = manager.state()
    val slot = state.lastGood
    val record = state.record(slot) ?: return null
    if (state.goldenLock != null || !record.committed || record.buildId in manager.quarantined()) return null
    runCatching { verifiedProgram(slot, record) }.getOrNull()
  }

  /** At boot the ownership index must distinguish an empty slot from a damaged proof.
   * A bad record cannot authorize a different writer to take over the same services. */
  internal fun recoveredProgram(): String? = synchronized(gate) {
    check(manager.enabled) { "DISABLED" }
    var state = manager.state()
    check(state.lastEvent != "state-corrupt" && state.goldenLock == null) { "RECOVERY_LOCKED" }
    // A cold launch must retain the existing A/B rescue behaviour. Run the same slot selector
    // for a dead trial or a damaged committed program, without promoting an unfinished preflight.
    // Keep this check unarmed until there is a real consumer, then verify its chosen bytes again.
    if (state.status == SlotStatus.TRIAL || state.lastGood != Slot.BUILTIN && current() == null) {
      val plan = manager.resolveForLaunch(promotePending = false, armed = false)
      state = manager.state()
      check(plan.reason != "resolve-error" && state.goldenLock == null &&
        !plan.trial && state.lastGood == plan.slot && state.active == plan.slot) { "RECOVERY_LOCKED" }
    }
    if (state.lastGood == Slot.BUILTIN) return null
    val record = checkNotNull(state.record(state.lastGood)) { "MISSING_PREDECESSOR" }
    check(record.committed && record.buildId !in manager.quarantined()) { "UNTRUSTED_PREDECESSOR" }
    verifiedProgram(state.lastGood, record)
  }

  /** Seal the *verified last-good* bytes before staging can overwrite the inactive slot.
   * This detached proof is never a loadable manifest. Undo still has to pass ordinary stage,
   * quarantine, promotion, consumer acknowledgement and watchdog checks at a fresh index. */
  internal fun checkpoint(successor: String): JSONObject = synchronized(gate) {
    require(successor.matches(Regex("[0-9a-f]{64}"))) { "INVALID_SUCCESSOR" }
    val previous = current()
    check(previous != null || manager.state().lastGood == Slot.BUILTIN) { "NO_VERIFIED_PREDECESSOR" }
    val signed = Signature.getInstance(ALGORITHM).run {
      initSign(pair.private)
      update(undoBytes(successor, previous))
      sign()
    }
    JSONObject().put("value", previous ?: JSONObject.NULL)
      .put("proof", Base64.getEncoder().encodeToString(signed))
  }

  internal fun predecessor(successor: String, record: JSONObject): String? = synchronized(gate) {
    val previous = if (record.isNull("value")) null else record.getString("value")
    val proof = Base64.getDecoder().decode(record.getString("proof"))
    require(Signature.getInstance(ALGORITHM).run {
      initVerify(pair.public)
      update(undoBytes(successor, previous))
      verify(proof)
    }) { "INVALID_UNDO" }
    previous
  }

  private fun undoBytes(successor: String, previous: String?) =
    ("liveos.undo/1\n" + successor + "\n" + (previous?.let { sha256Hex(it.toByteArray()) } ?: "builtin")).toByteArray()

  /** A worker may exercise the signed pending bytes in isolation without promoting or arming them. */
  fun prepared(buildId: String): String = synchronized(gate) {
    require(manager.enabled) { "DISABLED" }
    val state = manager.state()
    val slot = requireNotNull(state.pending) { "NO_PENDING" }
    val record = requireNotNull(state.record(slot)) { "NO_PENDING" }
    require(slot != state.active && record.buildId == buildId && !record.committed) { "STALE_PENDING" }
    require(state.goldenLock == null && record.rollbackIndex > state.rollbackFloor &&
      buildId !in manager.quarantined()) { "PENDING_NOT_ADMITTED" }
    try {
      verifiedProgram(slot, record)
    } catch (e: Exception) {
      throw IllegalArgumentException("PENDING_VERIFICATION_FAILED", e)
    }
  }

  /** Failed preflight must not blacklist a program or discard another author's revision. */
  fun abandon(buildId: String): Boolean = synchronized(gate) { manager.discardPending(buildId) }

  /** Cold start never promotes a preflight interrupted by process death or power loss. */
  fun start(onRollback: (String) -> Unit): Candidate = synchronized(gate) {
    if (manager.enabled) manager.discardPending(null)
    resolve(false, onRollback)
  }

  /** Called after a successful preflight or a rollback. Only this path promotes a pending slot. */
  fun launch(onRollback: (String) -> Unit): Candidate = synchronized(gate) { resolve(true, onRollback) }

  private fun resolve(promote: Boolean, onRollback: (String) -> Unit): Candidate {
    val plan = manager.resolveForLaunch(promotePending = promote, armed = true)
    val watchdog = HotBundleWatchdog(manager, scheduler, { onRollback(it.reason) }, commitTimeoutMs = 3000L)
    val program = if (plan.slot == Slot.BUILTIN) null else {
      try {
        val record = requireNotNull(manager.state().record(plan.slot))
        check(record.buildId == plan.buildId && manager.isCurrentLaunch(plan)) { "STALE_REGION_LAUNCH" }
        verifiedProgram(plan.slot, record).also { watchdog.arm(plan) }
      } catch (error: Exception) {
        watchdog.disarm()
        manager.rejectLaunch(plan, "region-launch-failed")?.let { onRollback(it.reason) }
        throw IllegalStateException("REGION_LAUNCH_FAILED", error)
      }
    }
    return Candidate(plan, program, watchdog, onRollback)
  }

  inner class Candidate internal constructor(
    private val plan: LaunchPlan,
    val program: String?,
    private val watchdog: HotBundleWatchdog,
    private val notify: (String) -> Unit,
  ) {
    val buildId: String get() = plan.buildId ?: Slot.BUILTIN.id
    val trial: Boolean get() = plan.trial
    val reason: String get() = plan.reason

    /** resolveForLaunch can legitimately hand back last_good if a staged file was damaged.
     * Such a recovery must never transfer responsibility for the failed edit to last_good. */
    internal fun requirePromotion(expectedId: String, verified: String): Candidate = apply {
      check(plan.trial && buildId == expectedId && program == verified && isCurrent()) { "ACTIVATION_FAILED" }
    }

    /** Consult the slot ledger, not merely the in-memory candidate. Worker thread only. */
    fun isCurrent(): Boolean = synchronized(gate) {
      if (!manager.enabled) return false
      val state = manager.state()
      if (state.active != plan.slot) return false
      if (state.goldenLock != null) return plan.slot == Slot.BUILTIN && plan.reason.startsWith("golden-locked:")
      val launch = state.launch ?: return false
      launch.at == plan.launchAt && launch.slot == plan.slot && launch.buildId == plan.buildId &&
        state.record(state.active)?.buildId == plan.buildId && buildId !in manager.quarantined()
    }

    /** The host supplies this acknowledgement only after the target itself has rendered. */
    fun commit(): Boolean = synchronized(gate) {
      if (!isCurrent()) return false
      plan.slot == Slot.BUILTIN || (watchdog.commitReady(plan) !is CommitResult.Ignored && isCurrent())
    }

    /** Applies even after commit. Stale, duplicate and late rejection signals are inert. */
    fun reject(reason: String): Boolean {
      val code = reason.takeIf { ERROR_CODE.matches(it) } ?: "region-runtime-failed"
      return rollback { manager.rejectLaunch(plan, code) }
    }

    /** Only native host errors can interrupt a trial. The isolated evaluator never forwards
     * program exception messages. Execution and actual watchdog timeouts remain hard faults. */
    internal fun fail(failure: Exception): Boolean {
      val error = if (failure is ExecutionException) failure.cause else failure
      val interrupted = error is TimeoutException || error is InterruptedException ||
        (error is IllegalStateException && error.message in HOST_INTERRUPTS)
      return if (interrupted) rollback { manager.interruptTrial(plan) } else reject("region-failed")
    }

    private fun rollback(transition: () -> RollbackEvent?): Boolean {
      val rollback = synchronized(gate) { transition()?.also { watchdog.disarm() } } ?: return false
      notify(rollback.reason)
      return true
    }
  }

  /** Verify exactly the bytes we return instead of re-opening a previously checked pathname. */
  private fun verifiedProgram(slot: Slot, record: SlotRecord): String {
    val dir = File(root, requireNotNull(slot.dirName))
    val manifest = verifier.verifyEnvelope(BoundedFiles.readManifest(File(dir, HotBundleSlotManager.MANIFEST_FILE)))
    require(!manifest.split && manifest.buildId == record.buildId && manifest.rollbackIndex == record.rollbackIndex &&
      manifest.size == record.size && manifest.sha256 == record.sha256 && manifest.buildId == manifest.sha256) { "REGION_MANIFEST_MISMATCH" }
    val bytes = BoundedFiles.readManifest(File(dir, HotBundleManifest.BUNDLE_FILE), MAX_BYTES)
    require(bytes.size.toLong() == record.size && sha256Hex(bytes) == record.sha256) { "REGION_CONTENT_MISMATCH" }
    return String(bytes, Charsets.UTF_8)
  }

  /** Distinct launch stamps even for two activations of the same content in one millisecond. */
  private class Gate {
    private val last = AtomicLong()
    fun now(): Long = last.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }
  }

  private companion object {
    const val MAX_BYTES = 1024 * 1024
    const val ALGORITHM = "Ed25519"
    val ERROR_CODE = Regex("[a-zA-Z0-9._:-]{1,80}")
    val HOST_INTERRUPTS = setOf(
      "INPUT_BUSY", "LOST_TARGET", "TARGET_NOT_VISIBLE", "RECOVERY_LOCKED", "BROKER_BIND_FAILED",
      "REGION_BIND", "REGION_SEND", "REGION_CANCELLED", "REGION_UNAVAILABLE", "REGION_UNSUPPORTED",
    )
    val gates = ConcurrentHashMap<String, Gate>()
    val executor = ScheduledThreadPoolExecutor(2) { r ->
      Thread(r, "RegionHealth").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    val timer = HotBundleScheduler { delay, task ->
      val future = executor.schedule(task, delay, TimeUnit.MILLISECONDS)
      Cancellable { future.cancel(false) }
    }

    /** One atomic record for both halves. Fail closed on missing/corrupt trust for an existing
     * domain. Its private directory and keys are never visible to the executing program. */
    fun loadKey(root: File): KeyPair {
      BoundedFiles.rejectSymlink(root)
      require(root.isDirectory || root.mkdirs()) { "REGION_STORAGE" }
      Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("rwx------"))
      val file = File(root, "region.ed25519")
      val lock = File(root, ".region-key.lock")
      BoundedFiles.rejectSymlink(lock)
      RandomAccessFile(lock, "rw").use { raf ->
        raf.channel.lock().use {
          BoundedFiles.rejectSymlink(file)
          val key = if (file.exists()) {
            BoundedFiles.readManifest(file, 512)
          } else {
            require(!File(root, HotBundleSlotManager.STATE_FILE).exists()) { "REGION_KEY_MISSING" }
            RegionKey.generate().also { AtomicFile(file).write(it) }
          }
          try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
            val factory = KeyFactory.getInstance(ALGORITHM)
            val spki = factory.generatePublic(X509EncodedKeySpec(key.copyOfRange(0, 44)))
            val pkcs8 = factory.generatePrivate(PKCS8EncodedKeySpec(key.copyOfRange(44, key.size)))
            val challenge = "region-domain-key-check".toByteArray()
            val proof = Signature.getInstance(ALGORITHM).run { initSign(pkcs8); update(challenge); sign() }
            require(Signature.getInstance(ALGORITHM).run { initVerify(spki); update(challenge); verify(proof) }) {
              "REGION_KEY_MISMATCH"
            }
            return KeyPair(spki, pkcs8)
          } finally {
            key.fill(0)
          }
        }
      }
    }
  }
}

/**
 * SPKI followed by PKCS#8. Same fallback as the phone broker's HotPatchSigner.Ed25519Math:
 * some Android providers can sign and verify Ed25519 but expose no KeyPairGenerator for it.
 * Only derive the public half here. All signing and verification use the platform provider.
 */
internal object RegionKey {
  fun generate(): ByteArray {
    try {
      val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
      val public = pair.public.encoded
      val private = pair.private.encoded
      if (public?.size == 44 && private != null) return public + private
    } catch (_: java.security.GeneralSecurityException) {
      // Fall through to RFC 8032 seed generation.
    }
    val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return try {
      Base64.getDecoder().decode("MCowBQYDK2VwAyEA") + publicKey(seed) +
        Base64.getDecoder().decode("MC4CAQAwBQYDK2VwBCIEIA==") + seed
    } finally {
      seed.fill(0)
    }
  }

  fun publicKey(seed: ByteArray): ByteArray {
    val p = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    val twiceD = BigInteger.valueOf(-121665).shiftLeft(1) * BigInteger.valueOf(121666).modInverse(p)
    val x = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
    val y = BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960")
    fun add(u: Array<BigInteger>, v: Array<BigInteger>): Array<BigInteger> {
      val a = (u[1] - u[0]) * (v[1] - v[0])
      val b = (u[1] + u[0]) * (v[1] + v[0])
      val c = u[3] * v[3] * twiceD
      val d = (u[2] * v[2]).shiftLeft(1)
      return arrayOf(((b - a) * (d - c)).mod(p), ((d + c) * (b + a)).mod(p),
        ((d - c) * (d + c)).mod(p), ((b - a) * (b + a)).mod(p))
    }
    val scalar = MessageDigest.getInstance("SHA-512").digest(seed).copyOf(32)
    scalar[0] = (scalar[0].toInt() and 248).toByte()
    scalar[31] = ((scalar[31].toInt() and 63) or 64).toByte()
    var point = arrayOf(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    var step = arrayOf(x, y, BigInteger.ONE, (x * y).mod(p))
    for (bit in 0 until 255) {
      if (scalar[bit / 8].toInt() and (1 shl (bit % 8)) != 0) point = add(point, step)
      step = add(step, step)
    }
    scalar.fill(0)
    val inverse = point[2].modInverse(p)
    val out = (point[1] * inverse).mod(p).toByteArray().reversedArray().copyOf(32)
    if ((point[0] * inverse).mod(p).testBit(0)) out[31] = (out[31].toInt() or 128).toByte()
    return out
  }
}
