package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * Pulls a slot's files into the kernel page cache before React Native maps them, so the hot cut does not
 * pay for disk reads. Hermes maps the on-disk bytecode file itself; warming the same file's pages is
 * what makes that mapping fault in from RAM.
 */
fun interface PageCacheWarmer {
  /** Warms [file]; returns the number of bytes covered. */
  fun warm(file: File): Long
}

/**
 * Sequential `read(2)` of the whole file through one reused 64 KiB buffer: every page passes through the
 * kernel page cache (and readahead pulls the next ones in), so the pages are resident when it returns,
 * and nothing of the file stays in the Java heap.
 *
 * Deliberately not `FileChannel.map` + `MappedByteBuffer.load()`: touching a mapped page whose read
 * fails (EIO on a bad block, a file truncated after mapping) raises `SIGBUS`, which no Java `catch`
 * sees — the process dies instead of the warm being skipped — and the unmapped `MappedByteBuffer`
 * keeps its VMA until a GC finalises it. Here the same faults are an `IOException`, which
 * [HotBundlePrewarmer] treats as an optimisation miss. Also not used: `mlock` (red line 7 — pins
 * memory the system cannot reclaim) and `memfd_create` (red line 4 — an anonymous copy that fs-verity
 * cannot seal and Hermes would not share with the file's page cache).
 */
object SequentialReadPageCacheWarmer : PageCacheWarmer {
  private const val BUFFER_BYTES = 64 * 1024
  private val buffer = ThreadLocal.withInitial { ByteArray(BUFFER_BYTES) }

  override fun warm(file: File): Long = FileInputStream(file).use { input ->
    val chunk = buffer.get()
    var total = 0L
    while (true) {
      val n = input.read(chunk)
      if (n < 0) break
      total += n
    }
    total
  }
}

/**
 * Background half of the L2 hot cut: everything expensive happens here, on [executor], before anyone
 * decides to cut. A delivered build (full layers or KB-sized HPD1 patches) is rebuilt, checked against
 * the signed SHA-256s and Ed25519 manifest, fs-verity sealed and installed as the `pending` slot by
 * [HotBundleSlotManager] (the M1.1 safety belt — this class adds no second staging path), then its files
 * are warmed into the page cache. The cut itself ([HotCutCoordinator]) then only promotes, quiesces and
 * reloads.
 */
class HotBundlePrewarmer(
  private val manager: HotBundleSlotManager,
  private val executor: Executor,
  private val warmer: PageCacheWarmer = SequentialReadPageCacheWarmer,
  private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
  private val log: (String) -> Unit = {},
) {
  data class Report(val result: StageResult, val stageMs: Long, val warmMs: Long, val warmedBytes: Long, val warmedFiles: Int)

  private val last = AtomicReference<Report?>(null)

  /** The most recent finished prewarm, for status JSON and the coordinator. */
  val lastReport: Report? get() = last.get()

  /** Stages a split (manifest v2) delivery from [source] in the background, then warms it. */
  fun prewarmSplit(envelope: ByteArray, source: File, done: (Report) -> Unit = {}) =
    submit(done) { manager.stageSplit(envelope, source) }

  /** Stages a single-file (manifest v1) delivery in the background, then warms it. */
  fun prewarmSingle(envelope: ByteArray, bundle: File, done: (Report) -> Unit = {}) =
    submit(done) { bundle.inputStream().use { manager.stage(envelope, it) } }

  /** Synchronous body of the background job (tests call it directly). */
  fun runNow(stage: () -> StageResult): Report {
    val t0 = clock()
    val result = try { stage() } catch (e: Exception) { StageResult.Rejected("IO_ERROR", e.message ?: e.javaClass.simpleName) }
    val t1 = clock()
    var bytes = 0L
    var files = 0
    if (result is StageResult.Staged) {
      for (file in manager.slotFiles(result.slot)) {
        // Warming is an optimisation: a failure only costs the cut some disk reads.
        try { bytes += warmer.warm(file); files += 1 } catch (e: Exception) { log("prewarm ${file.name} failed: ${e.message}") }
      }
    }
    val report = Report(result, t1 - t0, clock() - t1, bytes, files)
    last.set(report)
    log("prewarm ${describe(result)} stage=${report.stageMs}ms warm=${report.warmMs}ms bytes=$bytes files=$files")
    return report
  }

  /** Re-warms whatever slot a plan points at (e.g. the active split slot after a cold start). */
  fun warmPlan(plan: LaunchPlan) = executor.execute {
    val files = if (plan.split) plan.layers.map(::File) else listOfNotNull(plan.bundlePath?.let(::File))
    files.forEach { runCatching { warmer.warm(it) } }
  }

  private fun submit(done: (Report) -> Unit, stage: () -> StageResult) = executor.execute { done(runNow(stage)) }

  private fun describe(result: StageResult) = when (result) {
    is StageResult.Staged -> "staged ${result.manifest.buildId} -> ${result.slot.id}"
    is StageResult.Rejected -> "rejected ${result.code}"
  }
}
