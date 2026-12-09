// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.policy

import android.os.FileObserver
import android.util.Log
import com.haipro.live.policy.PolicyHost
import com.haipro.live.policy.PolicyTrace
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * [PolicyHost.Io] over one host's `live_policy/` directory (spec §1.5), plus the [FileObserver] that feeds the
 * host. Everything the host does with files goes through here, so the hardening lives in one place:
 *
 * - Names are relative (`<id>.json`, `.last_good/<id>.json`, `.status/…`, `.trace/…`, `.quarantine`): at most two
 *   segments of `[A-Za-z0-9._-]`, never `.`/`..`. Anything else is an [IOException].
 * - No symbolic links anywhere: the root, a sub-directory or the file itself being a link is an [IOException]
 *   (checked on every call, so a directory swapped for a link after start-up is refused too), and the final open
 *   uses `O_NOFOLLOW`. Only regular files are read (a FIFO would block the reader).
 * - Reads are bounded: at most `max + 1` bytes, so the parser sees an oversized table as `POLICY_TOO_LARGE`
 *   without the host ever buffering the whole file.
 * - Writes are atomic: `.<name>.tmp` created exclusively (`O_CREAT|O_EXCL`, a planted link is removed, never
 *   followed), fsync, then rename over the target. Temporary names start with `.`, which the host ignores.
 *
 * [schedule] runs on one daemon thread (commit timers and receipt writes after a fault); file events arrive on
 * the platform's FileObserver thread. Neither is the UI thread.
 */
class AndroidPolicyDirectory(
  val root: File,
  private val scheduler: ScheduledExecutorService = defaultScheduler(),
  private val logger: (String) -> Unit = { Log.i(TAG, it) },
) : PolicyHost.Io {
  private val rootPath: Path = root.toPath()

  /** Creates the directory and its sub-directories. Refuses a root that is a symbolic link. */
  @Throws(IOException::class)
  fun prepare() {
    if (Files.isSymbolicLink(rootPath)) throw IOException("$rootPath is a symbolic link")
    if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(rootPath)
    for (dir in SUBDIRS) ensureDir(rootPath.resolve(dir))
  }

  override fun readBounded(name: String, max: Int): ByteArray {
    val path = resolve(name)
    refuseLinks(path)
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw FileNotFoundException(name)
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("$name is not a regular file")
    val channel = try {
      Files.newByteChannel(path, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))
    } catch (_: NoSuchFileException) {
      throw FileNotFoundException(name)
    }
    channel.use {
      val input = Channels.newInputStream(it)
      val limit = max.toLong() + 1
      val out = java.io.ByteArrayOutputStream(minOf(limit, 8192L).toInt())
      val chunk = ByteArray(8192)
      var total = 0L
      while (total < limit) {
        val n = input.read(chunk, 0, minOf(chunk.size.toLong(), limit - total).toInt())
        if (n < 0) break
        out.write(chunk, 0, n)
        total += n
      }
      return out.toByteArray()
    }
  }

  override fun writeAtomic(name: String, bytes: ByteArray) {
    val target = resolve(name)
    val parent = target.parent
    if (parent != rootPath) ensureDir(parent)
    refuseLinks(parent)
    val tmp = parent.resolve(".${target.fileName}.tmp")
    Files.deleteIfExists(tmp) // removes a stale file or a planted link itself, never what it points to
    try {
      FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
        channel.force(true)
      }
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: IOException) {
      runCatching { Files.deleteIfExists(tmp) }
      throw e
    }
  }

  override fun delete(name: String) {
    try {
      val path = resolve(name)
      refuseLinks(path.parent)
      Files.deleteIfExists(path)
    } catch (e: IOException) {
      log("cannot delete $name: $e")
    }
  }

  override fun nowNanos(): Long = System.nanoTime()

  override fun log(line: String) = logger(line)

  override fun schedule(delayMs: Long, task: Runnable) {
    scheduler.schedule({
      try {
        task.run()
      } catch (t: Throwable) {
        if (t is VirtualMachineError) throw t
        log("scheduled policy task failed: $t")
      }
    }, maxOf(0L, delayMs), TimeUnit.MILLISECONDS)
  }

  override fun openTrace(name: String, capacity: Int): PolicyTrace {
    val path = resolve(name)
    ensureDir(path.parent)
    refuseLinks(path)
    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw IOException("$name is not a regular file")
    }
    return PolicyTrace.map(path.toFile(), capacity)
  }

  /**
   * Starts watching the root for tables renamed in, written, removed or renamed away, and forwards each file name.
   * The caller keeps the returned observer referenced (a collected FileObserver stops watching).
   */
  fun watch(onName: (String) -> Unit): FileObserver {
    @Suppress("DEPRECATION") // the File constructor needs API 29; this one works everywhere
    val observer = object : FileObserver(root.path, WATCH_MASK) {
      override fun onEvent(event: Int, path: String?) {
        if (path == null) return
        try {
          onName(path)
        } catch (t: Throwable) {
          if (t is VirtualMachineError) throw t
          log("policy file event $path failed: $t")
        }
      }
    }
    observer.startWatching()
    return observer
  }

  /** Runs [task] on the scheduler thread now. */
  fun execute(task: Runnable) = schedule(0, task)

  private fun resolve(name: String): Path {
    val parts = name.split('/')
    if (name.isEmpty() || parts.size > 2 || parts.any { !SEGMENT.matches(it) || it == "." || it == ".." }) {
      throw IOException("bad policy file name: $name")
    }
    return rootPath.resolve(name)
  }

  /** Every component from the root down to [path] (inclusive) must not be a symbolic link. */
  private fun refuseLinks(path: Path) {
    var p: Path? = path
    while (p != null) {
      if (Files.isSymbolicLink(p)) throw IOException("symbolic link refused: ${rootPath.relativize(p).toString().ifEmpty { "." }}")
      if (p == rootPath) return
      p = p.parent
    }
    throw IOException("$path is outside $rootPath")
  }

  private fun ensureDir(dir: Path) {
    refuseLinks(dir)
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) throw IOException("$dir is not a directory")
      Files.createDirectory(dir)
    }
  }

  companion object {
    private const val TAG = "LivePolicy"
    val SUBDIRS = listOf(".last_good", ".status", ".trace")
    private val SEGMENT = Regex("[A-Za-z0-9._-]{1,128}")
    const val WATCH_MASK = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE

    fun defaultScheduler(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "live-policy").apply { isDaemon = true }
    }
  }
}
