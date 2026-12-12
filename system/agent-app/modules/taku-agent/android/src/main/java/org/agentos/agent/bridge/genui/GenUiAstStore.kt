package org.agentos.agent.bridge.genui

import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import org.agentos.agent.bridge.hotbundle.TrustAnchors

/**
 * Frame trust policy, aligned with the M1.1 hot-bundle model: the Ed25519 key id is `ed25519:` + the
 * first 8 bytes of SHA-256(SPKI) in hex, and keys only come from [TrustAnchors] loaded from read-only
 * locations. In-app frames (compiled by this APK's own verified JS bundle) need only the SHA-256
 * integrity trailer; a surface fed from outside the process sets [requireSignature]. A frame that
 * carries a signature is always checked, even when signatures are optional.
 */
class GenUiFrameVerifier(
  private val trust: TrustAnchors = TrustAnchors.EMPTY,
  private val requireSignature: Boolean = false,
  private val requireSha: Boolean = true,
) {
  fun verify(bytes: ByteArray, decoded: DecodedGenUiFrame) {
    if (requireSha && !decoded.hasSha) throw GenUiAstRejected("SHA_REQUIRED", "frame has no integrity trailer")
    val signature = decoded.signature
    if (signature == null) {
      if (requireSignature) throw GenUiAstRejected("SIGNATURE_REQUIRED", "unsigned frame")
      return
    }
    val keyId = "ed25519:" + GenUiAstCodec.hex(signature.keyId)
    val key = trust[keyId] ?: throw GenUiAstRejected("UNTRUSTED_KEY", keyId)
    val ok = try {
      Signature.getInstance("Ed25519").run {
        initVerify(key)
        update(bytes, 0, signature.signedLength)
        verify(signature.signature)
      }
    } catch (e: Exception) { false }
    if (!ok) throw GenUiAstRejected("BAD_SIGNATURE", "signature does not verify")
  }

  companion object {
    val INTEGRITY_ONLY = GenUiFrameVerifier()

    /**
     * In-process frames over the binary bridge: same trust domain as the JS bundle that compiled them,
     * so the SHA-256 trailer guards nothing the bridge can corrupt and the encoder may omit it (saving
     * the pure-JS digest). A trailer that is present is still checked by the codec; a signature still
     * verifies.
     */
    val IN_PROCESS = GenUiFrameVerifier(requireSha = false)

    /** Frames from outside the JS bundle: Ed25519 from [trust] is mandatory; the signature covers the digest's job. */
    fun signed(trust: TrustAnchors) = GenUiFrameVerifier(trust, requireSignature = true, requireSha = false)
  }
}

/** One successful commit with its Commit-lane timing split (nanoseconds, monotonic clock). */
class GenUiCommit(
  val snapshot: GenUiSnapshot,
  val diff: PatchDiff,
  val frameBytes: Int,
  val decodeNanos: Long,
  val applyNanos: Long,
  val generation: Long,
) {
  val commitNanos: Long get() = decodeNanos + applyNanos
}

/**
 * Current GenUI tree of one surface. [commit] runs decode → verify → apply under a lock and publishes
 * the new immutable snapshot; [reset] drops it. Both bump a monotonic [generation] and notify listeners
 * *inside* the lock, so events leave the store in generation order and a consumer that hops threads
 * (the UI thread) can still discard anything older than what it already shows. A refused frame
 * changes nothing and notifies nobody.
 */
class GenUiAstStore(
  private val verifier: GenUiFrameVerifier = GenUiFrameVerifier.INTEGRITY_ONLY,
  val probe: GenUiTimingProbe = GenUiTimingProbe(),
  private val clock: () -> Long = System::nanoTime,
) {
  /** Store events. Called with the store lock held: hand the work to another thread, do not call back in. */
  interface Listener {
    fun onCommit(generation: Long, snapshot: GenUiSnapshot, diff: PatchDiff)
    /** The tree was dropped; whatever shows it must clear. */
    fun onReset(generation: Long)
  }

  /** Generation + snapshot read atomically, e.g. for a view mounting while commits run. */
  class State(val generation: Long, val snapshot: GenUiSnapshot)

  @Volatile var snapshot: GenUiSnapshot = GenUiSnapshot.EMPTY
    private set
  @Volatile var generation: Long = 0
    private set

  private val lock = Any()
  private val listeners = CopyOnWriteArrayList<Listener>()

  /** Registers [listener] and returns the state it starts from; every later event has a higher generation. */
  fun subscribe(listener: Listener): State = synchronized(lock) {
    listeners += listener
    State(generation, snapshot)
  }

  fun addListener(listener: Listener) { subscribe(listener) }
  fun removeListener(listener: Listener) { listeners -= listener }
  val hasListeners: Boolean get() = listeners.isNotEmpty()

  /**
   * Decode → verify → apply under the store lock. [policy] overrides the store's verifier for one call:
   * the same surface store serves the in-process JS lane (integrity policy) and the native direct lane
   * ([GenUiSurfaces.commitDirectBytes], signature required), so trust is a property of the source, not
   * of the surface.
   */
  fun commit(bytes: ByteArray, policy: GenUiFrameVerifier = verifier, monotonic: Boolean = false): GenUiCommit = synchronized(lock) {
    val start = clock()
    val decoded = try {
      GenUiAstCodec.decode(bytes).also { policy.verify(bytes, it) }
    } catch (e: GenUiAstRejected) {
      probe.recordRejected(e.code)
      throw e
    }
    val decodedAt = clock()
    val result = try {
      // Legacy snapshots can intentionally rewind. Managed surfaces may only move forward, even
      // on a SET_ROOT resync whose base is ignored by the generic patch engine.
      if (monotonic && decoded.frame.target <= snapshot.revision) {
        throw GenUiAstRejected("BAD_REVISION", "managed target must advance")
      }
      GenUiPatchEngine.apply(snapshot, decoded.frame)
    } catch (e: GenUiAstRejected) {
      probe.recordRejected(e.code)
      throw e
    }
    val appliedAt = clock()
    snapshot = result.snapshot
    val current = ++generation
    val commit = GenUiCommit(result.snapshot, result.diff, bytes.size, decodedAt - start, appliedAt - decodedAt, current)
    probe.recordCommit(commit.decodeNanos, commit.applyNanos, bytes.size)
    for (listener in listeners) listener.onCommit(current, commit.snapshot, commit.diff)
    commit
  }

  /** Drops the tree (surface recreated) and tells mounted views to clear; the next frame must be a snapshot. */
  fun reset() {
    synchronized(lock) {
      snapshot = GenUiSnapshot.EMPTY
      val current = ++generation
      for (listener in listeners) listener.onReset(current)
    }
  }
}

/**
 * Commit-lane timing probe: a fixed ring of the last [capacity] samples per stage, read as p50/p95/max
 * in microseconds. Commit = decode + verify + apply (§4.1 Commit lane for the L1 track); render = the
 * UI-thread View update for the same frame. Photon still needs `dumpsys gfxinfo framestats` on a device.
 */
class GenUiTimingProbe(private val capacity: Int = 1024) {
  data class Stats(val count: Int, val p50Us: Double, val p95Us: Double, val p99Us: Double, val maxUs: Double)

  private class Ring(size: Int) {
    val values = LongArray(size)
    var next = 0
    var count = 0
    fun add(value: Long) { values[next] = value; next = (next + 1) % values.size; if (count < values.size) count++ }
    fun stats(): Stats {
      if (count == 0) return Stats(0, 0.0, 0.0, 0.0, 0.0)
      val sorted = values.copyOf(count).also { it.sort() }
      fun pct(p: Double) = sorted[minOf(count - 1, Math.ceil(p * count).toInt() - 1).coerceAtLeast(0)] / 1000.0
      return Stats(count, pct(0.50), pct(0.95), pct(0.99), sorted[count - 1] / 1000.0)
    }
  }

  private val commit = Ring(capacity)
  private val decode = Ring(capacity)
  private val apply = Ring(capacity)
  private val render = Ring(capacity)
  private val rejected = LinkedHashMap<String, Int>()
  private var totalCommits = 0L
  private var lastBytes = 0

  @Synchronized fun recordCommit(decodeNanos: Long, applyNanos: Long, bytes: Int) {
    decode.add(decodeNanos); apply.add(applyNanos); commit.add(decodeNanos + applyNanos)
    totalCommits++
    lastBytes = bytes
  }

  @Synchronized fun recordRender(nanos: Long) = render.add(nanos)

  @Synchronized fun recordRejected(code: String) { rejected[code] = (rejected[code] ?: 0) + 1 }

  @Synchronized fun commitStats(): Stats = commit.stats()
  @Synchronized fun renderStats(): Stats = render.stats()

  @Synchronized fun toJson(): org.json.JSONObject {
    fun json(stats: Stats) = org.json.JSONObject().put("n", stats.count).put("p50Us", stats.p50Us).put("p95Us", stats.p95Us).put("p99Us", stats.p99Us).put("maxUs", stats.maxUs)
    return org.json.JSONObject()
      .put("commits", totalCommits).put("lastFrameBytes", lastBytes)
      .put("commit", json(commit.stats())).put("decode", json(decode.stats())).put("apply", json(apply.stats())).put("render", json(render.stats()))
      .put("rejected", org.json.JSONObject(rejected as Map<*, *>))
  }
}
