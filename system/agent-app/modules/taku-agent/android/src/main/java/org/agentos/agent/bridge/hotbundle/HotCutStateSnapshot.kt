package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32

/**
 * Fine-grained hot-cut state: the few small values that make a reload invisible — the draft per
 * session, the scroll offset per surface, the current session id — each under its own key, so saving a
 * keystroke appends ~100 bytes and restoring reads only the keys asked for.
 *
 * Storage is MMKV's design in ~200 lines of Kotlin (the Tencent MMKV native library is not linked:
 * it would add a .so per ABI and could not run in JVM unit tests): one mmap'd file, an append-only log
 * of CRC-checked `key → value` records, last write wins, compaction when the log fills. Writes land in
 * the shared page-cache mapping, so they survive the JS runtime being torn down, an in-place reload and
 * a process kill; [flush] forces them to disk before a cut. A torn tail (process died mid-append) fails
 * its CRC and is dropped on open, never the records before it.
 *
 * Deliberately refused: values over [MAX_VALUE_BYTES]. Chat history is the server's and the stores'
 * job; serialising hundreds of KB into one JSON blob per cut is exactly the cost this store exists to
 * avoid, so it fails loudly instead of quietly getting slow.
 *
 * Layout: `"HCS1"` · u32 used bytes · records `u32 crc · u16 keyLen · i32 valueLen (-1 = deleted) · key · value`.
 */
class HotCutStateSnapshot(
  private val file: File,
  private val initialCapacity: Int = INITIAL_CAPACITY,
  /** `temp.renameTo(file)`; tests inject a failing rename. */
  private val renameHook: (File, File) -> Boolean = { temp, target -> temp.renameTo(target) },
) {
  private var channel: FileChannel? = null
  private var map: MappedByteBuffer? = null
  private var used = HEADER
  private val values = LinkedHashMap<String, ByteArray>()

  /** Records dropped on open because their CRC failed (a torn tail after a crash). */
  var droppedOnOpen = 0
    private set

  init {
    open()
  }

  @Synchronized
  fun putString(key: String, value: String) = put(key, value.toByteArray(Charsets.UTF_8))

  @Synchronized
  fun getString(key: String): String? = values[key]?.toString(Charsets.UTF_8)

  @Synchronized
  fun put(key: String, value: ByteArray) {
    val keyBytes = checkKey(key)
    if (value.size > MAX_VALUE_BYTES) throw IllegalArgumentException("VALUE_TOO_LARGE: $key is ${value.size} bytes (max $MAX_VALUE_BYTES); store a reference, not the data")
    if (values[key]?.contentEquals(value) == true) return
    append(keyBytes, value)
    values[key] = value.copyOf()
  }

  @Synchronized
  fun remove(key: String) {
    if (!values.containsKey(key)) return
    // Tombstone first: if the log cannot take it (compaction failed), memory still matches the disk.
    append(checkKey(key), null)
    values.remove(key)
  }

  @Synchronized
  fun keys(prefix: String = ""): List<String> = values.keys.filter { it.startsWith(prefix) }

  @Synchronized
  fun clear() {
    val before = LinkedHashMap(values)
    values.clear()
    try {
      rewrite(initialCapacity)
    } catch (e: Exception) {
      values.putAll(before) // the old log is still the file and still mapped
      throw e
    }
  }

  /** Forces the mapping to storage (msync). The cut calls this once; per-key writes never do. */
  @Synchronized
  fun flush() {
    map?.force()
  }

  @Synchronized
  fun close() {
    map?.force()
    channel?.close()
    channel = null
    map = null
  }

  /** Bytes of the log in use (header + records, live or superseded). */
  @get:Synchronized val usedBytes: Int get() = used

  // ----------------------------------------------------------------------------------------- storage

  private fun open() {
    file.parentFile?.mkdirs()
    val raf = RandomAccessFile(file, "rw")
    val existing = raf.length()
    val capacity = maxOf(existing, initialCapacity.toLong()).toInt()
    if (existing < capacity) raf.setLength(capacity.toLong())
    channel = raf.channel
    map = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity.toLong()).also { it.order(ByteOrder.LITTLE_ENDIAN) }
    load()
  }

  private fun load() {
    val buf = map!!
    values.clear()
    droppedOnOpen = 0
    val magicOk = buf.capacity() >= HEADER && buf.getInt(0) == MAGIC
    val declared = if (magicOk) buf.getInt(4) else HEADER
    if (!magicOk || declared < HEADER || declared > buf.capacity()) {
      if (magicOk) droppedOnOpen = 1
      initHeader()
      return
    }
    var pos = HEADER
    while (pos < declared) {
      val record = readRecord(buf, pos, declared) ?: run { droppedOnOpen += 1; null } ?: break
      val (key, value, next) = record
      if (value == null) values.remove(key) else values[key] = value
      pos = next
    }
    used = pos
    if (pos != declared) buf.putInt(4, used)
  }

  private fun readRecord(buf: MappedByteBuffer, pos: Int, limit: Int): Triple<String, ByteArray?, Int>? {
    if (pos + RECORD_HEADER > limit) return null
    val crc = buf.getInt(pos)
    val keyLen = buf.getShort(pos + 4).toInt() and 0xffff
    val valueLen = buf.getInt(pos + 6)
    if (keyLen == 0 || keyLen > MAX_KEY_BYTES || valueLen < -1 || valueLen > MAX_VALUE_BYTES) return null
    val end = pos + RECORD_HEADER + keyLen + maxOf(valueLen, 0)
    if (end > limit) return null
    val body = ByteArray(end - pos - 4)
    for (i in body.indices) body[i] = buf.get(pos + 4 + i)
    if (crc32(body) != crc) return null
    val key = String(body, 6, keyLen, Charsets.UTF_8)
    val value = if (valueLen < 0) null else body.copyOfRange(6 + keyLen, 6 + keyLen + valueLen)
    return Triple(key, value, end)
  }

  private fun append(key: ByteArray, value: ByteArray?) {
    val size = RECORD_HEADER + key.size + (value?.size ?: 0)
    if (used + size > map!!.capacity()) compact(size)
    val buf = map!!
    // Record first, header last: a crash in between leaves the old `used`, so the half record is ignored.
    used += writeRecord(buf, used, key, value)
    buf.putInt(4, used)
  }

  /** Writes one record at [at] in [buf]; returns its size. Does not touch the header. */
  private fun writeRecord(buf: MappedByteBuffer, at: Int, key: ByteArray, value: ByteArray?): Int {
    val size = RECORD_HEADER + key.size + (value?.size ?: 0)
    val body = ByteArray(size - 4)
    java.nio.ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).apply {
      putShort(key.size.toShort())
      putInt(value?.size ?: -1)
      put(key)
      if (value != null) put(value)
    }
    buf.putInt(at, crc32(body))
    for (i in body.indices) buf.put(at + 4 + i, body[i])
    return size
  }

  /** Rewrites only the live values; doubles the file when they would fill more than half of it. */
  private fun compact(incoming: Int) {
    val live = HEADER + values.entries.sumOf { RECORD_HEADER + it.key.toByteArray(Charsets.UTF_8).size + it.value.size }
    var capacity = map!!.capacity()
    while (live + incoming > capacity / 2) capacity *= 2
    if (capacity > MAX_FILE_BYTES) throw IllegalStateException("SNAPSHOT_FULL: $live live bytes")
    rewrite(capacity)
  }

  /**
   * Builds the compacted log in a temp file, then renames it over the old one: a crash mid-compaction
   * leaves either the old complete log or the new complete log. Nothing of this object changes until the
   * rename succeeded — if building or renaming fails, [map], [channel] and [used] still describe the old
   * log, which is still the file on disk, so later writes keep landing where a reopen will find them.
   */
  private fun rewrite(capacity: Int) {
    val temp = File(file.parentFile, file.name + ".compact")
    temp.delete()
    try {
      RandomAccessFile(temp, "rw").use { raf ->
        raf.setLength(capacity.toLong())
        val out = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity.toLong()).also { it.order(ByteOrder.LITTLE_ENDIAN) }
        var at = HEADER
        for ((k, v) in values) at += writeRecord(out, at, k.toByteArray(Charsets.UTF_8), v)
        out.putInt(0, MAGIC)
        out.putInt(4, at)
        out.force()
      }
      if (!renameHook(temp, file)) throw IllegalStateException("cannot replace ${file.path}")
    } catch (e: Exception) {
      temp.delete()
      throw e
    }
    AtomicFile.fsyncDirectory(file.parentFile!!)
    channel?.close()
    channel = null
    map = null
    open()
  }

  private fun initHeader() {
    val buf = map!!
    buf.putInt(0, MAGIC)
    used = HEADER
    buf.putInt(4, used)
  }

  private fun checkKey(key: String): ByteArray {
    val bytes = key.toByteArray(Charsets.UTF_8)
    require(bytes.isNotEmpty() && bytes.size <= MAX_KEY_BYTES) { "KEY_INVALID: ${bytes.size} bytes" }
    return bytes
  }

  private fun crc32(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()

  companion object {
    private const val MAGIC = 0x31534348 // "HCS1" little-endian
    private const val HEADER = 8
    private const val RECORD_HEADER = 4 + 2 + 4
    const val INITIAL_CAPACITY = 64 * 1024
    const val MAX_KEY_BYTES = 256
    /** One value: a draft, an offset, an id — never a transcript. */
    const val MAX_VALUE_BYTES = 16 * 1024
    const val MAX_FILE_BYTES = 4 * 1024 * 1024

    /** Key schema shared with src/native/hotCut.ts. */
    fun draftKey(sessionId: String) = "draft/$sessionId"
    fun scrollKey(surfaceId: String) = "scroll/$surfaceId"
    const val CURRENT_SESSION_KEY = "session/current"
  }
}
