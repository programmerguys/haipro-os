package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject

/** Where React Native should load JS from for this process. A null [bundlePath] means the APK asset. */
data class LaunchPlan(
  val slot: Slot,
  val bundlePath: String?,
  val buildId: String?,
  val trial: Boolean,
  val launchAt: Long,
  val drill: String?,
  val reason: String,
  /**
   * Split slots: absolute layer paths in load order — vendor, then app (manifest v2) or vendor, overlay,
   * app (manifest v3) — loaded into the one Hermes runtime by [HotBundleSplitLoader]; [bundlePath] is then
   * null so the single-file seam can never hand React Native half a split build. Taken from the signed
   * manifest's layer list, never from whatever files a directory happens to hold.
   */
  val layers: List<String> = emptyList(),
) {
  val split: Boolean get() = layers.isNotEmpty()

  companion object {
    fun builtin(at: Long, reason: String) = LaunchPlan(Slot.BUILTIN, null, null, false, at, null, reason)
  }
}

/** A fallback the manager performed; the runtime reloads React Native onto [to]. */
data class RollbackEvent(val from: Slot, val badBuildId: String?, val to: Slot, val reason: String)

sealed class StageResult {
  data class Staged(val slot: Slot, val manifest: HotBundleManifest, val verityDigest: String?) : StageResult()
  data class Rejected(val code: String, val detail: String) : StageResult()
}

sealed class CommitResult {
  data class Committed(val slot: Slot, val buildId: String, val rollbackFloor: Long) : CommitResult()
  /** Nothing in TRIAL: the active bundle was already committed (or is the APK's own). */
  object AlreadyCommitted : CommitResult()
  data class Ignored(val reason: String) : CommitResult()
}

/**
 * A/B hot-bundle slots with a watchdog-driven commit protocol, modelled on Android's A/B system update
 * (boot_control: mark-active → boot → markBootSuccessful, else fall back) and AVB's rollback index.
 *
 * Layout under [root] (`files/hot_slots`):
 * ```
 * slot_a/{index.android.bundle, manifest.json}
 * slot_b/{index.android.bundle, manifest.json}
 * active_slot.json      state, atomic temp+fsync+rename
 * quarantine.list       build ids that must never run again
 * archive/              small JSON records of slots reset by an APK upgrade (newest [ARCHIVE_KEEP])
 * disabled              operator kill switch: always launch the APK bundle
 * auto_cut              opt-in: hot-cut a staged inbox push without waiting for a restart
 * .lock                 cross-process lock
 * ```
 * Every mutation runs under an in-process lock plus an exclusive file lock, re-reads the state from
 * disk and writes it back atomically, so concurrent callers and other processes never lose an update.
 *
 * Anti-brick fuses on top of the A/B protocol (Live-OS hardening):
 * - APK upgrade: every transaction first compares the state's [ApkFingerprint] with the running APK's;
 *   on a change the slots are deleted and the state reset to the APK bundle (rollback floor and
 *   quarantine kept; nothing outside [root] touched), so old hot JS never overrides a newer APK.
 * - Crash fuse: [FAULT_LIMIT] hot-slot faults (crash, first-frame timeout, death before commit) within
 *   [FAULT_WINDOW_MS] set [GoldenLock]: the APK bundle runs until a build signed above every index seen
 *   so far is staged, [clearGoldenLock] is called, or the APK changes.
 * - Escape hatch: [escapeToGolden] quarantines the active build, deletes the slots and sets the lock.
 * Pure JVM: Android specifics (fs-verity, timers, ReactHost) are injected by HotBundleRuntime.
 */
class HotBundleSlotManager(
  val root: File,
  private val verifier: HotBundleVerifier,
  private val clock: () -> Long = System::currentTimeMillis,
  private val fsVerity: FsVerity = FsVerity.Unsupported,
  private val log: (String) -> Unit = {},
  private val hostAbi: Int = HotBundleAbi.HOST,
  stateFaultHook: ((String) -> Unit)? = null,
  /**
   * Whether this process can load a split (vendor + app) slot, i.e. [HotBundleSplitLoader] owns the
   * host's bundle loader. When it does not, split slots are treated as unlaunchable (fallback without
   * quarantine), so a TRIAL can never be committed for a build React Native did not actually run.
   */
  private val splitSupported: () -> Boolean = { true },
  /** `File.renameTo`; tests inject a failing rename to exercise [installSlot]'s recovery. */
  private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
  /** The running APK's [ApkFingerprint]; null skips the upgrade check (tests, unknown package info). */
  private val apkFingerprint: String? = null,
  /** Invoked after persisting a transition into recovery, outside both state locks. */
  private val onGoldenLock: () -> Unit = {},
) {
  /** One in-process lock per directory: JVM file locks are per-process and throw if taken twice. */
  private val lock = LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { ReentrantLock() }
  /**
   * Serialises whole staging pipelines (not the state: [lock] stays short). A split delivery reads its
   * base layer out of a slot directory for the whole patch apply, outside [lock]; a second staging that
   * replaced that slot meanwhile would pull the base out from under it (TOCTOU), so only one staging per
   * root runs at a time — in this process ([STAGING_LOCKS]) and across processes ([STAGING_LOCK_FILE]).
   */
  private val stagingLock = STAGING_LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { ReentrantLock() }
  private val stateFile = AtomicFile(File(root, STATE_FILE), stateFaultHook)
  private val quarantine = QuarantineList(AtomicFile(File(root, QUARANTINE_FILE)))

  val enabled: Boolean get() = verifier.hasTrust && !File(root, DISABLED_FILE).exists()

  // ---------------------------------------------------------------------------------------- staging

  /**
   * Verifies a signed manifest + bundle and installs them into the inactive slot as `pending`; the
   * next cold start tries it. Never touches the active slot or the committed fallback.
   */
  fun stage(envelope: ByteArray, bundle: InputStream): StageResult =
    stageChecked(envelope, bundle) { _, _ -> }

  /**
   * An owner may validate its input and executable in the private incoming directory BEFORE
   * replacing the inactive slot. The envelope and stream have already passed admission and
   * digest checks. In particular, rejecting C must not destroy A while B is serving requests.
   * Readers do not take the staging lock. The callback must not publish, write or retain files.
   */
  internal fun stageChecked(
    envelope: ByteArray,
    bundle: InputStream,
    preflight: (HotBundleManifest, File) -> Unit,
  ): StageResult = staging(envelope) { manifest, incoming ->
    if (manifest.split) throw HotBundleRejected("LAYOUT_MISMATCH", "split manifests are staged with stageSplit")
    val file = File(incoming, HotBundleManifest.BUNDLE_FILE)
    copyVerified(bundle, file, manifest.files.single())
    preflight(manifest, file)
  }

  /**
   * Stages a split (manifest v2) build from [source]: each layer is taken from `source/<file>` when the
   * full file is there, otherwise rebuilt from its signed [LayerPatch] against a base layer this phone
   * already holds in a slot (`hpd1` delta, or `reuse` = hard link / copy of an identical file, which
   * keeps an fs-verity-sealed vendor inode sealed). Every rebuilt layer is checked against its signed
   * SHA-256 before the slot can exist; a damaged patch is refused by its own signed digest first.
   */
  fun stageSplit(envelope: ByteArray, source: File): StageResult = staging(envelope) { manifest, incoming ->
    if (!manifest.split) throw HotBundleRejected("LAYOUT_MISMATCH", "single-file manifests are staged with stage")
    BoundedFiles.rejectSymlink(source)
    for (spec in manifest.files) {
      val out = File(incoming, spec.name)
      val full = File(source, spec.name)
      BoundedFiles.rejectSymlink(full)
      if (full.isFile) {
        full.inputStream().use { copyVerified(it, out, spec) }
        continue
      }
      val patch = manifest.patches.firstOrNull { it.file == spec.name }
        ?: throw HotBundleRejected("MISSING_BUNDLE", "${spec.name}: neither the file nor a patch was delivered")
      // An overlay sits on one exact base build: its layers must come from a slot of that lineage.
      val base = findBaseLayer(patch.baseSha256, spec.size.takeIf { patch.codec == "reuse" }, lineage = manifest.baseBuildId)
        ?: throw HotBundleRejected("BASE_MISSING", "${spec.name}: no slot holds base ${patch.baseBuildId}")
      when (patch.codec) {
        "reuse" -> {
          linkOrCopy(base, out)
          verifier.checkFile(spec, out)
        }
        else -> {
          val patchFile = File(source, patch.patchFile!!)
          BoundedFiles.rejectSymlink(patchFile)
          if (!patchFile.isFile) throw HotBundleRejected("MISSING_BUNDLE", patch.patchFile)
          if (patchFile.length() != patch.patchSize) throw HotBundleRejected("PATCH_SIZE_MISMATCH", "${patchFile.length()} != ${patch.patchSize}")
          val bytes = patchFile.readBytes()
          if (sha256Hex(bytes) != patch.patchSha256) throw HotBundleRejected("PATCH_SHA_MISMATCH", "${patch.patchFile} differs from the signed manifest")
          HotBundleDelta.apply(base, bytes, out, spec.sha256, spec.size)
        }
      }
    }
  }

  /**
   * The shared staging pipeline: verify the envelope, refuse early, let [fill] write the slot's files
   * into a private incoming directory (outside the state lock, so a large copy or a patch never delays a
   * concurrent cold start), seal with fs-verity, then swap the directory into the inactive slot.
   */
  private fun staging(envelope: ByteArray, fill: (HotBundleManifest, File) -> Unit): StageResult = stagingLock.withLock {
    try {
      if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create ${root.path}")
      RandomAccessFile(File(root, STAGING_LOCK_FILE), "rw").use { raf ->
        raf.channel.lock().use { stagingLocked(envelope, fill) }
      }
    } catch (e: IOException) {
      StageResult.Rejected("IO_ERROR", e.message ?: e.javaClass.simpleName).also { log("stage rejected IO_ERROR: ${it.detail}") }
    }
  }

  private fun stagingLocked(envelope: ByteArray, fill: (HotBundleManifest, File) -> Unit): StageResult {
    val incoming = File(root, "$INCOMING_PREFIX${System.nanoTime()}")
    return try {
      val manifest = verifier.verifyEnvelope(envelope)
      // Early refusal before copying anything; through mutate so an APK upgrade is reconciled first.
      mutate { it to it }.let { snapshot -> admit(snapshot, manifest) }
      sweepIncoming()
      if (!incoming.mkdirs()) throw IOException("cannot create ${incoming.path}")
      fill(manifest, incoming)
      File(incoming, MANIFEST_FILE).writeBytes(envelope)
      AtomicFile.fsyncFile(File(incoming, MANIFEST_FILE))
      AtomicFile.fsyncDirectory(incoming)
      // Sealing stays with the inode, so the later rename keeps the files verity-protected. A reused
      // (hard-linked) layer may already be sealed: keep its digest instead of sealing twice.
      val seals = manifest.files.associate { spec ->
        val file = File(incoming, spec.name)
        spec.name to (fsVerity.digest(file) ?: fsVerity.enable(file))
      }
      val sealed = seals.values.all { it != null }
      log(if (sealed) "fs-verity sealed ${manifest.buildId}" else "fs-verity unavailable for ${manifest.buildId}; launches re-hash the bundle")
      val digest = if (manifest.split) null else seals.values.single()
      val layerVerity = if (manifest.split) seals.filterValues { it != null }.mapValues { it.value!! } else emptyMap()
      mutate { state ->
        try {
          admit(state, manifest) // re-checked: the state may have moved while copying
          val target = stageTarget(state)
          installSlot(target, incoming)
          val record = SlotRecord(manifest.buildId, manifest.rollbackIndex, manifest.sha256, manifest.size, hostAbi, digest, false, manifest.drill, layerVerity)
          // Admitted while locked = signed above every index seen at lock time: that lifts the fuse.
          state.goldenLock?.let { log("golden shell unlocked by ${manifest.buildId} (index ${manifest.rollbackIndex} > ${it.indexAtLock})") }
          state.copy(slots = state.slots + (target to record), pending = target, lastEvent = "staged:${target.id}:${manifest.buildId}",
            goldenLock = null, faults = if (state.goldenLock != null) emptyList() else state.faults) to
            StageResult.Staged(target, manifest, digest ?: layerVerity[HotBundleManifest.APP_FILE])
        } catch (e: HotBundleRejected) {
          state to StageResult.Rejected(e.code, e.message ?: e.code)
        }
      }
    } catch (e: HotBundleRejected) {
      StageResult.Rejected(e.code, e.message ?: e.code)
    } catch (e: Exception) {
      StageResult.Rejected("IO_ERROR", e.message ?: e.javaClass.simpleName)
    } finally {
      incoming.deleteRecursively()
    }.also { if (it is StageResult.Rejected) log("stage rejected ${it.code}: ${it.detail}") }
  }

  /**
   * A slot file this phone holds whose signed digest is [sha256] (hash re-checked by the consumer). The
   * active slot comes first: staging never replaces it (see [stageTarget]), so a base taken from it
   * stays put; the other slot is only the fallback (it is the next staging target).
   */
  private fun findBaseLayer(sha256: String, size: Long?, lineage: String? = null): File? {
    val active = state().active
    val order = if (active == Slot.A || active == Slot.B) listOf(active, active.other) else listOf(Slot.A, Slot.B)
    var foreign: String? = null
    for (slot in order) {
      val dir = File(root, slot.dirName!!)
      val manifest = try { verifier.verifyEnvelope(BoundedFiles.readManifest(File(dir, MANIFEST_FILE))) } catch (_: Exception) { continue }
      val spec = manifest.files.firstOrNull { it.sha256 == sha256 && (size == null || it.size == size) } ?: continue
      // [lineage] (v3 baseBuildId): the slot must be that base build or an overlay build on it.
      if (lineage != null && (!manifest.split || manifest.lineage != lineage)) { foreign = manifest.lineage; continue }
      val file = File(dir, spec.name)
      if (file.isFile && file.length() == spec.size) return file
    }
    if (foreign != null) throw HotBundleRejected("BASE_MISMATCH", "the matching base layer belongs to build $foreign, not $lineage")
    return null
  }

  /** Hard link (same inode: no copy, fs-verity seal kept); a plain copy where links are refused. */
  private fun linkOrCopy(source: File, target: File) {
    try {
      java.nio.file.Files.createLink(target.toPath(), source.toPath())
    } catch (_: Exception) {
      target.delete()
      source.inputStream().use { input -> FileOutputStream(target).use { out -> input.copyTo(out, 64 * 1024); out.fd.sync() } }
    }
  }

  private fun admit(state: HotBundleState, manifest: HotBundleManifest) {
    if (state.status == SlotStatus.TRIAL) throw HotBundleRejected("TRIAL_IN_PROGRESS", "${state.active.id} is still on trial")
    verifier.checkAdmission(manifest, state.rollbackFloor, quarantine.read())
    state.goldenLock?.let { lock ->
      if (manifest.rollbackIndex <= lock.indexAtLock) {
        throw HotBundleRejected("GOLDEN_LOCKED", "golden shell locked (${lock.reason}); needs a build above rollback index ${lock.indexAtLock} or an explicit unlock")
      }
    }
    if (manifest.buildId == state.record(state.active)?.buildId) throw HotBundleRejected("SAME_BUILD", manifest.buildId)
  }

  private fun stageTarget(state: HotBundleState): Slot = when (state.active) {
    Slot.BUILTIN -> state.pending ?: listOf(Slot.A, Slot.B).firstOrNull { state.slots[it]?.committed != true } ?: Slot.A
    else -> state.active.other
  }

  /** Swaps a fully written, verified directory into [target] with two renames (under the state lock). */
  private fun installSlot(target: Slot, incoming: File) {
    val dir = File(root, target.dirName!!)
    val retired = File(root, "${target.dirName}.old")
    retired.deleteRecursively()
    if (dir.exists() && !rename(dir, retired)) throw IOException("cannot retire ${dir.path}")
    if (!rename(incoming, dir)) {
      // Put the previous slot back: the state still points at it (this mutation is about to fail), so
      // leaving it parked under `.old` would make a committed slot vanish on the next launch.
      val restored = !retired.exists() || rename(retired, dir)
      if (restored) AtomicFile.fsyncDirectory(root)
      throw IOException("cannot install ${dir.path}${if (restored) "" else "; previous slot left at ${retired.path}"}")
    }
    AtomicFile.fsyncDirectory(root)
    retired.deleteRecursively()
  }

  /** Incoming directories left by a process that died mid-copy (older than an hour). */
  private fun sweepIncoming() {
    val cutoff = System.currentTimeMillis() - 3_600_000L
    root.listFiles()?.filter { it.name.startsWith(INCOMING_PREFIX) && it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
  }

  private fun copyVerified(input: InputStream, out: File, manifest: LayerFile) {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    FileOutputStream(out).use { output ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > manifest.size) throw HotBundleRejected("SIZE_MISMATCH", "bundle larger than ${manifest.size}")
        digest.update(buffer, 0, n)
        output.write(buffer, 0, n)
      }
      output.flush()
      output.fd.sync()
    }
    if (total != manifest.size) throw HotBundleRejected("SIZE_MISMATCH", "$total != ${manifest.size}")
    if (hex(digest.digest()) != manifest.sha256) throw HotBundleRejected("SHA_MISMATCH", "${manifest.name} digest differs from the signed manifest")
  }

  // ----------------------------------------------------------------------------------------- launch

  /**
   * Region programs stay pending while the isolated preflight runs. An unfinished preflight
   * grants no launch authorization. Only cold start may discard without an expected identity.
   * Retain the uncommitted record to preserve the greatest signed rollback index seen.
   */
  internal fun discardPending(expectedBuildId: String?): Boolean = mutate { state ->
    val pending = state.pending ?: return@mutate state to false
    if (pending == state.active || (expectedBuildId != null && state.record(pending)?.buildId != expectedBuildId)) {
      return@mutate state to false
    }
    state.copy(pending = null, lastEvent = "pending-abandoned:${pending.id}") to true
  }

  /**
   * Decides which bundle this process loads, promoting a pending slot into TRIAL and handling the
   * evidence a previous process left behind. Called once per React instance creation; with
   * [promotePending] false (in-process reload after a rollback) it only re-validates and records.
   */
  fun resolveForLaunch(
    promotePending: Boolean = true,
    /**
     * An Activity is already showing React (an in-place hot cut): the launch record is written armed in
     * the same state transaction as the TRIAL promotion, so the watchdog's [markArmed] has nothing left
     * to write (one fsync per cut instead of two).
     */
    armed: Boolean = false,
    /** Phase marks for the hot-cut timeline: `verified` once every slot check of this launch is done. */
    phase: (String) -> Unit = {},
  ): LaunchPlan {
    val now = clock()
    if (!enabled) return LaunchPlan.builtin(now, if (verifier.hasTrust) "disabled" else "no-trust")
    val canSplit = splitSupported()
    return try {
      mutate { initial ->
        var state = initial
        val events = ArrayList<String>()
        // One full verification per slot per launch: a pending slot that becomes active is not re-hashed.
        val checked = HashMap<Slot, HotBundleManifest?>()
        val valid = { slot: Slot, record: SlotRecord ->
          (if (slot in checked) checked[slot] else slotManifest(slot, record).also { checked[slot] = it }) != null
        }
        // A process that showed a TRIAL build in front of the user and died before its first-frame
        // commit (native crash, ANR kill, watchdog never got to run): that build is bad. A launch that
        // never armed (headless JS, no Activity) proves nothing, so the build stays on trial.
        val previous = state.launch
        if (previous != null && previous.trial && previous.armed && !previous.committed && state.status == SlotStatus.TRIAL && state.active == previous.slot) {
          state = rollback(state, "trial-died-uncommitted", valid = valid).also { events += it.second.reason }.first
          state = withFault(state, "trial-died-uncommitted")
        }
        // Crash fuse / escape hatch: the golden APK bundle, no slot promoted, nothing recorded to commit.
        state.goldenLock?.let { lock ->
          return@mutate state.copy(launch = null) to LaunchPlan.builtin(now, (listOf("golden-locked:${lock.reason}") + events).joinToString(","))
        }
        // A split build this process cannot load stays pending for a process that can.
        if (promotePending) state.pending?.takeIf { canSplit || !isSplit(it) }?.let { candidate ->
          val record = state.slots[candidate]
          state = if (record != null && record.buildId !in quarantine.read() && valid(candidate, record)) {
            state.copy(
              lastGood = if (state.status == SlotStatus.COMMITTED) state.active else state.lastGood,
              active = candidate, status = SlotStatus.TRIAL, pending = null, crashStreak = 0,
              lastEvent = "trial:${candidate.id}:${record.buildId}",
            )
          } else {
            log("pending ${candidate.id} dropped: invalid or quarantined")
            state.copy(pending = null, lastEvent = "pending-dropped:${candidate.id}")
          }
        }
        // No split loader in this process (it is a per-APK capability, see HotBundleSplitLoader.install):
        // run the APK bundle this once without touching the slots, so the build is neither rolled back nor
        // quarantined, and record no launch, so nothing this process does can commit or condemn it.
        if (!canSplit && isSplit(state.active)) {
          return@mutate state.copy(launch = null) to LaunchPlan.builtin(now, "split-unsupported")
        }
        // The active slot must still verify (files intact, signature, host ABI) every launch.
        while (state.active != Slot.BUILTIN) {
          val record = state.slots[state.active]
          if (record != null && record.buildId !in quarantine.read() && valid(state.active, record)) break
          // Damaged bytes do not prove the build itself bad: fall back without quarantining it.
          state = rollback(state, "verify-failed", quarantineBad = false, valid = valid).first
        }
        phase(PHASE_VERIFIED)
        val record = state.record(state.active)
        val launch = LaunchRecord(state.active, record?.buildId, now, state.status == SlotStatus.TRIAL, state.status == SlotStatus.COMMITTED,
          armed = armed && state.active != Slot.BUILTIN)
        state = state.copy(launch = launch)
        val slotDir = state.active.dirName?.let { File(root, it) }
        val manifest = checked[state.active]
        val layers = if (slotDir != null && manifest != null && manifest.split) manifest.files.map { File(slotDir, it.name).absolutePath } else emptyList()
        val plan = LaunchPlan(
          layers = layers,
          slot = state.active,
          bundlePath = record?.takeIf { layers.isEmpty() }?.let { File(slotDir, HotBundleManifest.BUNDLE_FILE).absolutePath },
          buildId = record?.buildId,
          trial = state.status == SlotStatus.TRIAL,
          launchAt = now,
          drill = record?.drill,
          reason = (listOf(state.lastEvent ?: "launch") + events).joinToString(","),
        )
        state to plan
      }
    } catch (e: Throwable) {
      // The safety belt must never be the reason the app does not start: not even an Error (OOM, stack
      // overflow, a linkage problem) raised while reading slot files may escape into a crash loop.
      log("resolve failed, using APK bundle: ${e.javaClass.simpleName} ${e.message}")
      LaunchPlan.builtin(now, "resolve-error")
    }
  }

  /** The JS first frame committed: TRIAL → COMMITTED and the rollback floor moves up. */
  fun commitReady(buildId: String?): CommitResult = mutate { state ->
    if (state.status != SlotStatus.TRIAL) return@mutate state to CommitResult.AlreadyCommitted
    val record = state.record(state.active) ?: return@mutate state to CommitResult.Ignored("no-record")
    if (buildId != null && buildId != record.buildId) return@mutate state to CommitResult.Ignored("build-mismatch")
    val launch = state.launch
    if (launch == null || launch.slot != state.active) return@mutate state to CommitResult.Ignored("no-launch")
    val floor = maxOf(state.rollbackFloor, record.rollbackIndex)
    val next = state.copy(
      status = SlotStatus.COMMITTED, lastGood = state.active, rollbackFloor = floor,
      slots = state.slots + (state.active to record.copy(committed = true)),
      launch = launch.copy(committed = true), lastEvent = "committed:${state.active.id}:${record.buildId}",
    )
    next to CommitResult.Committed(state.active, record.buildId, floor)
  }

  /**
   * [plan] is still what the state says runs now: same launch record, same slot, no golden lock. A hot cut
   * checks this (under the runtime's transition lock) before it adopts its plan, so an escape or rollback
   * that landed between its promotion and its reload wins instead of a deleted slot being loaded.
   */
  fun isCurrentLaunch(plan: LaunchPlan): Boolean = state().let { s ->
    s.goldenLock == null && s.active == plan.slot && s.launch?.at == plan.launchAt
  }

  /** The watchdog deadline passed for the launch at [launchAt]; rolls back unless it committed meanwhile. */
  fun onCommitTimeout(launchAt: Long, buildId: String?): RollbackEvent? = mutate { state ->
    val launch = state.launch
    if (state.status != SlotStatus.TRIAL || launch == null || launch.at != launchAt || launch.buildId != buildId) {
      return@mutate state to null
    }
    val (next, event) = rollback(state, "watchdog-timeout")
    escalate(state, next, event, "watchdog-timeout")
  }

  /**
   * An isolated program can fail its first real operation after the first frame was accepted.
   * Reject that exact launch atomically. A late result must never quarantine a successor,
   * including a later reactivation of the same content. The normal crash fuse still applies.
   */
  internal fun rejectLaunch(plan: LaunchPlan, reason: String): RollbackEvent? = mutate { state ->
    val launch = state.launch
    if (plan.slot == Slot.BUILTIN || launch == null || launch.at != plan.launchAt ||
      launch.slot != plan.slot || state.active != plan.slot || launch.buildId != plan.buildId ||
      state.record(state.active)?.buildId != plan.buildId) return@mutate state to null
    val (next, event) = rollback(state, reason)
    escalate(state, next, event, reason)
  }

  /** An unavailable presentation target is not evidence against the program. Only undo
   * an uncommitted trial still owned by this launch. A watchdog or commit that won the
   * lock keeps its verdict, including any quarantine or golden lock. */
  internal fun interruptTrial(plan: LaunchPlan): RollbackEvent? = mutate { state ->
    val launch = state.launch
    if (!plan.trial || plan.slot == Slot.BUILTIN || state.status != SlotStatus.TRIAL ||
      launch == null || !launch.trial || launch.committed || launch.at != plan.launchAt ||
      launch.slot != plan.slot || state.active != plan.slot || launch.buildId != plan.buildId ||
      state.record(state.active)?.buildId != plan.buildId) return@mutate state to null
    rollback(state, "region-interrupted", quarantineBad = false)
  }

  /**
   * An uncaught crash in this process. A TRIAL build is rolled back at once; a committed build is rolled
   * back after [CRASH_STREAK_LIMIT] consecutive early deaths (crash within [EARLY_DEATH_WINDOW_MS]).
   */
  fun recordCrash(): RollbackEvent? = mutate { state ->
    val launch = state.launch ?: return@mutate state to null
    if (launch.slot == Slot.BUILTIN || launch.crashed || launch.survived) return@mutate state to null
    if (clock() - launch.at > EARLY_DEATH_WINDOW_MS) return@mutate state to null
    val streak = state.crashStreak + 1
    val (next, event) = when {
      state.status == SlotStatus.TRIAL -> rollback(state, "trial-crash")
      streak >= CRASH_STREAK_LIMIT -> rollback(state, "early-death-x$streak")
      else -> state.copy(crashStreak = streak, launch = launch.copy(crashed = true), lastEvent = "early-death:${launch.buildId}:$streak") to null
    }
    escalate(state, next, event, "crash")
  }

  /**
   * Escape hatch (volume keys held, debug broadcast): quarantines the active build, deletes every slot and
   * sets [GoldenLock], so this and every later launch runs the APK bundle. Always returns the event the
   * runtime reloads on (to = BUILTIN), even when the APK bundle was already active.
   */
  fun escapeToGolden(trigger: String): RollbackEvent = mutate { state ->
    val bad = state.active
    val badBuild = state.record(bad)?.buildId
    if (badBuild != null) quarantine.add(badBuild)
    val locked = lockGolden(state, "escape:$trigger")
    deleteSlotDirs()
    log("escape hatch ($trigger): ${bad.id}($badBuild) -> builtin, slots cleared")
    locked.copy(slots = emptyMap()) to RollbackEvent(bad, badBuild, Slot.BUILTIN, "escape:$trigger")
  }

  /** Explicit unlock of the golden-shell fuse; false when it was not set. Slots stay as they are. */
  fun clearGoldenLock(reason: String): Boolean = mutate { state ->
    val lock = state.goldenLock ?: return@mutate state to false
    log("golden shell unlocked ($reason); was ${lock.reason}")
    state.copy(goldenLock = null, faults = emptyList(), lastEvent = "golden-unlock:$reason") to true
  }

  /** An Activity is showing the bundle of the launch at [launchAt]; from now on its death counts. */
  fun markArmed(launchAt: Long) {
    mutate { state ->
      val launch = state.launch
      if (launch == null || launch.at != launchAt || launch.armed) return@mutate state to Unit
      state.copy(launch = launch.copy(armed = true)) to Unit
    }
  }

  /** The launch at [launchAt] stayed alive through the early-death window: its crash streak ends. */
  fun markSurvived(launchAt: Long) {
    mutate { state ->
      val launch = state.launch
      if (launch == null || launch.at != launchAt || launch.crashed || launch.survived) return@mutate state to Unit
      state.copy(crashStreak = 0, launch = launch.copy(survived = true)) to Unit
    }
  }

  /** Test seam: one guaranteed state change, to prove no update is lost across locks/processes. */
  internal fun touch(note: String) {
    mutate { state -> state.copy(lastEvent = note) to Unit }
  }

  fun state(): HotBundleState = lock.withLock { loadState() }

  fun quarantined(): Set<String> = quarantine.read()

  /** The bundle files of [slot] in load order (vendor, app for split slots); empty for BUILTIN. */
  fun slotFiles(slot: Slot): List<File> {
    val dir = File(root, slot.dirName ?: return emptyList())
    val split = HotBundleManifest.OVERLAY_FILES.map { File(dir, it) }
    return if (split.last().isFile) split.filter { it.isFile } else listOf(File(dir, HotBundleManifest.BUNDLE_FILE)).filter { it.isFile }
  }

  fun statusJson(plan: LaunchPlan?): JSONObject = JSONObject()
    .put("enabled", enabled)
    .put("trustedKeys", org.json.JSONArray(verifier.trustedKeyIds.toList()))
    .put("hostAbi", hostAbi)
    .put("state", state().toJson())
    .put("quarantine", quarantine.toJson())
    .put("plan", plan?.let {
      JSONObject().put("slot", it.slot.id).put("buildId", it.buildId ?: JSONObject.NULL).put("trial", it.trial)
        .put("layout", when (it.layers.size) { 0 -> HotBundleManifest.LAYOUT_SINGLE; 3 -> HotBundleManifest.LAYOUT_OVERLAY; else -> HotBundleManifest.LAYOUT_SPLIT })
        .put("launchAt", it.launchAt).put("drill", it.drill ?: JSONObject.NULL).put("reason", it.reason)
    } ?: JSONObject.NULL)

  // ---------------------------------------------------------------------------------------- helpers

  /**
   * Quarantines the active build and falls back: last good slot → the other slot if it ever committed
   * → the APK's golden bundle. Candidates must verify and not be quarantined themselves.
   */
  private fun rollback(
    state: HotBundleState,
    reason: String,
    quarantineBad: Boolean = true,
    valid: (Slot, SlotRecord) -> Boolean = { slot, record -> slotManifest(slot, record) != null },
  ): Pair<HotBundleState, RollbackEvent> {
    val bad = state.active
    val badBuild = state.record(bad)?.buildId
    if (badBuild != null && quarantineBad) quarantine.add(badBuild)
    val bans = quarantine.read()
    val candidates = listOf(state.lastGood, bad.other).filter { it != bad && it != Slot.BUILTIN }.distinct()
    val target = candidates.firstOrNull { slot ->
      val record = state.slots[slot]
      record != null && record.committed && record.buildId !in bans && valid(slot, record)
    } ?: Slot.BUILTIN
    log("rollback ${bad.id}($badBuild) -> ${target.id}: $reason")
    val next = state.copy(
      active = target, status = SlotStatus.COMMITTED, lastGood = target,
      pending = state.pending?.takeIf { it != bad && it != target },
      launch = null, crashStreak = 0, lastEvent = "rollback:$reason:${badBuild ?: bad.id}->${target.id}",
    )
    return next to RollbackEvent(bad, badBuild, target, reason)
  }

  /** Records one hot-slot fault at now; [FAULT_LIMIT] within [FAULT_WINDOW_MS] trips the golden lock. */
  private fun withFault(state: HotBundleState, what: String): HotBundleState {
    if (state.goldenLock != null) return state
    val now = clock()
    // A time in the future (clock moved back) cannot be ordered: drop it rather than lock on it.
    val recent = state.faults.filter { it <= now && now - it < FAULT_WINDOW_MS } + now
    val next = state.copy(faults = recent.takeLast(FAULT_LIMIT))
    return if (recent.size >= FAULT_LIMIT) lockGolden(next, "crash-loop:$what") else next
  }

  /** [withFault] after a crash/timeout transition; a fuse that trips turns the outcome into "to BUILTIN". */
  private fun escalate(before: HotBundleState, next: HotBundleState, event: RollbackEvent?, what: String): Pair<HotBundleState, RollbackEvent?> {
    val faulted = withFault(next, what)
    val lock = faulted.goldenLock
    if (lock == null || next.goldenLock != null) return faulted to event
    return faulted to RollbackEvent(before.active, before.record(before.active)?.buildId, Slot.BUILTIN, lock.reason)
  }

  private fun lockGolden(state: HotBundleState, reason: String): HotBundleState {
    val index = maxOf(state.rollbackFloor, state.slots.values.maxOfOrNull { it.rollbackIndex } ?: 0L)
    log("golden shell locked ($reason): the APK bundle runs until a build above rollback index $index, an unlock or an APK upgrade")
    return state.copy(
      active = Slot.BUILTIN, status = SlotStatus.COMMITTED, lastGood = Slot.BUILTIN, pending = null, launch = null,
      crashStreak = 0, faults = emptyList(), goldenLock = GoldenLock(reason, clock(), index), lastEvent = "golden-lock:$reason",
    )
  }

  /**
   * First step of every transaction: slots written under another APK (or before fingerprints existed)
   * are deleted and the state reset to the APK bundle. Only `slot_*` directories under [root] go; the
   * rollback floor, the quarantine and everything outside [root] (user data, `minus_one_surface`) stay.
   */
  private fun reconcileApk(state: HotBundleState): HotBundleState {
    val current = apkFingerprint ?: return state
    if (state.apkFingerprint == current) return state
    val slotDirs = slotDirectories()
    if (state.slots.isEmpty() && state.active == Slot.BUILTIN && state.pending == null && state.goldenLock == null && slotDirs.isEmpty()) {
      return state.copy(apkFingerprint = current) // first stamp: nothing was written under another APK
    }
    try {
      val dir = File(root, ARCHIVE_DIR)
      dir.mkdirs()
      val record = JSONObject().put("at", clock()).put("from", state.apkFingerprint ?: JSONObject.NULL).put("to", current).put("state", state.toJson())
      AtomicFile(File(dir, "apk-reset-${clock()}.json")).write(record.toString(2).toByteArray(Charsets.UTF_8))
      dir.listFiles()?.filter { it.name.startsWith("apk-reset-") }?.sortedBy { it.name }?.dropLast(ARCHIVE_KEEP)?.forEach { it.delete() }
    } catch (e: Exception) {
      log("apk-reset archive not written: ${e.message}")
    }
    deleteSlotDirs()
    log("APK changed (${state.apkFingerprint ?: "unknown"} -> $current): cleared hot slots ${state.slots.keys.joinToString(",") { it.id }.ifEmpty { "-" }}" +
      " (active ${state.record(state.active)?.buildId ?: state.active.id}); JS back to the APK bundle; user data kept")
    return state.copy(
      active = Slot.BUILTIN, status = SlotStatus.COMMITTED, lastGood = Slot.BUILTIN, pending = null, slots = emptyMap(),
      launch = null, crashStreak = 0, faults = emptyList(), goldenLock = null, apkFingerprint = current,
      lastEvent = "apk-changed:reset-to-builtin",
    )
  }

  private fun slotDirectories(): List<File> = root.listFiles()?.filter { f ->
    listOf(Slot.A, Slot.B).any { f.name == it.dirName || f.name == "${it.dirName}.old" }
  } ?: emptyList()

  private fun deleteSlotDirs() {
    slotDirectories().forEach { it.deleteRecursively() }
    AtomicFile.fsyncDirectory(root)
  }

  private fun isSplit(slot: Slot): Boolean = slot.dirName?.let { File(File(root, it), HotBundleManifest.APP_FILE).isFile } ?: false

  /**
   * The slot's verified manifest, or null when the slot must not launch (files, signature, host ABI,
   * record). Every call re-reads and re-checks the slot: callers within one launch share one result.
   */
  private fun slotManifest(slot: Slot, record: SlotRecord): HotBundleManifest? {
    if (record.hostAbi != hostAbi) return null.also { log("slot ${slot.id} staged for host ABI ${record.hostAbi}, host is $hostAbi") }
    val dir = File(root, slot.dirName ?: return null)
    slotChecks.incrementAndGet()
    return try {
      val manifest = verifier.verifyEnvelope(BoundedFiles.readManifest(File(dir, MANIFEST_FILE)))
      if (manifest.buildId != record.buildId || manifest.sha256 != record.sha256 || manifest.size != record.size) {
        throw HotBundleRejected("RECORD_MISMATCH", slot.id)
      }
      if (manifest.split && !splitSupported()) throw HotBundleRejected("LAYOUT_UNSUPPORTED", "${slot.id}: no split loader in this process")
      // A slot holds exactly its manifest's layout: no stray single bundle beside split layers, no layer
      // files beside a single bundle, no overlay beside a v2 split build.
      val expected = manifest.files.map { it.name }.toSet()
      val stray = (HotBundleManifest.OVERLAY_FILES + HotBundleManifest.BUNDLE_FILE).map { File(dir, it) }.firstOrNull { it.name !in expected && it.exists() }
      if (stray != null) throw HotBundleRejected("LAYOUT_MISMATCH", "${slot.id}: unexpected ${stray.name}")
      for (spec in manifest.files) {
        val file = File(dir, spec.name)
        if (file.length() != spec.size) throw HotBundleRejected("SIZE_MISMATCH", "${slot.id}/${spec.name}")
        val recorded = record.verityOf(spec.name)
        val sealed = recorded != null && fsVerity.digest(file) == recorded
        if (!sealed) verifier.checkFile(spec, file)
      }
      manifest
    } catch (e: Exception) {
      log("slot ${slot.id} invalid: ${e.message}")
      null
    }
  }

  /** Test seam: full slot verifications performed by this manager (cache misses only). */
  internal val slotChecks = java.util.concurrent.atomic.AtomicInteger()

  private fun loadState(): HotBundleState {
    val bytes = try { stateFile.read() } catch (_: IOException) { null } ?: return HotBundleState()
    return try {
      HotBundleState.fromJson(JSONObject(String(bytes, Charsets.UTF_8)))
    } catch (e: Exception) {
      // Unreadable state can only fall back to the APK bundle; keep the evidence.
      log("state unreadable (${e.message}); falling back to the APK bundle")
      try { File(root, "$STATE_FILE.corrupt").writeBytes(bytes) } catch (_: Exception) {}
      HotBundleState(lastEvent = "state-corrupt")
    }
  }

  private fun <T> mutate(block: (HotBundleState) -> Pair<HotBundleState, T>): T {
    var enteredRecovery = false
    val result = lock.withLock {
      if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create ${root.path}")
      RandomAccessFile(File(root, LOCK_FILE), "rw").use { raf ->
        raf.channel.lock().use {
          stateFile.sweepTemps()
          val before = loadState()
          val (after, value) = block(reconcileApk(before))
          if (after != before) stateFile.write(after.copy(seq = before.seq + 1).toJson().toString(2).toByteArray(Charsets.UTF_8))
          enteredRecovery = before.goldenLock == null && after.goldenLock != null
          value
        }
      }
    }
    // This covers cold launch resolution and crash reporting too. Neither path necessarily
    // generates an onRollback callback. A subscriber must never invalidate persisted recovery.
    if (enteredRecovery) runCatching(onGoldenLock).onFailure { log("recovery retirement failed") }
    return result
  }

  companion object {
    private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()
    private val STAGING_LOCKS = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()
    const val STAGING_LOCK_FILE = ".staging.lock"
    const val STATE_FILE = "active_slot.json"
    const val QUARANTINE_FILE = "quarantine.list"
    const val DISABLED_FILE = "disabled"
    /** Opt-in policy file: a staged inbox push is hot-cut automatically (HotBundleRuntime, W2 PR-2). */
    const val AUTO_CUT_FILE = "auto_cut"
    const val MANIFEST_FILE = "manifest.json"
    const val LOCK_FILE = ".lock"
    private const val INCOMING_PREFIX = ".incoming-"
    /** First-frame deadline of a TRIAL launch (device cuts commit in 0.2–0.55 s, see HotCutTimeline). */
    const val COMMIT_TIMEOUT_MS = 1_500L
    const val EARLY_DEATH_WINDOW_MS = 30_000L
    const val CRASH_STREAK_LIMIT = 2
    /** Crash fuse: [FAULT_LIMIT] hot-slot faults within this sliding window set the golden lock. */
    const val FAULT_WINDOW_MS = 10_000L
    const val FAULT_LIMIT = 2
    const val ARCHIVE_DIR = "archive"
    const val ARCHIVE_KEEP = 8
    /** [resolveForLaunch] phase: every slot verification of the launch is done (state not yet written). */
    const val PHASE_VERIFIED = "verified"
  }
}
