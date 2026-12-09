// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * The native rescue tile (spec §4.6): tap = `evolve/undo`, long-press = `evolve/clean`.
 *
 * It exists for the case the watchdogs cannot see: a change that starts, draws and does not crash, but draws the
 * chat blank or stops taking taps. Then nobody can ask the agent to undo, so this tile goes around the whole live
 * layer: no JS, no React, no gateway. It drops a request file into this app's own `files/evolve_rescue/`; the broker
 * (root) polls that directory, runs the action on the evolve ledger and writes the answer back with this app's
 * owner and label ([EvolveRescue] has the protocol). The app never needs the broker's socket, which app uids cannot
 * use.
 *
 * Safe when the broker is not running: a request nobody claims within [EvolveRescue.CLAIM_WAIT_MS] is withdrawn
 * (deleted, so it cannot fire minutes later) and the tile says the rescue service is down and how to reach it over
 * adb. The broker also refuses requests older than a minute.
 */
class EvolveRescueTileService : TileService() {
  private val main = Handler(Looper.getMainLooper())
  private val worker: ExecutorService = Executors.newSingleThreadExecutor()
  private val busy = AtomicBoolean(false)
  @Volatile private var listening = false
  @Volatile private var lastLine: String? = null

  override fun onStartListening() {
    super.onStartListening()
    listening = true
    render()
  }

  override fun onStopListening() {
    listening = false
    super.onStopListening()
  }

  override fun onDestroy() {
    worker.shutdownNow()
    super.onDestroy()
  }

  override fun onClick() {
    super.onClick()
    if (isLocked) unlockAndRun { undo() } else undo()
  }

  private fun undo() {
    if (!busy.compareAndSet(false, true)) return
    lastLine = getString(R.string.evolve_rescue_working)
    render()
    val dir = EvolveRescue.directory(this)
    worker.execute {
      val verdict = try { EvolveRescue.run(dir, EvolveRescue.UNDO) } catch (_: Exception) { EvolveRescue.Verdict.Failed("EVOLVE_RESCUE_IO") }
      main.post {
        busy.set(false)
        val line = EvolveRescue.message(this, EvolveRescue.UNDO, verdict)
        lastLine = line
        Toast.makeText(applicationContext, line, Toast.LENGTH_LONG).show()
        if (listening) render()
      }
    }
  }

  private fun render() {
    val tile = qsTile ?: return
    tile.label = getString(R.string.evolve_rescue_title)
    tile.state = if (busy.get()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = lastLine ?: getString(R.string.evolve_rescue_hint)
    tile.updateTile()
  }
}

/**
 * The tile's long-press. Quick Settings opens the package's `QS_TILE_PREFERENCES` activity on long-press, with
 * the pressed tile in [Intent.EXTRA_COMPONENT_NAME]. This package has two tiles, so only a long-press on the rescue
 * tile runs `evolve/clean`; any other (the Connect tile, or a launch without the extra) gets what Quick Settings shows
 * when a package has no such activity: the app's system info page. Clean is a new ledger commit, so a tap on the
 * tile afterwards (undo) brings everything back.
 */
class EvolveRescueCleanActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val pressed = pressedTile(intent)
    if (pressed != ComponentName(this, EvolveRescueTileService::class.java)) {
      try {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      } catch (_: Exception) {
        // No settings app: nothing else to show.
      }
      finish()
      return
    }
    val app = applicationContext
    val dir = EvolveRescue.directory(app)
    Toast.makeText(app, R.string.evolve_rescue_cleaning, Toast.LENGTH_SHORT).show()
    finish()
    Thread({
      val verdict = try { EvolveRescue.run(dir, EvolveRescue.CLEAN) } catch (_: Exception) { EvolveRescue.Verdict.Failed("EVOLVE_RESCUE_IO") }
      val line = EvolveRescue.message(app, EvolveRescue.CLEAN, verdict)
      Handler(Looper.getMainLooper()).post { Toast.makeText(app, line, Toast.LENGTH_LONG).show() }
    }, "evolve-rescue-clean").start()
  }

  @Suppress("DEPRECATION")
  private fun pressedTile(intent: Intent?): ComponentName? = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent?.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
    else intent?.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME)
  } catch (_: Exception) {
    null
  }
}

/**
 * The rescue protocol, kept free of Android types so it is tested on the JVM. Mirrors the broker's
 * `EvolveActions.serveTile`. Every request has its own files, named by its id, so two at once (a tap and a long-press, or two long-presses)
 * never overwrite or withdraw each other:
 *
 * 1. Write `req-<id>.json` `{id, action, atMs}` atomically (a dot-named temp file the broker ignores, then rename).
 * 2. The broker claims it by renaming it away. Not claimed within [CLAIM_WAIT_MS]: delete it — this request's file
 *    and no other. If the delete wins, nobody will run it ([Verdict.BrokerDown]); if it loses, the broker just
 *    claimed it, so keep waiting.
 * 3. Wait up to [RESULT_WAIT_MS] for `res-<id>.json` (an undo across a shell cut takes ~15 s), then delete it. An
 *    answer nobody collects is removed by the broker after ten minutes.
 */
internal object EvolveRescue {
  const val UNDO = "undo"
  const val CLEAN = "clean"
  const val DIR = "evolve_rescue"
  const val CLAIM_WAIT_MS = 3_000L
  const val RESULT_WAIT_MS = 90_000L
  private const val POLL_MS = 100L

  sealed class Verdict {
    data class Done(val ok: Boolean, val outcome: String?, val code: String?, val seq: Long?) : Verdict()
    object BrokerDown : Verdict()
    object StillRunning : Verdict()
    data class Failed(val code: String) : Verdict()
  }

  fun directory(context: Context): File = File(context.filesDir, DIR)

  fun request(action: String, id: String, atMs: Long): String =
    JSONObject().put("id", id).put("action", action).put("atMs", atMs).toString()

  fun requestFile(dir: File, id: String) = File(dir, "req-$id.json")
  fun resultFile(dir: File, id: String) = File(dir, "res-$id.json")

  /** The result for [id], or null when the answer is absent, torn, or names another request. */
  fun parseResult(text: String?, id: String): Verdict.Done? {
    if (text.isNullOrBlank()) return null
    return try {
      val json = JSONObject(text)
      if (json.optString("id") != id) return null
      Verdict.Done(json.optBoolean("ok"), json.optString("outcome").ifEmpty { null }, json.optString("code").ifEmpty { null },
        if (json.has("seq") && !json.isNull("seq")) json.optLong("seq") else null)
    } catch (_: Exception) {
      null
    }
  }

  fun run(
    dir: File,
    action: String,
    now: () -> Long = System::currentTimeMillis,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    claimWaitMs: Long = CLAIM_WAIT_MS,
    resultWaitMs: Long = RESULT_WAIT_MS,
    newId: () -> String = { UUID.randomUUID().toString() },
  ): Verdict {
    require(action == UNDO || action == CLEAN) { "EVOLVE_RESCUE_INVALID" }
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return Verdict.Failed("EVOLVE_RESCUE_DIR")
    val id = newId()
    val request = requestFile(dir, id)
    val result = resultFile(dir, id)
    val tmp = File(dir, ".req-$id.json.tmp")
    tmp.writeText(request(action, id, now()))
    if (!tmp.renameTo(request)) {
      tmp.delete()
      return Verdict.Failed("EVOLVE_RESCUE_WRITE")
    }
    val started = now()
    var claimed = false
    while (true) {
      readResult(result, id)?.let { result.delete(); return it }
      if (!claimed && !request.exists()) claimed = true
      val waited = now() - started
      if (!claimed && waited >= claimWaitMs) {
        if (request.delete()) return Verdict.BrokerDown
        claimed = true // the broker renamed it a moment ago
      }
      if (waited >= claimWaitMs + resultWaitMs) return Verdict.StillRunning
      sleep(POLL_MS)
    }
  }

  private fun readResult(file: File, id: String): Verdict.Done? = try {
    if (file.isFile) parseResult(file.readText(), id) else null
  } catch (_: Exception) {
    null
  }

  fun message(context: Context, action: String, verdict: Verdict): String = when (verdict) {
    is Verdict.Done -> when {
      verdict.ok && verdict.outcome == "noop" -> context.getString(R.string.evolve_rescue_noop)
      verdict.ok && action == CLEAN -> context.getString(R.string.evolve_rescue_cleaned)
      verdict.ok && verdict.outcome == "partial" -> context.getString(R.string.evolve_rescue_partial)
      verdict.ok -> context.getString(R.string.evolve_rescue_undone)
      verdict.code == "EVOLVE_NOTHING_TO_UNDO" -> context.getString(R.string.evolve_rescue_nothing)
      else -> context.getString(R.string.evolve_rescue_failed, verdict.code ?: "?")
    }
    Verdict.BrokerDown -> context.getString(R.string.evolve_rescue_down, action)
    Verdict.StillRunning -> context.getString(R.string.evolve_rescue_running)
    is Verdict.Failed -> context.getString(R.string.evolve_rescue_failed, verdict.code)
  }
}
