package org.agentos.agent.bridge.liveshell.notif

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * `TakuNotifications`: the live shell's notification snapshot and actions for React (src/liveshell/NotificationBridge.ts).
 * `onChanged` carries only `{version}`; JS re-reads `listActive()`, so one storm of posts costs one read per frame
 * at most (the event is coalesced to [COALESCE_MS]).
 */
class NotificationBridgeModule : Module() {
  private val main = Handler(Looper.getMainLooper())
  private var listening: (() -> Unit)? = null
  private val emit = Runnable {
    val core = coreOrNull() ?: return@Runnable
    sendEvent(EVENT, mapOf("version" to core.version.toDouble(), "connected" to core.connected))
  }

  override fun definition() = ModuleDefinition {
    Name("TakuNotifications")
    Events(EVENT)

    Function("listActive") { LiveNotifications.core(context()).listActive() }
    Function("open") { key: String -> LiveNotifications.core(context()).open(key).toMap() }
    Function("dismiss") { key: String -> LiveNotifications.core(context()).dismiss(key).toMap() }
    Function("reply") { key: String, text: String -> LiveNotifications.core(context()).reply(key, text).toMap() }
    Function("permissionGranted") { LiveNotifications.granted(context()) }
    Function("openPermissionSettings") {
      try {
        context().startActivity(LiveNotifications.settingsIntent(context()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
      } catch (_: RuntimeException) {
        false
      }
    }

    OnStartObserving(EVENT) {
      if (listening == null) {
        val listener: () -> Unit = { main.removeCallbacks(emit); main.postDelayed(emit, COALESCE_MS) }
        LiveNotifications.core(context()).addListener(listener)
        listening = listener
      }
    }
    OnStopObserving(EVENT) { stopListening() }
    OnDestroy { stopListening() }
  }

  private fun stopListening() {
    listening?.let { listener -> coreOrNull()?.removeListener(listener) }
    listening = null
    main.removeCallbacks(emit)
  }

  private fun coreOrNull(): NotificationBridgeCore? = appContext.reactContext?.let { LiveNotifications.core(it) }

  private fun context(): Context = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("TakuNotifications: no React context")

  companion object {
    const val EVENT = "onChanged"
    const val COALESCE_MS = 16L
  }
}
