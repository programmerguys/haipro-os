// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import android.os.FileObserver
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The process's one [FileObserver] per directory, shared by every listener that watches it (`files/fusion/`: the JS
 * feed wait in [FusionInstaller.FeedFile] and Home's `FusionFeedReader`).
 *
 * Three AOSP facts shape it:
 *
 * 1. **One observer per inode.** FileObserver keeps one inotify fd per process and maps watch descriptor → observer.
 *    inotify gives the same descriptor for the same inode, so a second FileObserver on a directory already watched
 *    takes over the first one's descriptor, and stopping either removes the kernel watch for both. Every watcher of a
 *    directory therefore goes through here, and only one real observer exists per directory. A re-arm stops the old
 *    observer *before* it starts the new one, or the old one's stop would remove the new one's watch.
 * 2. **The platform holds observers weakly.** `ObserverThread` keeps a `WeakReference`, and `FileObserver.finalize()`
 *    calls `stopWatching()`. The first GC after nobody holds the observer removes the watch without a sound. This
 *    is what froze Home's notch in the Pixel 9 release round: the only strong reference sat in a field nothing
 *    read in a release build (`Entry.stop`, read only by `close()`, which production never calls), so R8 deleted the
 *    write-only field and the observer was collected about 300 ms after start. Now [Entry.watch] is read by every
 *    [audit], [AndroidWatch] reads its observer in [Watch.stop], and consumer-rules.pro keeps both fields.
 * 3. **The kernel drops a watch whose directory goes away** (IN_DELETE_SELF / IN_MOVE_SELF, then IN_IGNORED). The
 *    entry then re-arms on the directory now at that path, creating it again. Every caller owns the directory it
 *    watches.
 *
 * The backstop is [audit], every [AUDIT_MS] on one daemon thread. It re-arms a watch that is missing or on a replaced
 * directory, and one that has gone deaf (the directory changed with no event since the last audit). It also gives
 * every listener a rescan tick (`path == null`), so a listener that re-reads only on a changed `stat` loses at most
 * one period, whatever the platform does to its events. The cost is two `stat`s per period, and none while the device
 * sleeps.
 *
 * The mask is fixed ([MASK]): a second `inotify_add_watch` on the same path with a different mask would replace the
 * first mask too, so all listeners take the same events and filter by name themselves.
 */
object SharedDirectoryObserver {
  private const val TAG = "FusionDirWatch"
  /** IN_IGNORED: the kernel removed this watch (always delivered, never asked for). */
  const val IGNORED = 0x8000
  /** A replaced file (the broker writes by rename), a file written in place, and the directory itself going away. */
  const val MASK = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
  /** Event bits that mean the watch is gone: the directory was removed or renamed away. */
  const val GONE = FileObserver.DELETE_SELF or FileObserver.MOVE_SELF or IGNORED
  /** The backstop period. The JS wait also re-reads every second; the Kotlin side is never more than this stale. */
  const val AUDIT_MS = 2_000L

  /** [path] is the changed name, or null for a rescan: something may have changed, so check cheaply. */
  fun interface Listener { fun onEvent(event: Int, path: String?) }

  /**
   * A running real watch. Whoever holds it holds the platform observer, because a collected FileObserver stops
   * watching. [stop] is called at most once.
   */
  fun interface Watch { fun stop() }

  /** Starts the real watch on [directory] calling [sink]; null when it could not start (retried at the next audit). */
  fun interface Starter { fun start(directory: File, sink: (Int, String?) -> Unit): Watch? }

  /** One listener's registration; [close] is idempotent, and the last close stops the real observer. */
  class Handle internal constructor(private val entry: Entry, private val listener: Listener) {
    @Volatile private var open = true
    fun close() {
      if (!open) return
      open = false
      release(entry, listener)
    }
  }

  /** One watched directory. Guarded by the object's monitor, except [listeners], which dispatch reads without it. */
  class Entry internal constructor(internal val key: String, internal val directory: File) {
    internal val listeners = CopyOnWriteArrayList<Listener>()
    /** The live watch: the strong reference that keeps the platform observer alive. Null until it starts. */
    internal var watch: Watch? = null
    /** The directory's inode when [watch] started; another one means the directory was replaced. */
    internal var identity: Any? = null
    /** The directory's mtime at the last audit or event: a change with no event in between means a deaf watch. */
    internal var seenModified = 0L
    @Volatile internal var heard = false
    @Volatile internal var gone = false
    @Volatile internal var closed = false
    internal var rearms = 0
  }

  private val entries = HashMap<String, Entry>()
  private var auditor: ScheduledExecutorService? = null
  private var auditTask: ScheduledFuture<*>? = null

  /** The platform watch: the FileObserver lives in [observer], read by [stop], so R8 cannot drop the field. */
  private class AndroidWatch(private val observer: FileObserver) : Watch {
    override fun stop() = observer.stopWatching()
  }

  private val androidStarter = Starter { directory, sink ->
    // android.jar's FileObserver is a stub on the JVM (throws): the audit's rescan ticks then stand in for events.
    try {
      val observer = object : FileObserver(directory, MASK) {
        override fun onEvent(event: Int, path: String?) = sink(event, path)
      }
      observer.startWatching()
      AndroidWatch(observer)
    } catch (_: RuntimeException) {
      null
    }
  }

  /** JVM tests swap this for a fake (android.jar has no working FileObserver there); [resetForTest] restores it. */
  @Volatile var starter: Starter = androidStarter

  /** The audit period; 0 turns the periodic audit off (tests call [audit] themselves). */
  @Volatile var auditPeriodMs: Long = AUDIT_MS

  /**
   * Adds [listener] to [directory]'s one observer. The first listener creates the directory when it is missing and
   * starts the observer. When either fails (a refused inotify, a parent that is not writable), the handle still
   * comes back, and the audit retries and sends rescan ticks until it works.
   */
  @Synchronized
  fun watch(directory: File, listener: Listener): Handle {
    val key = keyOf(directory)
    val entry = entries[key] ?: Entry(key, File(key)).also {
      // In the map before the observer starts: an event that arrives at once already has its list to go to.
      entries[key] = it
      arm(it)
    }
    entry.listeners += listener
    ensureAuditor()
    return Handle(entry, listener)
  }

  /** Directories with a live observer (tests, diagnostics). */
  @Synchronized
  fun watched(): Set<String> = entries.values.filter { it.watch != null }.map { it.key }.toSet()

  /** How many times [directory]'s watch was re-armed after it started (tests, diagnostics). */
  @Synchronized
  fun rearms(directory: File): Int = entries[keyOf(directory)]?.rearms ?: 0

  /**
   * The backstop (also run by the periodic auditor). Re-arms every watch that is missing, on a replaced directory,
   * dropped by the kernel or deaf, then sends each listener a rescan tick.
   */
  fun audit() {
    val ticks = ArrayList<Entry>()
    synchronized(this) {
      for (entry in entries.values) {
        val modified = entry.directory.lastModified()
        val deaf = entry.watch != null && !entry.heard && modified != entry.seenModified
        val replaced = entry.watch != null && entry.identity != identityOf(entry.directory)
        if (entry.watch == null || entry.gone || replaced || deaf) {
          if (deaf) log("watch on ${entry.key} heard nothing while the directory changed; re-arming", null)
          rearm(entry)
        }
        entry.heard = false
        entry.seenModified = entry.directory.lastModified()
        ticks += entry
      }
    }
    for (entry in ticks) dispatch(entry, 0, null)
  }

  /** Starts [entry]'s watch; the caller holds the monitor and has stopped any earlier one. */
  private fun arm(entry: Entry) {
    val dir = entry.directory
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return
    // Read the inode before starting: a directory swapped in between then fails the next audit's check.
    val identity = identityOf(dir)
    entry.gone = false
    entry.heard = false
    entry.seenModified = dir.lastModified()
    entry.watch = try {
      starter.start(dir) { event, path -> onPlatformEvent(entry, event, path) }
    } catch (error: RuntimeException) {
      log("cannot watch ${entry.key}", error)
      null
    }
    entry.identity = if (entry.watch != null) identity else null
  }

  /** Stops the old watch first (same inode, same descriptor: stopping it later would remove the new one). */
  private fun rearm(entry: Entry) {
    val old = entry.watch
    entry.watch = null
    if (old != null) {
      runCatching { old.stop() }
      entry.rearms++
    }
    arm(entry)
  }

  private fun onPlatformEvent(entry: Entry, event: Int, path: String?) {
    if (entry.closed) return
    entry.heard = true
    if (event and GONE != 0) {
      // The kernel dropped (or is dropping) this watch: re-arm on whatever is at the path now, then rescan.
      entry.gone = true
      triggerAudit()
      return
    }
    dispatch(entry, event, path)
  }

  private fun dispatch(entry: Entry, event: Int, path: String?) {
    for (listener in entry.listeners) {
      // One listener's fault never silences the others.
      try { listener.onEvent(event, path) } catch (error: RuntimeException) { log("listener failed", error) }
    }
  }

  @Synchronized
  private fun release(entry: Entry, listener: Listener) {
    entry.listeners -= listener
    if (entry.listeners.isEmpty() && entries[entry.key] === entry) {
      entries.remove(entry.key)
      entry.closed = true
      entry.watch?.let { runCatching { it.stop() } }
      entry.watch = null
      if (entries.isEmpty()) stopAuditor()
    }
  }

  private fun ensureAuditor() {
    val period = auditPeriodMs
    if (period <= 0 || auditTask != null) return
    val executor = auditor ?: Executors.newSingleThreadScheduledExecutor { Thread(it, "fusion-dir-audit").apply { isDaemon = true } }
    auditor = executor
    auditTask = executor.scheduleWithFixedDelay({ safeAudit() }, period, period, TimeUnit.MILLISECONDS)
  }

  @Synchronized
  private fun triggerAudit() {
    // The periodic auditor runs it now; with the auditor off (tests), the next audit() call picks the flag up.
    auditor?.takeIf { auditTask != null }?.execute { safeAudit() }
  }

  private fun stopAuditor() {
    auditTask?.cancel(false)
    auditTask = null
  }

  private fun safeAudit() {
    try { audit() } catch (error: Throwable) {
      if (error is VirtualMachineError) throw error
      log("audit failed", error)
    }
  }

  private fun identityOf(directory: File): Any? = try {
    Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
  } catch (_: Exception) {
    null
  }

  private fun keyOf(directory: File): String = try { directory.canonicalPath } catch (_: java.io.IOException) { directory.absolutePath }

  private fun log(message: String, error: Throwable?) {
    try { Log.w(TAG, message, error) } catch (_: RuntimeException) { /* android.util.Log is a stub on the JVM */ }
  }

  /** Unit tests only. */
  @Synchronized
  fun resetForTest() {
    entries.values.forEach { entry -> entry.closed = true; entry.watch?.let { runCatching { it.stop() } } }
    entries.clear()
    stopAuditor()
    starter = androidStarter
    auditPeriodMs = AUDIT_MS
  }
}
