package org.agentos.agent.bridge.liveshell.control

/**
 * The live shell's quick settings, without Android (Wave 2B, src/liveshell/SystemControlBridge.ts is the JS side).
 *
 * [QuickSwitchboard] is the state machine between React and the hardware: every read goes through [QuickPlatform]
 * one field at a time, so a field the platform refuses (no BLUETOOTH_CONNECT, no torch, a OEM throwing) reads as
 * `null` and lands in `degraded` while every other field still answers. Every write answers a [ToggleResult] and
 * never throws. A switch that changes asynchronously (Wi-Fi and Bluetooth take a second or two) stays `pending` at
 * its target until a read shows the target or [pendingTimeoutMs] passes; then the real value wins again and the
 * timeout is reported once in `timedOut`.
 *
 * Thread-safe: JS calls in on its own thread while broadcasts arrive on the main thread.
 */
enum class QuickKey(val wire: String) {
  WIFI("wifi"), BLUETOOTH("bluetooth"), FLASHLIGHT("flashlight"), DND("dnd"), AIRPLANE("airplane");

  companion object {
    fun parse(wire: String?): QuickKey? = entries.firstOrNull { it.wire == wire }
  }
}

enum class VolumeStream(val wire: String) {
  MEDIA("media"), RING("ring");

  companion object {
    fun parse(wire: String?): VolumeStream? = entries.firstOrNull { it.wire == wire }
  }
}

/** [level] 0–1. */
data class Battery(val level: Double, val charging: Boolean)

/** What a platform write did. [settingsAction] is the Settings screen that lets the user do it by hand. */
sealed class WriteOutcome {
  object Applied : WriteOutcome()
  data class NeedsUser(val settingsAction: String?, val reason: String) : WriteOutcome()
  data class Denied(val settingsAction: String?, val reason: String) : WriteOutcome()
  data class Unsupported(val reason: String) : WriteOutcome()
}

/** The hardware, one call per field. Any call may throw; the switchboard turns that into a degraded field. */
interface QuickPlatform {
  fun readSwitch(key: QuickKey): Boolean
  fun writeSwitch(key: QuickKey, on: Boolean): WriteOutcome
  /** 0–1. */
  fun readBrightness(): Double
  fun readAutoBrightness(): Boolean
  fun writeBrightness(value: Double): WriteOutcome
  /** 0–1. */
  fun readVolume(stream: VolumeStream): Double
  fun writeVolume(stream: VolumeStream, value: Double): WriteOutcome
  fun readBattery(): Battery
}

data class QuickState(
  /** Every [QuickKey]; null = unreadable here. A pending switch shows its target. */
  val switches: Map<QuickKey, Boolean?>,
  val brightness: Double?,
  val autoBrightness: Boolean?,
  val volumes: Map<VolumeStream, Double?>,
  val battery: Battery?,
  val pending: Set<QuickKey>,
  /** Switches whose write never showed up before the timeout (reported once). */
  val timedOut: Set<QuickKey>,
  /** `<field>:<reason>` for every field that could not be read. */
  val degraded: List<String>,
) {
  /** The JS shape (SystemControlBridge.ts QuickState); [timedOut] is not part of equality for change detection. */
  fun toMap(): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
    for (key in QuickKey.entries) put(key.wire, switches[key])
    put("brightness", brightness)
    put("autoBrightness", autoBrightness)
    put("volume", VolumeStream.entries.associate { it.wire to volumes[it] })
    put("battery", battery?.let { mapOf("level" to it.level, "charging" to it.charging) })
    put("pending", QuickKey.entries.filter { it in pending }.map { it.wire })
    put("timedOut", QuickKey.entries.filter { it in timedOut }.map { it.wire })
    put("degraded", degraded)
  }

  /** The part a change event is about: equal fingerprints mean nothing the user can see changed. */
  fun fingerprint(): Map<String, Any?> = toMap() - "timedOut"
}

data class ToggleResult(
  /** `applied` | `pending` | `needsUser` | `denied` | `unsupported` | `invalid`. */
  val status: String,
  val key: String,
  val value: Any? = null,
  val settingsAction: String? = null,
  val reason: String? = null,
) {
  val ok: Boolean get() = status == APPLIED || status == PENDING

  fun toMap(): Map<String, Any?> = linkedMapOf(
    "ok" to ok, "status" to status, "key" to key, "value" to value, "settingsAction" to settingsAction, "reason" to reason,
  )

  companion object {
    const val APPLIED = "applied"
    const val PENDING = "pending"
    const val NEEDS_USER = "needsUser"
    const val DENIED = "denied"
    const val UNSUPPORTED = "unsupported"
    const val INVALID = "invalid"
  }
}

class QuickSwitchboard(
  private val platform: QuickPlatform,
  private val clock: () -> Long = System::currentTimeMillis,
  val pendingTimeoutMs: Long = DEFAULT_PENDING_TIMEOUT_MS,
) {
  private data class Pending(val target: Boolean, val deadline: Long)

  private val pending = HashMap<QuickKey, Pending>()
  private var lastFingerprint: Map<String, Any?>? = null

  @Synchronized fun snapshot(): QuickState {
    val now = clock()
    val degraded = ArrayList<String>()
    val timedOut = HashSet<QuickKey>()
    val switches = LinkedHashMap<QuickKey, Boolean?>()
    for (key in QuickKey.entries) {
      val observed = read(key.wire, degraded) { platform.readSwitch(key) }
      val wanted = pending[key]
      switches[key] = when {
        wanted == null -> observed
        observed == wanted.target -> { pending.remove(key); observed }
        now >= wanted.deadline -> { pending.remove(key); timedOut += key; observed }
        else -> wanted.target
      }
    }
    return QuickState(
      switches = switches,
      brightness = read("brightness", degraded) { unit(platform.readBrightness()) },
      autoBrightness = read("autoBrightness", degraded) { platform.readAutoBrightness() },
      volumes = VolumeStream.entries.associateWith { stream -> read("volume.${stream.wire}", degraded) { unit(platform.readVolume(stream)) } },
      battery = read("battery", degraded) { platform.readBattery().let { it.copy(level = unit(it.level)) } },
      pending = pending.keys.toSet(),
      timedOut = timedOut,
      degraded = degraded,
    )
  }

  /** The snapshot when it differs from the last one this returned, else null (change events, deduplicated). */
  @Synchronized fun changed(): QuickState? {
    val state = snapshot()
    val print = state.fingerprint()
    if (print == lastFingerprint && state.timedOut.isEmpty()) return null
    lastFingerprint = print
    return state
  }

  /** The earliest pending deadline, so the caller can re-read once it passes even when no broadcast comes. */
  @Synchronized fun nextDeadline(): Long? = pending.values.minOfOrNull { it.deadline }

  /** [value] null flips the current value (a pending switch flips its target). */
  @Synchronized fun toggle(keyWire: String?, value: Boolean?): ToggleResult {
    val key = QuickKey.parse(keyWire) ?: return ToggleResult(ToggleResult.INVALID, keyWire.orEmpty(), reason = "unknownKey")
    val target = value ?: run {
      val current = pending[key]?.target ?: runCatching { platform.readSwitch(key) }.getOrNull()
        ?: return ToggleResult(ToggleResult.INVALID, key.wire, reason = "currentUnknown")
      !current
    }
    val outcome = write { platform.writeSwitch(key, target) }
    if (outcome != WriteOutcome.Applied) {
      pending.remove(key)
      return result(key.wire, target, outcome)
    }
    val settled = runCatching { platform.readSwitch(key) }.getOrNull() == target
    return if (settled) {
      pending.remove(key)
      ToggleResult(ToggleResult.APPLIED, key.wire, target)
    } else {
      pending[key] = Pending(target, clock() + pendingTimeoutMs)
      ToggleResult(ToggleResult.PENDING, key.wire, target)
    }
  }

  @Synchronized fun setBrightness(value: Double): ToggleResult {
    if (!value.isFinite()) return ToggleResult(ToggleResult.INVALID, "brightness", reason = "notFinite")
    val clamped = unit(value)
    return result("brightness", clamped, write { platform.writeBrightness(clamped) })
  }

  @Synchronized fun setVolume(streamWire: String?, value: Double): ToggleResult {
    val stream = VolumeStream.parse(streamWire)
      ?: return ToggleResult(ToggleResult.INVALID, "volume.${streamWire.orEmpty()}", reason = "unknownStream")
    if (!value.isFinite()) return ToggleResult(ToggleResult.INVALID, "volume.${stream.wire}", reason = "notFinite")
    val clamped = unit(value)
    return result("volume.${stream.wire}", clamped, write { platform.writeVolume(stream, clamped) })
  }

  private fun result(key: String, value: Any?, outcome: WriteOutcome): ToggleResult = when (outcome) {
    WriteOutcome.Applied -> ToggleResult(ToggleResult.APPLIED, key, value)
    is WriteOutcome.NeedsUser -> ToggleResult(ToggleResult.NEEDS_USER, key, value, outcome.settingsAction, outcome.reason)
    is WriteOutcome.Denied -> ToggleResult(ToggleResult.DENIED, key, value, outcome.settingsAction, outcome.reason)
    is WriteOutcome.Unsupported -> ToggleResult(ToggleResult.UNSUPPORTED, key, value, reason = outcome.reason)
  }

  private inline fun write(block: () -> WriteOutcome): WriteOutcome = try {
    block()
  } catch (denied: SecurityException) {
    WriteOutcome.Denied(null, reasonOf(denied))
  } catch (failed: RuntimeException) {
    WriteOutcome.Unsupported(reasonOf(failed))
  } catch (failed: LinkageError) {
    WriteOutcome.Unsupported(reasonOf(failed))
  }

  private inline fun <T> read(field: String, degraded: MutableList<String>, block: () -> T): T? = try {
    block()
  } catch (failed: RuntimeException) {
    degraded += "$field:${reasonOf(failed)}"; null
  } catch (failed: LinkageError) {
    degraded += "$field:${reasonOf(failed)}"; null
  }

  companion object {
    const val DEFAULT_PENDING_TIMEOUT_MS = 5_000L

    internal fun reasonOf(error: Throwable): String = error.javaClass.simpleName.ifEmpty { "Error" }

    /** Clamps to 0–1; NaN reads as 0 (a platform answering garbage must not reach React as NaN). */
    internal fun unit(value: Double): Double = if (value.isNaN()) 0.0 else value.coerceIn(0.0, 1.0)
  }
}
