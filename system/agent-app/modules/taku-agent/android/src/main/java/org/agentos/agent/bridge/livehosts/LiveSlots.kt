package org.agentos.agent.bridge.livehosts

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The live shell's slots as the system tools' Live settings list them (src/liveapps/SysAppsBridge.ts `LiveSlot`),
 * and the golden-fallback switch behind its "back to native" buttons.
 *
 * Slot ids are the JS ones (`home`, `control-center`, `lock-canvas`, `sys-apps`); each maps to one
 * [LiveSurfaceGate]. A fallback trips that gate (so it stays native across restarts until the master switch is
 * touched again) and closes the surface if it is up, through the hooks the hosts register here: Home registers the
 * desktop's (taku-home LiveHomeHost; this module never depends on Home), the control center its own.
 */
object LiveSlots {
  data class Slot(val id: String, val surface: String, val label: String)

  val SLOTS = listOf(
    Slot("home", LiveSurfaceGate.HOME, "Desktop"),
    Slot("control-center", LiveSurfaceGate.CONTROL_CENTER, "Control center"),
    Slot("lock-canvas", LiveSurfaceGate.LOCK_CANVAS, "Lock canvas"),
    Slot("sys-apps", LiveSurfaceGate.SYS_APPS, "System tools"),
  )
  const val ALL = "all"

  private val closers = java.util.concurrent.ConcurrentHashMap<String, (String) -> Unit>()

  /** A host's "close now" for [surface] (called on whatever thread asked; post to main yourself). */
  fun registerCloser(surface: String, closer: (String) -> Unit) { closers[surface] = closer }

  fun unregisterCloser(surface: String, closer: (String) -> Unit) { closers.remove(surface, closer) }

  /** `[{id, label, state, bundle}]`. [bundle] is the running hot bundle's build id (short), null on the APK's own. */
  fun list(filesDir: File, bundle: String?): JSONArray = JSONArray(SLOTS.map { slot ->
    val state = LiveSurfaceGate(filesDir, slot.surface).slotState()
    JSONObject().put("id", slot.id).put("label", slot.label).put("state", state)
      .put("bundle", if (state == "live" || state == "trial") bundle?.take(16) ?: JSONObject.NULL else JSONObject.NULL)
  })

  /** `{ok:true}` or `{ok:false, error:"SLOT_UNKNOWN"}`. */
  fun goldenFallback(
    filesDir: File,
    slotId: String?,
    reason: String,
    surfaceFallback: (String, String) -> Unit = { surface, why -> LiveSurfaces.fallback(surface, why) },
  ): JSONObject {
    val targets = if (slotId == ALL) SLOTS else SLOTS.filter { it.id == slotId }
    if (targets.isEmpty()) return JSONObject().put("ok", false).put("error", "SLOT_UNKNOWN")
    val why = "golden:${reason.take(64)}"
    for (slot in targets) {
      runCatching { LiveSurfaceGate(filesDir, slot.surface).trip(why) }
      closers[slot.surface]?.let { runCatching { it(why) } }
      // An Activity-hosted surface that is up goes native the way its own fallback does (the stock tool, the lock
      // screen underneath).
      runCatching { surfaceFallback(slot.surface, why) }
    }
    return JSONObject().put("ok", true)
  }
}
