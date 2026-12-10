// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import android.os.FileObserver
import android.util.Log
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The process's one [FileObserver] per directory, shared by every listener that watches it (`files/fusion/`: the JS
 * feed wait in [FusionInstaller.FeedFile] and Home's `FusionFeedReader`).
 *
 * Why not one FileObserver each: AOSP's FileObserver keeps one inotify fd per process and maps watch descriptor →
 * observer. inotify gives the same descriptor for the same inode, so a second FileObserver on a directory already
 * watched takes over the first one's descriptor and the first never hears another event (the Pixel 9 release round:
 * Home's notch froze at its first read while the JS side, which re-reads every second, carried on). Every watcher of a
 * directory therefore goes through here, and only the first one creates the real observer.
 *
 * The mask is fixed ([MASK]): a second `inotify_add_watch` on the same path with a different mask would replace the
 * first mask too, so all listeners take the same events and filter by name themselves.
 */
object SharedDirectoryObserver {
  private const val TAG = "FusionDirWatch"
  /** A replaced file (the broker writes by rename) and a file written in place. */
  const val MASK = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE

  fun interface Listener { fun onEvent(event: Int, path: String?) }

  /** Starts the real watch on [directory] calling [sink]; returns how to stop it, or null when it could not start. */
  fun interface Starter { fun start(directory: File, sink: (Int, String?) -> Unit): (() -> Unit)? }

  /** One listener's registration; [close] is idempotent, and the last close stops the real observer. */
  class Handle internal constructor(private val key: String, private val listener: Listener) {
    @Volatile private var open = true
    fun close() {
      if (!open) return
      open = false
      release(key, listener)
    }
  }

  private class Entry {
    val listeners = CopyOnWriteArrayList<Listener>()
    var stop: () -> Unit = {}
  }

  private val entries = HashMap<String, Entry>()

  private val androidStarter = Starter { directory, sink ->
    // android.jar's FileObserver is a stub on the JVM (throws): the caller then falls back to its own polling.
    try {
      val observer = object : FileObserver(directory, MASK) {
        override fun onEvent(event: Int, path: String?) = sink(event, path)
      }
      observer.startWatching()
      // The lambda holds the observer, and the entry holds the lambda: a collected FileObserver stops watching.
      return@Starter { observer.stopWatching() }
    } catch (_: RuntimeException) {
      null
    }
  }

  /** JVM tests swap this for a fake (android.jar has no working FileObserver there); [resetForTest] restores it. */
  @Volatile var starter: Starter = androidStarter

  /**
   * Adds [listener] to [directory]'s one observer, starting it when this is the first listener. Null when the
   * directory is missing or the observer cannot start (the caller keeps polling); try again later.
   */
  @Synchronized
  fun watch(directory: File, listener: Listener): Handle? {
    if (!directory.isDirectory) return null
    val key = keyOf(directory)
    val entry = entries[key] ?: run {
      // The entry exists before the observer starts: an event that arrives at once already has its list to go to.
      val created = Entry()
      created.stop = starter.start(directory) { event, path -> dispatch(created, event, path) } ?: return null
      entries[key] = created
      created
    }
    entry.listeners += listener
    return Handle(key, listener)
  }

  /** Directories with a live observer (tests, diagnostics). */
  @Synchronized
  fun watched(): Set<String> = entries.keys.toSet()

  private fun dispatch(entry: Entry, event: Int, path: String?) {
    for (listener in entry.listeners) {
      // One listener's fault never silences the others.
      try { listener.onEvent(event, path) } catch (error: RuntimeException) { log("listener failed", error) }
    }
  }

  @Synchronized
  private fun release(key: String, listener: Listener) {
    val entry = entries[key] ?: return
    entry.listeners -= listener
    if (entry.listeners.isEmpty()) {
      entries.remove(key)
      runCatching { entry.stop() }
    }
  }

  private fun keyOf(directory: File): String = try { directory.canonicalPath } catch (_: java.io.IOException) { directory.absolutePath }

  private fun log(message: String, error: Throwable) {
    try { Log.w(TAG, message, error) } catch (_: RuntimeException) { /* android.util.Log is a stub on the JVM */ }
  }

  /** Unit tests only. */
  @Synchronized
  fun resetForTest() {
    entries.values.forEach { runCatching { it.stop() } }
    entries.clear()
    starter = androidStarter
  }
}
