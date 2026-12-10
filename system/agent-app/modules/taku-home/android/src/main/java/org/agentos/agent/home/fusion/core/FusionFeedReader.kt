// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.bridge.fusion.SharedDirectoryObserver

/**
 * Follows `files/fusion/feed.json`, which the broker replaces by rename (FusionFeed). [Follower] is the reader rule
 * every Fusion client shares (also `src/fusion/feed.ts` and `fusion/cli/feed.py`): only a snapshot with a larger
 * `seq` replaces the held one, and a different `boot` (the broker restarted, its seq started again) re-aligns to
 * whatever that broker publishes. The Android part is the process's one observer of the directory
 * ([SharedDirectoryObserver]: the JS feed wait watches the same directory, and a second FileObserver of our own would
 * take its inotify descriptor away from one of the two); reads happen on the observer's thread, never on the main
 * thread.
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

  val snapshots: StateFlow<FusionSnapshot> get() = follower.snapshots

  /** Starts watching (idempotent) and reads what is there now. Creates the directory the broker delivers into. */
  @Synchronized
  fun start() {
    if (started) return
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return
    started = true
    // Null only when the observer cannot start (the JVM, a refused inotify): the snapshot read below still lands.
    watch = SharedDirectoryObserver.watch(directory) { _, path -> if (path == FILE) readNow() }
    readNow()
  }

  /** Reads the current file once (also after a boot change the observer already reported). */
  fun readNow() {
    val file = File(directory, FILE)
    val text = try {
      if (!file.isFile || file.length() > FusionSnapshot.MAX_CHARS) null else file.readText()
    } catch (_: Exception) {
      null
    }
    follower.offer(text)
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
