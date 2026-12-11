package org.agentos.agent.bridge.liveshell.island

import android.content.Context
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * `TakuLiveIsland`: the island window's JS side. The same functions and event as `TakuOverlayWindow`
 * (OverlayWindowBridgeModule.kt), so src/liveshell/OverlayWindowBridge.ts's `createOverlayWindow` binds either one,
 * but every call reaches [LiveIslandLauncher]'s own band window, never the control center's.
 */
class LiveIslandBridgeModule : Module() {
  private var releaseListener: ((String) -> Unit)? = null

  override fun definition() = ModuleDefinition {
    Name("TakuLiveIsland")
    Events(EVENT_RELEASED)

    /** JS never opens the island itself (the gate and the watchdog live in the launcher); this asks the launcher. */
    AsyncFunction("show") { _: String?, _: String? ->
      LiveIslandLauncher.ensure(context(), "js")
      LiveIslandLauncher.host(context()).status()
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("hide") { LiveIslandLauncher.hide("js"); LiveIslandLauncher.host(context()).status() }.runOnQueue(Queues.MAIN)

    Function("setTouchableRegions") { regions: List<Any?>?, leaseMs: Double? ->
      LiveIslandLauncher.host(context()).controller.setRegions(regions, leaseMs).toMap()
    }
    Function("renew") { leaseMs: Double? -> LiveIslandLauncher.host(context()).controller.renew(leaseMs).toMap() }
    Function("clearRegions") { LiveIslandLauncher.host(context()).controller.clear(); true }
    Function("reportFault") { reason: String? ->
      val why = "js:${reason.orEmpty().take(64)}"
      LiveIslandLauncher.host(context()).controller.fault(why)
      LiveIslandLauncher.onFault(why)
      true
    }
    Function("reportReady") { LiveIslandLauncher.ready(); true }
    Function("status") { LiveIslandLauncher.host(context()).status() }

    OnStartObserving(EVENT_RELEASED) {
      if (releaseListener == null) {
        val listener: (String) -> Unit = { reason -> sendEvent(EVENT_RELEASED, mapOf("reason" to reason)) }
        LiveIslandLauncher.host(context()).addReleaseListener(listener)
        releaseListener = listener
      }
    }
    OnStopObserving(EVENT_RELEASED) { dropListener() }
    OnDestroy {
      LiveIslandLauncher.existing()?.controller?.fault("reactDestroyed")
      LiveIslandLauncher.onFault("reactDestroyed")
      dropListener()
    }
  }

  private fun dropListener() {
    releaseListener?.let { LiveIslandLauncher.existing()?.removeReleaseListener(it) }
    releaseListener = null
  }

  private fun context(): Context = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("TakuLiveIsland: no React context")

  companion object {
    const val EVENT_RELEASED = "onTouchReleased"
  }
}
