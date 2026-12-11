package org.agentos.agent.bridge.liveshell.control

import android.content.Context
import android.content.Intent
import android.provider.Settings
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * `TakuSystemControl`: the live shell's quick settings for React (src/liveshell/SystemControlBridge.ts).
 * Every function answers; none throws into JS. One switchboard per process, so a hot cut (which recreates
 * this module) keeps pending switches.
 */
class SystemControlBridgeModule : Module() {
  private var observer: QuickStateObserver? = null

  override fun definition() = ModuleDefinition {
    Name("TakuSystemControl")
    Events(EVENT)

    Function("getQuickState") { board(context()).snapshot().toMap() }
    Function("toggle") { key: String, value: Boolean? -> afterWrite(board(context()).toggle(key, value)) }
    Function("setBrightness") { value: Double -> afterWrite(board(context()).setBrightness(value)) }
    Function("setVolume") { stream: String, value: Double -> afterWrite(board(context()).setVolume(stream, value)) }
    /** Opens the Settings screen a `needsUser` answer named; only actions this module itself hands out. */
    Function("openSettings") { action: String -> openSettings(context(), action) }

    OnStartObserving(EVENT) { startObserving() }
    OnStopObserving(EVENT) { stopObserving() }
    OnDestroy { stopObserving() }
  }

  private fun context(): Context = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("TakuSystemControl: no React context")

  private fun afterWrite(result: ToggleResult): Map<String, Any?> {
    board(context()).nextDeadline()?.let { observer?.recheckAt(it) }
    return result.toMap()
  }

  private fun startObserving() {
    if (observer != null) return
    val context = context()
    val board = board(context)
    observer = QuickStateObserver(context, platform(context)) {
      board.changed()?.let { sendEvent(EVENT, it.toMap()) }
      board.nextDeadline()?.let { at -> observer?.recheckAt(at) }
    }.also { runCatching { it.start() } }
  }

  private fun stopObserving() {
    observer?.stop()
    observer = null
  }

  companion object {
    const val EVENT = "onQuickStateChanged"

    /** The Settings screens a `needsUser` / `denied` answer may name (AndroidQuickPlatform). */
    val SETTINGS_ACTIONS: Set<String> = setOf(
      Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_BLUETOOTH_SETTINGS,
      Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, Settings.ACTION_AIRPLANE_MODE_SETTINGS,
      Settings.ACTION_MANAGE_WRITE_SETTINGS, Settings.ACTION_DISPLAY_SETTINGS, Settings.ACTION_SOUND_SETTINGS,
    )

    @Volatile private var platform: AndroidQuickPlatform? = null
    @Volatile private var board: QuickSwitchboard? = null

    @Synchronized internal fun platform(context: Context): AndroidQuickPlatform =
      platform ?: AndroidQuickPlatform(context).also { platform = it }

    @Synchronized internal fun board(context: Context): QuickSwitchboard =
      board ?: QuickSwitchboard(platform(context)).also { board = it }

    internal fun openSettings(context: Context, action: String): Boolean {
      if (action !in SETTINGS_ACTIONS) return false
      return try {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action == Settings.ACTION_MANAGE_WRITE_SETTINGS) intent.data = android.net.Uri.parse("package:${context.packageName}")
        context.startActivity(intent)
        true
      } catch (_: RuntimeException) {
        false
      }
    }
  }
}
