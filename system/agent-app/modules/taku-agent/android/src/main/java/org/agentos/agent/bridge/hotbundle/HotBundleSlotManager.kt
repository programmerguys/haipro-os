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
) {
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
 * disabled              operator kill switch: always launch the APK bundle
 * .lock                 cross-process lock
 * ```
 * Every mutation runs under an in-process lock plus an exclusive file lock, re-reads the state from
 * disk and writes it back atomically, so concurrent callers and other processes never lose an update.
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
) {
  /** One in-process lock per directory: JVM file locks are per-process and throw if taken twice. */
  private val lock = LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { ReentrantLock() }
  private val stateFile = AtomicFile(File(root, STATE_FILE), stateFaultHook)
  private val quarantine = QuarantineList(AtomicFile(File(root, QUARANTINE_FILE)))

  val enabled: Boolean get() = verifier.hasTrust && !File(root, DISABLED_FILE).exists()

  // ---------------------------------------------------------------------------------------- staging

  /**
   * Verifies a signed manifest + bundle and installs them into the inactive slot as `pending`; the
   * next cold start tries it. Never touches the active slot or the committed fallback.
   */
  fun stage(envelope: ByteArray, bundle: InputStream): StageResult {
    // The slow part (copy + SHA-256 + fs-verity Merkle tree) runs outside the state lock, so a large
    // download never delays a concurrent cold start's resolveForLaunch().
    val incoming = File(root, "$INCOMING_PREFIX${System.nanoTime()}")
    return try {
      val manifest = verifier.verifyEnvelope(envelope)
      state().let { snapshot -> admit(snapshot, manifest) } // early refusal before copying anything
      sweepIncoming()
      if (!incoming.mkdirs()) throw IOException("cannot create ${incoming.path}")
      val bundleFile = File(incoming, HotBundleManifest.BUNDLE_FILE)
      copyVerified(bundle, bundleFile, manifest)
      File(incoming, MANIFEST_FILE).writeBytes(envelope)
      AtomicFile.fsyncFile(File(incoming, MANIFEST_FILE))
      AtomicFile.fsyncDirectory(incoming)
      // Sealing stays with the inode, so the later rename keeps the file verity-protected.
      val digest = fsVerity.enable(bundleFile)
      log(if (digest != null) "fs-verity sealed ${manifest.buildId}" else "fs-verity unavailable for ${manifest.buildId}; launches re-hash the bundle")
      mutate { state ->
        try {
          admit(state, manifest) // re-checked: the state may have moved while copying
          val target = stageTarget(state)
          installSlot(target, incoming)
          val record = SlotRecord(manifest.buildId, manifest.rollbackIndex, manifest.sha256, manifest.size, hostAbi, digest, false, manifest.drill)
          state.copy(slots = state.slots + (target to record), pending = target, lastEvent = "staged:${target.id}:${manifest.buildId}") to
            StageResult.Staged(target, manifest, digest)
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

  private fun admit(state: HotBundleState, manifest: HotBundleManifest) {
    if (state.status == SlotStatus.TRIAL) throw HotBundleRejected("TRIAL_IN_PROGRESS", "${state.active.id} is still on trial")
    verifier.checkAdmission(manifest, state.rollbackFloor, quarantine.read())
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
    if (dir.exists() && !dir.renameTo(retired)) throw IOException("cannot retire ${dir.path}")
    if (!incoming.renameTo(dir)) throw IOException("cannot install ${dir.path}")
    AtomicFile.fsyncDirectory(root)
    retired.deleteRecursively()
  }

  /** Incoming directories left by a process that died mid-copy (older than an hour). */
  private fun sweepIncoming() {
    val cutoff = System.currentTimeMillis() - 3_600_000L
    root.listFiles()?.filter { it.name.startsWith(INCOMING_PREFIX) && it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
  }

  private fun copyVerified(input: InputStream, out: File, manifest: HotBundleManifest) {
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
    if (hex(digest.digest()) != manifest.sha256) throw HotBundleRejected("SHA_MISMATCH", "bundle digest differs from the signed manifest")
  }

  // ----------------------------------------------------------------------------------------- launch

  /**
   * Decides which bundle this process loads, promoting a pending slot into TRIAL and handling the
   * evidence a previous process left behind. Called once per React instance creation; with
   * [promotePending] false (in-process reload after a rollback) it only re-validates and records.
   */
  fun resolveForLaunch(promotePending: Boolean = true): LaunchPlan {
    val now = clock()
    if (!enabled) return LaunchPlan.builtin(now, if (verifier.hasTrust) "disabled" else "no-trust")
    return try {
      mutate { initial ->
        var state = initial
        val events = ArrayList<String>()
        // A process that showed a TRIAL build in front of the user and died before its first-frame
        // commit (native crash, ANR kill, watchdog never got to run): that build is bad. A launch that
        // never armed (headless JS, no Activity) proves nothing, so the build stays on trial.
        val previous = state.launch
        if (previous != null && previous.trial && previous.armed && !previous.committed && state.status == SlotStatus.TRIAL && state.active == previous.slot) {
          state = rollback(state, "trial-died-uncommitted").also { events += it.second.reason }.first
        }
        if (promotePending) state.pending?.let { candidate ->
          val record = state.slots[candidate]
          state = if (record != null && record.buildId !in quarantine.read() && slotValid(candidate, record)) {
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
        // The active slot must still verify (files intact, signature, host ABI) every launch.
        while (state.active != Slot.BUILTIN) {
          val record = state.slots[state.active]
          if (record != null && record.buildId !in quarantine.read() && slotValid(state.active, record)) break
          // Damaged bytes do not prove the build itself bad: fall back without quarantining it.
          state = rollback(state, "verify-failed", quarantineBad = false).first
        }
        val record = state.record(state.active)
        val launch = LaunchRecord(state.active, record?.buildId, now, state.status == SlotStatus.TRIAL, state.status == SlotStatus.COMMITTED)
        state = state.copy(launch = launch)
        val plan = LaunchPlan(
          slot = state.active,
          bundlePath = record?.let { File(File(root, state.active.dirName!!), HotBundleManifest.BUNDLE_FILE).absolutePath },
          buildId = record?.buildId,
          trial = state.status == SlotStatus.TRIAL,
          launchAt = now,
          drill = record?.drill,
          reason = (listOf(state.lastEvent ?: "launch") + events).joinToString(","),
        )
        state to plan
      }
    } catch (e: Exception) {
      // The safety belt must never be the reason the app does not start.
      log("resolve failed, using APK bundle: ${e.message}")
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

  /** The watchdog deadline passed for the launch at [launchAt]; rolls back unless it committed meanwhile. */
  fun onCommitTimeout(launchAt: Long, buildId: String?): RollbackEvent? = mutate { state ->
    val launch = state.launch
    if (state.status != SlotStatus.TRIAL || launch == null || launch.at != launchAt || launch.buildId != buildId) {
      return@mutate state to null
    }
    rollback(state, "watchdog-timeout")
  }

  /**
   * An uncaught crash in this process. A TRIAL build is rolled back at once; a committed build is rolled
   * back after [CRASH_STREAK_LIMIT] consecutive early deaths (crash within [EARLY_DEATH_WINDOW_MS]).
   */
  fun recordCrash(): RollbackEvent? = mutate { state ->
    val launch = state.launch ?: return@mutate state to null
    if (launch.slot == Slot.BUILTIN || launch.crashed || launch.survived) return@mutate state to null
    if (clock() - launch.at > EARLY_DEATH_WINDOW_MS) return@mutate state to null
    if (state.status == SlotStatus.TRIAL) return@mutate rollback(state, "trial-crash")
    val streak = state.crashStreak + 1
    if (streak >= CRASH_STREAK_LIMIT) return@mutate rollback(state, "early-death-x$streak")
    state.copy(crashStreak = streak, launch = launch.copy(crashed = true), lastEvent = "early-death:${launch.buildId}:$streak") to null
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

  fun statusJson(plan: LaunchPlan?): JSONObject = JSONObject()
    .put("enabled", enabled)
    .put("trustedKeys", org.json.JSONArray(verifier.trustedKeyIds.toList()))
    .put("hostAbi", hostAbi)
    .put("state", state().toJson())
    .put("quarantine", quarantine.toJson())
    .put("plan", plan?.let {
      JSONObject().put("slot", it.slot.id).put("buildId", it.buildId ?: JSONObject.NULL).put("trial", it.trial)
        .put("launchAt", it.launchAt).put("drill", it.drill ?: JSONObject.NULL).put("reason", it.reason)
    } ?: JSONObject.NULL)

  // ---------------------------------------------------------------------------------------- helpers

  /**
   * Quarantines the active build and falls back: last good slot → the other slot if it ever committed
   * → the APK's golden bundle. Candidates must verify and not be quarantined themselves.
   */
  private fun rollback(state: HotBundleState, reason: String, quarantineBad: Boolean = true): Pair<HotBundleState, RollbackEvent> {
    val bad = state.active
    val badBuild = state.record(bad)?.buildId
    if (badBuild != null && quarantineBad) quarantine.add(badBuild)
    val bans = quarantine.read()
    val candidates = listOf(state.lastGood, bad.other).filter { it != bad && it != Slot.BUILTIN }.distinct()
    val target = candidates.firstOrNull { slot ->
      val record = state.slots[slot]
      record != null && record.committed && record.buildId !in bans && slotValid(slot, record)
    } ?: Slot.BUILTIN
    log("rollback ${bad.id}($badBuild) -> ${target.id}: $reason")
    val next = state.copy(
      active = target, status = SlotStatus.COMMITTED, lastGood = target,
      pending = state.pending?.takeIf { it != bad && it != target },
      launch = null, crashStreak = 0, lastEvent = "rollback:$reason:${badBuild ?: bad.id}->${target.id}",
    )
    return next to RollbackEvent(bad, badBuild, target, reason)
  }

  private fun slotValid(slot: Slot, record: SlotRecord): Boolean {
    if (record.hostAbi != hostAbi) return false.also { log("slot ${slot.id} staged for host ABI ${record.hostAbi}, host is $hostAbi") }
    val dir = File(root, slot.dirName ?: return false)
    val bundle = File(dir, HotBundleManifest.BUNDLE_FILE)
    return try {
      val manifest = verifier.verifyEnvelope(File(dir, MANIFEST_FILE).readBytes())
      if (manifest.buildId != record.buildId || manifest.sha256 != record.sha256 || manifest.size != record.size) {
        throw HotBundleRejected("RECORD_MISMATCH", slot.id)
      }
      if (bundle.length() != manifest.size) throw HotBundleRejected("SIZE_MISMATCH", slot.id)
      val sealed = record.verityDigest != null && fsVerity.digest(bundle) == record.verityDigest
      if (!sealed) verifier.checkBundle(manifest, bundle)
      true
    } catch (e: Exception) {
      log("slot ${slot.id} invalid: ${e.message}")
      false
    }
  }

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

  private fun <T> mutate(block: (HotBundleState) -> Pair<HotBundleState, T>): T = lock.withLock {
    if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create ${root.path}")
    RandomAccessFile(File(root, LOCK_FILE), "rw").use { raf ->
      raf.channel.lock().use {
        stateFile.sweepTemps()
        val before = loadState()
        val (after, result) = block(before)
        if (after != before) stateFile.write(after.copy(seq = before.seq + 1).toJson().toString(2).toByteArray(Charsets.UTF_8))
        result
      }
    }
  }

  companion object {
    private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()
    const val STATE_FILE = "active_slot.json"
    const val QUARANTINE_FILE = "quarantine.list"
    const val DISABLED_FILE = "disabled"
    const val MANIFEST_FILE = "manifest.json"
    const val LOCK_FILE = ".lock"
    private const val INCOMING_PREFIX = ".incoming-"
    const val COMMIT_TIMEOUT_MS = 3_000L
    const val EARLY_DEATH_WINDOW_MS = 30_000L
    const val CRASH_STREAK_LIMIT = 2
  }
}
