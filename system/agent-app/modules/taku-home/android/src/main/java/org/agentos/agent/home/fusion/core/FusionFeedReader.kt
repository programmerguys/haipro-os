// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Follows `files/fusion/feed.json`, which the broker replaces by rename (FusionFeed). [Follower] is the reader rule
 * every Fusion client shares (also `src/fusion/feed.ts` and `fusion/cli/feed.py`): only a snapshot with a larger
 * `seq` replaces the held one, and a different `boot` (the broker restarted, its seq started again) re-aligns to
 * whatever that broker publishes. The Android part is a [FileObserver] on the directory; reads happen on the
 * observer's thread, never on the main thread.
 */
class FusionFeedReader(private val directory: File) {
  /** The seq / boot rule; pure, so the JVM tests drive it directly. */
  class Follower {
    private val state = MutableStateFlow(FusionSnapshot.EMPTY)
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

  val follower = Follower()
  /** Kept referenced: a collected FileObserver stops watching. */
  private var observer: FileObserver? = null

  val snapshots: StateFlow<FusionSnapshot> get() = follower.snapshots

  /** Starts watching (idempotent) and reads what is there now. Creates the directory the broker delivers into. */
  @Synchronized
  fun start() {
    if (observer != null) return
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return
    val watching = object : FileObserver(directory, MOVED_TO or CLOSE_WRITE) {
      override fun onEvent(event: Int, path: String?) {
        if (path == FILE) readNow()
      }
    }
    watching.startWatching()
    observer = watching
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
    observer?.stopWatching()
    observer = null
  }

  companion object {
    const val DIRECTORY = "fusion"
    const val FILE = "feed.json"
  }
}
