package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Debounces `hot_inbox` change events into one "the push settled" callback (W2 PR-2: no restart to
 * stage). An adb push lands as a burst — each file's CLOSE_WRITE / MOVED_TO, then the `chown` and
 * `restorecon` ATTRIB events — so every relevant event re-arms one [debounceMs] timer and [onSettled] runs
 * once the inbox has been quiet that long. Events for the app's own outputs ([IGNORED]) never re-arm it,
 * and an entry that is a symbolic link is refused here already (staging refuses links too).
 *
 * Live-OS B3: the broker's on-phone hot patcher writes every file complete (`.part` → owner and label → rename)
 * and drops an [ATOMIC_MARKER] holding the SHA-256 of its `manifest.json` just before the manifest. While that
 * marker matches the manifest in the inbox there is nothing left to settle, so the drain runs at once (debounce
 * 0). A stale marker matches no other manifest, so an adb push is never shortened by one.
 *
 * Pure JVM: the Android `FileObserver` adapter lives in [HotBundleRuntime]; tests drive [onEvent].
 */
class HotInboxDebouncer(
  private val inbox: File,
  private val scheduler: HotBundleScheduler,
  private val onSettled: () -> Unit,
  private val debounceMs: Long = DEBOUNCE_MS,
  private val log: (String) -> Unit = {},
) {
  private var timer: Cancellable? = null

  /** One inotify event for [name] (null = the directory itself). */
  @Synchronized
  fun onEvent(name: String?) {
    if (name != null) {
      // The app's own result file and its AtomicFile temps (`last_result.json.tmp-<n>-<t>`).
      if (IGNORED.any { name == it || name.startsWith("$it.tmp") }) return
      if (Files.isSymbolicLink(File(inbox, name).toPath())) {
        log("inbox: $name is a symbolic link; ignored")
        return
      }
    }
    rearm(if (atomicDelivery(inbox)) 0 else debounceMs)
  }

  /** Looks again after [delayMs] (a push not yet readable, or staging refused while a TRIAL runs). */
  @Synchronized
  fun retry(delayMs: Long) = rearm(delayMs)

  @Synchronized
  fun cancel() {
    timer?.cancel()
    timer = null
  }

  private fun rearm(delayMs: Long) {
    timer?.cancel()
    timer = scheduler.schedule(delayMs) {
      synchronized(this) { timer = null }
      onSettled()
    }
  }

  companion object {
    const val DEBOUNCE_MS = 150L
    /** Files the app itself writes into the inbox. */
    val IGNORED = setOf("last_result.json")
    /** Written by the broker's hot patcher: the SHA-256 (hex) of the `manifest.json` it delivered complete. */
    const val ATOMIC_MARKER = ".atomic"
    private const val MANIFEST = "manifest.json"
    private val SHA256_HEX = Regex("[0-9a-f]{64}")

    /**
     * True when [ATOMIC_MARKER] names the `manifest.json` now in [inbox]: every file of that delivery was renamed
     * into place complete before the manifest, so staging may start without waiting for a push to settle.
     * Links, an oversized manifest or marker, or any read failure count as "not atomic" (the normal 150 ms path).
     */
    fun atomicDelivery(inbox: File): Boolean = try {
      val marker = File(inbox, ATOMIC_MARKER)
      val manifest = File(inbox, MANIFEST)
      if (Files.isSymbolicLink(marker.toPath()) || Files.isSymbolicLink(manifest.toPath())) false
      else if (!marker.isFile || !manifest.isFile || marker.length() > 128 || manifest.length() > HotBundleManifest.MAX_ENVELOPE_BYTES) false
      else {
        val expected = Files.readAllBytes(marker.toPath()).toString(Charsets.US_ASCII).trim()
        SHA256_HEX.matches(expected) && sha256Hex(Files.readAllBytes(manifest.toPath())) == expected
      }
    } catch (_: Exception) {
      false
    }

    /**
     * Whether everything a push delivered can be opened by this process right now. Root pushes files
     * as root and only then `chown`s / `restorecon`s them; reading in between fails with EACCES, and a
     * staging attempt then would be refused and the push deleted. Not ready = look again on the next
     * ATTRIB event (or [retry]).
     */
    fun readable(files: List<File>): Boolean = files.all { file ->
      // A link is "ready" on purpose: staging refuses it at once (BoundedFiles: SYMLINK) and the inbox is
      // cleaned, instead of NOFOLLOW's ELOOP looking like a not-yet-readable push retried forever.
      // (`exists()` follows links, so a dangling link must be caught before it.)
      Files.isSymbolicLink(file.toPath()) || !file.exists() || try {
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { it.read(ByteArray(1)) }
        true
      } catch (_: Exception) {
        false
      }
    }
  }
}

/**
 * Level-triggered auto hot cut (W2 PR-2). While the explicit policy [allowed] holds and a build is
 * pending, every [poke] (a staged inbox push, a commit that ended a TRIAL) tries [cut] until one
 * starts:
 *
 * - `Started` / a definitive skip (`nothing-pending`, `disabled`, `promotion-failed`, an error) ends the
 *   attempt series;
 * - `Postponed` (the animation barrier saw a gesture or an animation that would not quiesce) retries with
 *   exponential backoff ([firstBackoffMs] doubling up to [maxBackoffMs]) — a busy barrier no longer leaves
 *   the staged build parked until the next restart;
 * - `trial-in-progress` (the previous cut's TRIAL has not committed yet) looks again after [trialWaitMs].
 *
 * A series gives up after [giveUpMs] and says so; the next poke starts a new one. All attempts run
 * through [scheduler] (the runtime hands them to its io thread, so a cut never overlaps a staging).
 */
class HotCutAutoTrigger(
  private val scheduler: HotBundleScheduler,
  private val allowed: () -> Boolean,
  private val cut: () -> HotCutCoordinator.Outcome,
  private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
  private val log: (String) -> Unit = {},
  private val firstBackoffMs: Long = 100,
  private val maxBackoffMs: Long = 2_000,
  private val trialWaitMs: Long = 400,
  private val giveUpMs: Long = 120_000,
) {
  private var timer: Cancellable? = null
  private var backoff = firstBackoffMs
  private var seriesStart: Long? = null
  @Volatile var attempts = 0
    private set
  @Volatile var lastOutcome: HotCutCoordinator.Outcome? = null
    private set

  /** Re-evaluates the level now (a new series when none is running). */
  @Synchronized
  fun poke() {
    if (seriesStart == null) {
      seriesStart = clock()
      backoff = firstBackoffMs
    }
    schedule(0)
  }

  @Synchronized
  fun cancel() {
    timer?.cancel()
    timer = null
    seriesStart = null
  }

  private fun schedule(delayMs: Long) {
    timer?.cancel()
    timer = scheduler.schedule(delayMs) { attempt() }
  }

  private fun attempt() {
    synchronized(this) { timer = null }
    if (!allowed()) return end("policy off")
    attempts += 1
    val outcome = try { cut() } catch (e: Exception) { HotCutCoordinator.Outcome.Skipped("error: ${e.message}") }
    lastOutcome = outcome
    synchronized(this) {
      val started = seriesStart ?: clock()
      val retryIn = when {
        outcome is HotCutCoordinator.Outcome.Postponed -> backoff.also { backoff = minOf(backoff * 2, maxBackoffMs) }
        outcome is HotCutCoordinator.Outcome.Skipped && outcome.reason == TRIAL_IN_PROGRESS -> trialWaitMs
        else -> null
      }
      if (retryIn == null) return end("$outcome")
      if (clock() - started + retryIn > giveUpMs) return end("gave up after ${clock() - started} ms: $outcome")
      log("auto hot cut: $outcome; retrying in $retryIn ms")
      schedule(retryIn)
    }
  }

  private fun end(why: String) {
    synchronized(this) { seriesStart = null }
    log("auto hot cut: $why")
  }

  companion object {
    const val TRIAL_IN_PROGRESS = "trial-in-progress"
  }
}
