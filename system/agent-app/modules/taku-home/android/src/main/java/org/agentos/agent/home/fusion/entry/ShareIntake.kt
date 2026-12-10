// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.agentos.agent.home.fusion.core.FusionTarget

/**
 * What one share-sheet intent brings (contract §3.5 「分享入口」), read into a [FusionTarget.Share] and a list of
 * [Item]s, with every stream copied into `cacheDir/fusion-share/<id>/`: the read grant the source app gives lasts only
 * while the share Activity lives, so the bytes must be ours before the user picks a destination.
 *
 * - `EXTRA_TEXT`: a link when it holds an `http(s)` address (the first one), else text.
 * - `EXTRA_STREAM`: one or many; at most [MAX_STREAMS] (the rest are dropped and counted); each at most
 *   [MAX_BYTES] (a larger one is skipped and counted, never cut); a stream that cannot be opened, fails while
 *   reading, or stalls past [STREAM_TIMEOUT_MS] is skipped and counted.
 *
 * Pure apart from [Opener], so every intent shape is a JVM test (ShareIntakeTest).
 */
object ShareIntake {
  const val MAX_STREAMS = 10
  const val MAX_BYTES = 25L * 1024 * 1024
  const val STREAM_TIMEOUT_MS = 10_000L
  const val MAX_TEXT = 20_000
  const val STAGE_DIR = "fusion-share"
  /** Staging directories older than this are swept at the next start (a share card killed with the process). */
  const val STALE_MS = 60L * 60 * 1000
  private val URL = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

  /** One stream the intent names: its URI and what the sender or the provider says about it. */
  data class Stream(val uri: String, val mime: String?)

  /** The intent, as plain values (the Activity reads it; tests build it). */
  data class Input(
    val action: String,
    val type: String?,
    val text: String?,
    val subject: String?,
    val streams: List<Stream>,
  )

  /** A provider's name / size / type for a stream (any may be unknown). */
  data class Meta(val name: String?, val size: Long?, val mime: String?)

  /** How streams are opened (ContentResolver on the phone). */
  interface Opener {
    fun meta(uri: String): Meta
    fun open(uri: String): InputStream?
  }

  sealed interface Item {
    data class Text(val text: String) : Item
    data class Link(val url: String, val text: String?, val title: String?) : Item
    /** A staged copy. [kind] is the saved kind: `image` for an image MIME type, else `file`. */
    data class File(val path: String, val name: String, val mime: String, val bytes: Long, val kind: String) : Item
  }

  data class Result(
    val target: FusionTarget.Share,
    val items: List<Item>,
    /** Streams beyond [MAX_STREAMS]. */
    val dropped: Int,
    val tooLarge: Int,
    val unreadable: Int,
    /** The staging directory of this share (delete it when the card closes without handing the files off). */
    val stage: File?,
  ) {
    val empty: Boolean get() = items.isEmpty()
  }

  /** The first `http(s)` address in [text], without trailing punctuation. */
  fun firstUrl(text: String?): String? = text?.let { URL.find(it)?.value?.trimEnd('.', ',', ';', ':', ')', ']', '}', '>', '。', '，', '）') }

  /**
   * Reads [input]: text and links at once, streams copied into a new directory under [cacheDir]/fusion-share.
   * [sourceLabel] is the sharing app's name for the card's second line.
   */
  fun intake(input: Input, cacheDir: File, opener: Opener, sourceLabel: String, timeoutMs: Long = STREAM_TIMEOUT_MS): Result {
    val items = ArrayList<Item>()
    val text = input.text?.take(MAX_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
    val subject = input.subject?.trim()?.takeIf { it.isNotEmpty() }
    val url = firstUrl(text)
    when {
      url != null -> items += Item.Link(url, text?.takeIf { it != url }, subject)
      text != null -> items += Item.Text(text)
    }
    val streams = input.streams.filter { it.uri.isNotBlank() }.distinctBy { it.uri }
    val kept = streams.take(MAX_STREAMS)
    var tooLarge = 0
    var unreadable = 0
    var stage: File? = null
    if (kept.isNotEmpty()) {
      stage = File(File(cacheDir, STAGE_DIR), UUID.randomUUID().toString()).apply { mkdirs() }
      val pool = Executors.newCachedThreadPool { r -> Thread(r, "fusion-share-copy").apply { isDaemon = true } }
      try {
        kept.forEachIndexed { index, stream ->
          when (val copied = copy(stream, index, stage, opener, pool, timeoutMs)) {
            is Copy.Done -> items += copied.item
            Copy.TooLarge -> tooLarge++
            Copy.Unreadable -> unreadable++
          }
        }
      } finally {
        pool.shutdownNow()
      }
      if (stage.list().isNullOrEmpty()) { stage.delete(); stage = null }
    }
    return Result(target(items, subject, sourceLabel), items, streams.size - kept.size, tooLarge, unreadable, stage)
  }

  private sealed interface Copy {
    data class Done(val item: Item.File) : Copy
    data object TooLarge : Copy
    data object Unreadable : Copy
  }

  private fun copy(stream: Stream, index: Int, stage: File, opener: Opener, pool: java.util.concurrent.ExecutorService, timeoutMs: Long): Copy {
    val meta = try { opener.meta(stream.uri) } catch (_: Exception) { Meta(null, null, null) }
    if ((meta.size ?: 0) > MAX_BYTES) return Copy.TooLarge
    val mime = (meta.mime ?: stream.mime)?.lowercase()?.takeIf { MIME.matches(it) && !it.contains('*') } ?: "application/octet-stream"
    val name = safeName(meta.name, index, mime)
    val target = File(stage, name)
    val source = AtomicStream()
    val task: Future<Copy> = pool.submit<Copy> {
      val input = opener.open(stream.uri) ?: return@submit Copy.Unreadable
      source.set(input)
      input.use { from ->
        target.outputStream().use { to ->
          val buffer = ByteArray(64 * 1024)
          var total = 0L
          while (true) {
            val n = from.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES) return@submit Copy.TooLarge
            to.write(buffer, 0, n)
          }
          Copy.Done(Item.File(target.path, name, mime, total, if (mime.startsWith("image/")) "image" else "file"))
        }
      }
    }
    val result = try {
      task.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
      task.cancel(true)
      source.close()                                   // a stalled provider read is unblocked by closing its stream
      Copy.Unreadable
    } catch (_: Exception) {
      Copy.Unreadable
    }
    if (result !is Copy.Done) target.delete()
    return result
  }

  private class AtomicStream {
    @Volatile private var stream: InputStream? = null
    fun set(value: InputStream) { stream = value }
    fun close() { try { stream?.close() } catch (_: Exception) {} }
  }

  private val MIME = Regex("[a-z0-9][a-z0-9.+-]{0,63}/[a-z0-9*][a-z0-9.+*-]{0,63}")

  /** A file name safe in one directory: the provider's display name cleaned, else `shared-<n>.<ext>`. Unique per index. */
  internal fun safeName(display: String?, index: Int, mime: String): String {
    val cleaned = display?.substringAfterLast('/')?.replace(Regex("""[\u0000-\u001f\\:*?"<>|]"""), "_")?.trim()?.trimStart('.')
      ?.take(120)?.takeIf { it.isNotEmpty() }
    val base = cleaned ?: "shared-${index + 1}${extension(mime)}"
    return "${index + 1}-$base"
  }

  private fun extension(mime: String): String = when (mime) {
    "image/jpeg" -> ".jpg"
    "image/png" -> ".png"
    "image/webp" -> ".webp"
    "image/gif" -> ".gif"
    "application/pdf" -> ".pdf"
    "text/plain" -> ".txt"
    "video/mp4" -> ".mp4"
    else -> ""
  }

  /** The card's preview: one line of title, one of source. */
  internal fun target(items: List<Item>, subject: String?, sourceLabel: String): FusionTarget.Share {
    val files = items.filterIsInstance<Item.File>()
    val link = items.filterIsInstance<Item.Link>().firstOrNull()
    val text = items.filterIsInstance<Item.Text>().firstOrNull()
    return when {
      files.size > 1 -> FusionTarget.Share(if (files.all { it.kind == "image" }) "images" else "files",
        subject ?: files.first().name.substringAfter('-'), sourceLabel, files.size)
      files.size == 1 -> FusionTarget.Share(files[0].kind, subject ?: files[0].name.substringAfter('-'),
        "$sourceLabel · ${size(files[0].bytes)}", 1)
      link != null -> FusionTarget.Share("link", link.title ?: host(link.url), "$sourceLabel · ${host(link.url)}", 1)
      text != null -> FusionTarget.Share("text", subject ?: firstLine(text.text), sourceLabel, 1)
      else -> FusionTarget.Share("none", subject ?: "", sourceLabel, 0)
    }
  }

  internal fun host(url: String): String = url.replaceFirst(Regex("(?i)^https?://"), "").substringBefore('/').substringBefore('?').substringBefore('#')

  private fun firstLine(text: String): String = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.let { FusionTarget.clip(it, 80) } ?: ""

  internal fun size(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
  }

  /** Deletes staging directories older than [STALE_MS] (a card that died with its process never cleaned up). */
  fun sweepStale(cacheDir: File, now: Long) {
    File(cacheDir, STAGE_DIR).listFiles()?.forEach { dir ->
      if (now - dir.lastModified() > STALE_MS) dir.deleteRecursively()
    }
  }
}
