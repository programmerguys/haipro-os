package org.agentos.agent.bridge.liveshell.overlay

import android.content.Context
import android.os.Bundle
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * `TakuOverlayWindow`: the live shell's overlay window and its touch claims for React
 * (src/liveshell/OverlayWindowBridge.ts). The claims live in native ([TouchableRegionController]); React only asks.
 * This module going away (a reload, a hot cut, a crash of the React context) releases every claim at once.
 */
class OverlayWindowBridgeModule : Module() {
  private var releaseListener: ((String) -> Unit)? = null

  override fun definition() = ModuleDefinition {
    Name("TakuOverlayWindow")
    Events(EVENT_RELEASED)

    AsyncFunction("show") { component: String?, propsJson: String? ->
      val name = component ?: DEFAULT_COMPONENT
      if (name !in COMPONENTS) return@AsyncFunction mapOf("shown" to false, "error" to "unknownComponent")
      LiveOverlay.host(context()).show(name, props(propsJson))
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("hide") { LiveOverlay.host(context()).hide() }.runOnQueue(Queues.MAIN)

    Function("setTouchableRegions") { regions: List<Any?>?, leaseMs: Double? ->
      LiveOverlay.host(context()).controller.setRegions(regions, leaseMs).toMap()
    }
    Function("renew") { leaseMs: Double? -> LiveOverlay.host(context()).controller.renew(leaseMs).toMap() }
    Function("clearRegions") { LiveOverlay.host(context()).controller.clear(); true }
    /** JS reports its own failure (an error boundary, the global handler): native releases at once. */
    Function("reportFault") { reason: String? ->
      val why = "js:${reason.orEmpty().take(64)}"
      LiveOverlay.host(context()).controller.fault(why)
      // An on-demand control center goes away entirely (and trips its breaker), not just pass-through.
      LiveControlCenterLauncher.onFault(why)
      true
    }
    /** The hosted root drew its first frame (LiveControlCenterLauncher's 1.5 s watchdog). */
    Function("reportReady") { LiveControlCenterLauncher.ready(); true }
    Function("status") { LiveOverlay.host(context()).status() }

    OnStartObserving(EVENT_RELEASED) {
      if (releaseListener == null) {
        val listener: (String) -> Unit = { reason -> sendEvent(EVENT_RELEASED, mapOf("reason" to reason)) }
        LiveOverlay.host(context()).addReleaseListener(listener)
        releaseListener = listener
      }
    }
    OnStopObserving(EVENT_RELEASED) { dropListener() }
    OnDestroy {
      LiveOverlay.existing()?.controller?.fault("reactDestroyed")
      LiveControlCenterLauncher.onFault("reactDestroyed")
      dropListener()
    }
  }

  private fun dropListener() {
    releaseListener?.let { LiveOverlay.existing()?.removeReleaseListener(it) }
    releaseListener = null
  }

  private fun context(): Context = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("TakuOverlayWindow: no React context")

  private fun props(json: String?): Bundle {
    val bundle = Bundle()
    if (json.isNullOrEmpty()) return bundle
    try {
      val obj = org.json.JSONObject(json)
      for (key in obj.keys()) {
        when (val value = obj.get(key)) {
          is String -> bundle.putString(key, value)
          is Boolean -> bundle.putBoolean(key, value)
          is Number -> bundle.putDouble(key, value.toDouble())
        }
      }
    } catch (_: org.json.JSONException) {
      // Malformed props: the root renders with its defaults.
    }
    return bundle
  }

  companion object {
    const val EVENT_RELEASED = "onTouchReleased"
    const val DEFAULT_COMPONENT = "LiveControlCenter"
    /** The AppRegistry roots this window may host (index.ts). */
    val COMPONENTS = setOf(DEFAULT_COMPONENT)
  }
}

/** The process's one overlay window; it outlives module instances (hot cuts recreate modules, not the window). */
object LiveOverlay {
  @Volatile private var host: OverlayWindowHost? = null

  @Synchronized fun host(context: Context): OverlayWindowHost = host ?: OverlayWindowHost(context).also { host = it }

  fun existing(): OverlayWindowHost? = host
}
