package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.json.JSONArray
import org.json.JSONObject

enum class Slot(val id: String, val dirName: String?) {
  A("a", "slot_a"),
  B("b", "slot_b"),
  /** The read-only golden bundle inside the APK (`assets://index.android.bundle`). */
  BUILTIN("builtin", null);

  val other: Slot get() = when (this) { A -> B; B -> A; BUILTIN -> BUILTIN }

  companion object {
    fun of(id: String?): Slot? = entries.firstOrNull { it.id == id }
  }
}

enum class SlotStatus { COMMITTED, TRIAL }

/** What a slot directory holds, as recorded when it was staged. */
data class SlotRecord(
  val buildId: String,
  val rollbackIndex: Long,
  val sha256: String,
  val size: Long,
  /** Host ABI the slot was staged under; any other host ABI means the APK changed under it. */
  val hostAbi: Int,
  /** fs-verity digest when the kernel sealed the file; lets a launch skip the full SHA-256 pass. */
  val verityDigest: String?,
  /** True once this build reached a JS first-frame commit at least once. */
  val committed: Boolean,
  val drill: String?,
  /** Split slots (manifest v2): fs-verity digest per sealed layer file; [verityDigest] stays single-file. */
  val layerVerity: Map<String, String> = emptyMap(),
) {
  /** The recorded fs-verity digest of slot file [name], whatever the layout. */
  fun verityOf(name: String): String? = layerVerity[name] ?: verityDigest.takeIf { name == HotBundleManifest.BUNDLE_FILE }

  fun toJson(): JSONObject = JSONObject()
    .put("buildId", buildId).put("rollbackIndex", rollbackIndex).put("sha256", sha256).put("size", size)
    .put("hostAbi", hostAbi).put("verityDigest", verityDigest ?: JSONObject.NULL).put("committed", committed)
    .put("drill", drill ?: JSONObject.NULL)
    .apply { if (layerVerity.isNotEmpty()) put("layerVerity", JSONObject(layerVerity)) }

  companion object {
    fun fromJson(json: JSONObject) = SlotRecord(
      buildId = json.getString("buildId"),
      rollbackIndex = json.getLong("rollbackIndex"),
      sha256 = json.getString("sha256"),
      size = json.getLong("size"),
      hostAbi = json.getInt("hostAbi"),
      verityDigest = json.optString("verityDigest").takeIf { !json.isNull("verityDigest") && it.isNotEmpty() },
      committed = json.optBoolean("committed"),
      drill = json.optString("drill").takeIf { !json.isNull("drill") && it.isNotEmpty() },
      layerVerity = json.optJSONObject("layerVerity")?.let { o -> o.keys().asSequence().associateWith { o.getString(it) } } ?: emptyMap(),
    )
  }
}

/** One process start that handed a bundle to React Native. */
data class LaunchRecord(
  val slot: Slot,
  val buildId: String?,
  val at: Long,
  val trial: Boolean,
  val committed: Boolean,
  val crashed: Boolean = false,
  val survived: Boolean = false,
  /** An Activity was in front with this bundle, so the commit deadline applied to it. */
  val armed: Boolean = false,
) {
  fun toJson(): JSONObject = JSONObject()
    .put("slot", slot.id).put("buildId", buildId ?: JSONObject.NULL).put("at", at).put("trial", trial)
    .put("committed", committed).put("crashed", crashed).put("survived", survived).put("armed", armed)

  companion object {
    fun fromJson(json: JSONObject) = LaunchRecord(
      slot = Slot.of(json.getString("slot")) ?: throw IOException("launch slot"),
      buildId = json.optString("buildId").takeIf { !json.isNull("buildId") && it.isNotEmpty() },
      at = json.getLong("at"),
      trial = json.optBoolean("trial"),
      committed = json.optBoolean("committed"),
      crashed = json.optBoolean("crashed"),
      survived = json.optBoolean("survived"),
      armed = json.optBoolean("armed"),
    )
  }
}

/**
 * The crash fuse / escape hatch latch: while set, every launch runs the APK's own (golden) bundle and no
 * hot slot is promoted. Lifted only by a newly signed build above [indexAtLock] (see
 * HotBundleSlotManager.admit), an explicit unlock, or an APK upgrade (which resets the slots anyway).
 */
data class GoldenLock(
  /** `crash-loop:<last fault>` or `escape:<trigger>`. */
  val reason: String,
  val at: Long,
  /** Highest rollback index this phone had seen (floor and every slot) when the lock was set. */
  val indexAtLock: Long,
) {
  fun toJson(): JSONObject = JSONObject().put("reason", reason).put("at", at).put("indexAtLock", indexAtLock)

  companion object {
    fun fromJson(json: JSONObject) = GoldenLock(json.getString("reason"), json.getLong("at"), json.optLong("indexAtLock"))
  }
}

/**
 * `active_slot.json`. Invariants the manager keeps: while COMMITTED, `lastGood == active`; while
 * TRIAL, `lastGood` is the committed slot to fall back to; `pending` is never the active slot.
 */
data class HotBundleState(
  val seq: Long = 0,
  val active: Slot = Slot.BUILTIN,
  val status: SlotStatus = SlotStatus.COMMITTED,
  val lastGood: Slot = Slot.BUILTIN,
  val pending: Slot? = null,
  /** Highest rollback_index ever committed; staging anything lower is a downgrade. */
  val rollbackFloor: Long = 0,
  val slots: Map<Slot, SlotRecord> = emptyMap(),
  val launch: LaunchRecord? = null,
  /** Consecutive early deaths (crash within the early-death window) of the active build. */
  val crashStreak: Int = 0,
  val lastEvent: String? = null,
  /**
   * Fingerprint of the installed APK the slots were written under (see [ApkFingerprint]). Null in a state
   * written before fingerprints existed. Any other APK means the slots may override newer APK JS.
   */
  val apkFingerprint: String? = null,
  /** Times of the latest hot-slot faults (crash, watchdog timeout, death before commit), oldest first. */
  val faults: List<Long> = emptyList(),
  /** Set: the golden (APK) bundle is forced until a newer signed build, an unlock or an APK upgrade. */
  val goldenLock: GoldenLock? = null,
) {
  fun record(slot: Slot): SlotRecord? = if (slot == Slot.BUILTIN) null else slots[slot]

  fun toJson(): JSONObject {
    val slotJson = JSONObject()
    slots.forEach { (slot, record) -> slotJson.put(slot.id, record.toJson()) }
    return JSONObject()
      .put("schema", SCHEMA).put("seq", seq).put("active", active.id).put("status", status.name)
      .put("lastGood", lastGood.id).put("pending", pending?.id ?: JSONObject.NULL)
      .put("rollbackFloor", rollbackFloor).put("slots", slotJson)
      .put("launch", launch?.toJson() ?: JSONObject.NULL).put("crashStreak", crashStreak)
      .put("lastEvent", lastEvent ?: JSONObject.NULL)
      .put("apkFingerprint", apkFingerprint ?: JSONObject.NULL)
      .put("faults", JSONArray(faults))
      .put("goldenLock", goldenLock?.toJson() ?: JSONObject.NULL)
  }

  companion object {
    const val SCHEMA = "haipro.hot-slots/1"

    fun fromJson(json: JSONObject): HotBundleState {
      if (json.optString("schema") != SCHEMA) throw IOException("state schema")
      val slots = LinkedHashMap<Slot, SlotRecord>()
      json.optJSONObject("slots")?.let { obj ->
        for (slot in listOf(Slot.A, Slot.B)) obj.optJSONObject(slot.id)?.let { slots[slot] = SlotRecord.fromJson(it) }
      }
      val state = HotBundleState(
        seq = json.getLong("seq"),
        active = Slot.of(json.getString("active")) ?: throw IOException("active"),
        status = SlotStatus.valueOf(json.getString("status")),
        lastGood = Slot.of(json.getString("lastGood")) ?: throw IOException("lastGood"),
        pending = if (json.isNull("pending")) null else Slot.of(json.getString("pending")),
        rollbackFloor = json.optLong("rollbackFloor"),
        slots = slots,
        launch = json.optJSONObject("launch")?.let(LaunchRecord::fromJson),
        crashStreak = json.optInt("crashStreak"),
        lastEvent = json.optString("lastEvent").takeIf { !json.isNull("lastEvent") && it.isNotEmpty() },
        apkFingerprint = json.optString("apkFingerprint").takeIf { !json.isNull("apkFingerprint") && it.isNotEmpty() },
        faults = json.optJSONArray("faults")?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList(),
        goldenLock = json.optJSONObject("goldenLock")?.let(GoldenLock::fromJson),
      )
      if (state.pending == Slot.BUILTIN || state.pending == state.active) throw IOException("pending")
      if (state.active != Slot.BUILTIN && state.active !in slots) throw IOException("active slot has no record")
      return state
    }
  }
}

/**
 * Crash-safe small-file persistence: write `name.tmp-*`, fsync it, atomically rename over the target,
 * then fsync the directory so the rename itself survives power loss. A reader therefore sees either
 * the old or the new file, never a torn one. [faultHook] lets tests kill the write at each step.
 */
class AtomicFile(val file: File, private val faultHook: ((String) -> Unit)? = null) {
  fun read(): ByteArray? = if (file.isFile) file.readBytes() else null

  fun write(bytes: ByteArray) {
    val dir = file.parentFile ?: throw IOException("no parent")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
    val temp = File(dir, "${file.name}.tmp-${TEMP_SEQ.incrementAndGet()}-${System.nanoTime()}")
    try {
      FileOutputStream(temp).use { out ->
        out.write(bytes)
        out.flush()
        out.fd.sync()
      }
      faultHook?.invoke("before-rename")
      if (!temp.renameTo(file)) throw IOException("rename ${temp.name} -> ${file.name} failed")
      faultHook?.invoke("after-rename")
      fsyncDirectory(dir)
    } finally {
      if (temp.exists()) temp.delete()
    }
  }

  /** Leftover temp files from a write that died before its rename; safe to delete under the lock. */
  fun sweepTemps() {
    file.parentFile?.listFiles()?.filter { it.name.startsWith("${file.name}.tmp-") }?.forEach { it.delete() }
  }

  companion object {
    private val TEMP_SEQ = java.util.concurrent.atomic.AtomicLong()

    fun fsyncDirectory(dir: File) {
      // Linux allows fsync on a read-only directory fd; on filesystems that refuse it the rename is
      // still atomic, only its durability across power loss is weaker.
      try { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } } catch (_: Exception) {}
    }

    fun fsyncFile(file: File) {
      FileOutputStream(file, true).use { it.fd.sync() }
    }
  }
}

/** Build ids that must never run again (`quarantine.list`, one id per line, newest last). */
class QuarantineList(private val store: AtomicFile, private val cap: Int = 256) {
  fun read(): LinkedHashSet<String> {
    val bytes = try { store.read() } catch (_: IOException) { null } ?: return LinkedHashSet()
    return String(bytes, Charsets.UTF_8).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
  }

  fun add(buildId: String) {
    val all = read()
    all.remove(buildId)
    all.add(buildId)
    val kept = all.toList().takeLast(cap)
    store.write((kept.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
  }

  fun toJson(): JSONArray = JSONArray(read().toList())
}
