// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.bridge.fusion.SharedDirectoryObserver

/**
 * Follows `files/fusion/feed.json`, which the broker replaces by rename (FusionFeed). [Follower] is the reader rule
 * every Fusion client shares (also `src/fusion/feed.ts` and `fusion/cli/feed.py`): only a snapshot with a larger
 * `seq` replaces the held one, and a different `boot` (the broker restarted, its seq started again) re-aligns to
 * whatever that broker publishes. The Android part is the process's one observer of the directory
 * ([SharedDirectoryObserver]: the JS feed wait watches the same directory, and a second FileObserver of our own would
 * take its inotify descriptor away from one of the two). Later reads happen on the observer's or its audit's thread,
 * never on the main thread; the audit's rescan ticks re-read on a changed `stat`, so a lost event costs at most
 * [SharedDirectoryObserver.AUDIT_MS].
 *
 * [sink] is the flow the snapshots land in. FusionHost passes its process-wide one, so a part that subscribed before
 * the reader existed still sees every snapshot.
 */
class FusionFeedReader(private val directory: File, sink: MutableStateFlow<FusionSnapshot> = MutableStateFlow(FusionSnapshot.EMPTY)) {
  /** The seq / boot rule; pure, so the JVM tests drive it directly. */
  class Follower(private val state: MutableStateFlow<FusionSnapshot> = MutableStateFlow(FusionSnapshot.EMPTY)) {
    val snapshots: StateFlow<FusionSnapshot> = state

    /** Offers raw file text; returns true when it replaced the held snapshot. */
    @Synchronized
    fun offer(text: String?): Boolean {
      val next = FusionSnapshot.parse(text) ?: return false
      val held = state.value
      val accept = held.seq < 0 || next.boot != held.boot || next.seq > held.seq
      if (accept) state.value = next
      return accept
    }
  }

  val follower = Follower(sink)
  private var watch: SharedDirectoryObserver.Handle? = null
  @Volatile private var started = false
  /** The file's `stat` at the last read: a rescan tick re-reads only when it differs (the broker renames, so the inode changes). */
  private var readSignature: List<Any?>? = null

  val snapshots: StateFlow<FusionSnapshot> get() = follower.snapshots

  /**
   * Starts watching (idempotent) and reads what is there now. The shared observer creates the directory the broker
   * delivers into, and keeps retrying (with rescan ticks meanwhile) when it cannot create or watch it yet.
   */
  @Synchronized
  fun start() {
    if (started) return
    started = true
    // A named event re-reads at once; a rescan tick (path null: the audit, a re-armed watch) re-reads on a changed stat.
    watch = SharedDirectoryObserver.watch(directory) { _, path ->
      when (path) {
        FILE -> readNow()
        null -> readIfChanged()
      }
    }
    readNow()
  }

  /** Reads the current file once (also after a boot change the observer already reported). */
  fun readNow() {
    val file = File(directory, FILE)
    synchronized(this) { readSignature = signatureOf(file) }
    val text = try {
      if (!file.isFile || file.length() > FusionSnapshot.MAX_CHARS) null else file.readText()
    } catch (_: Exception) {
      null
    }
    follower.offer(text)
  }

  /** Reads only when the file's inode, size or mtime moved since the last read: the backstop for a missed event. */
  fun readIfChanged(): Boolean {
    val now = signatureOf(File(directory, FILE))
    if (synchronized(this) { now == readSignature }) return false
    readNow()
    return true
  }

  private fun signatureOf(file: File): List<Any?>? = try {
    val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    listOf(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime().toMillis())
  } catch (_: Exception) {
    null
  }

  @Synchronized
  fun stop() {
    watch?.close()
    watch = null
    started = false
  }

  companion object {
    const val DIRECTORY = "fusion"
    const val FILE = "feed.json"
  }
}
