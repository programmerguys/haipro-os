package org.agentos.agent.bridge.hotbundle

import android.content.res.AssetManager
import com.facebook.react.ReactHost
import com.facebook.react.bridge.JSBundleLoader
import com.facebook.react.bridge.JSBundleLoaderDelegate

/**
 * The host's JS bundle loader while hot bundles are on. React Native asks the host delegate for its
 * loader every time it creates the instance (cold start, [HotCutCoordinator]'s in-place reload, a
 * rollback reload), and this one asks [plan] each time, so one object serves every case:
 *
 * - split slot → `vendor.hbc` then `app.hbc` into the same Hermes runtime (manifest v2), or `vendor.hbc` →
 *   `overlay.hbc` → `app.hbc` (manifest v3). All loads are queued on the JS thread's scheduler from this one
 *   call, in order, before anything else can be: the vendor layer's prelude creates the `__d`/`__r` module
 *   registry, the overlay defines the changed first-party modules, and the app layer's own definitions of
 *   those ids are then ignored — Metro's production `define` keeps the first definition
 *   (`if (modules.has(moduleId)) return`) — before it runs the entry. Still one runtime, one ReactHost
 *   (red line 1). React Native flushes buffered calls (surface starts) after each script, but those flushes
 *   are queued behind the app layer, which is already in the queue;
 * - single-file slot → that file, as M1.1's `getJSBundleFile` seam would;
 * - otherwise → the APK's `assets://index.android.bundle`, exactly Expo's own fallback.
 *
 * Every load is a plain on-disk (or APK asset) file read by React Native's own loader: no memfd, no
 * second runtime, no second host.
 */
class HotBundleSplitLoader(
  private val assets: AssetManager?,
  private val plan: () -> LaunchPlan?,
  private val delivered: (LaunchPlan?) -> Unit = {},
  private val assetUrl: String = "assets://${HotBundleManifest.BUNDLE_FILE}",
  /** Hot-cut timeline marks: [MARK_INSTANCE] when React asks for the bundle (new instance built). */
  private val mark: (String) -> Unit = {},
) : JSBundleLoader() {
  override fun loadScript(delegate: JSBundleLoaderDelegate): String {
    mark(MARK_INSTANCE)
    val current = plan()
    return when {
      current != null && current.split -> {
        val layers = current.layers
        // The signed manifest fixed the order (vendor first: it creates the registry; app last: it runs the
        // entry); the plan copies it. Anything but two or three layers is a bug, never a partial load.
        check(layers.size in 2..3) { "unexpected split layers: $layers" }
        for (layer in layers) delegate.loadScriptFromFile(layer, layer, false)
        delivered(current)
        layers.last()
      }
      current?.bundlePath != null -> {
        delegate.loadScriptFromFile(current.bundlePath, current.bundlePath, false)
        delivered(current)
        current.bundlePath
      }
      else -> {
        delegate.loadScriptFromAssets(checkNotNull(assets) { "no AssetManager" }, assetUrl, true)
        delivered(current)
        assetUrl
      }
    }
  }

  companion object {
    const val MARK_INSTANCE = "instance"

    /**
     * Installs [loader] as the host delegate's loader through the `_jsBundleLoader` backing field that
     * ExpoReactHostDelegate keeps for exactly this (expo-dev-launcher replaces it the same way). Returns
     * false — and changes nothing — when the host or delegate is not the expected shape, in which case
     * split slots stay unlaunchable (see [HotBundleSlotManager]'s `splitSupported`).
     */
    fun install(host: ReactHost, loader: JSBundleLoader, log: (String) -> Unit): Boolean = try {
      val delegate = fieldValue(host, "reactHostDelegate") ?: error("no reactHostDelegate on ${host.javaClass.name}")
      val field = findField(delegate.javaClass, "_jsBundleLoader") ?: error("no _jsBundleLoader on ${delegate.javaClass.name}")
      field.isAccessible = true
      if (field.get(delegate) != null) error("another loader is installed (${field.get(delegate)?.javaClass?.name})")
      field.set(delegate, loader)
      true
    } catch (e: Throwable) {
      log("split loader not installed: ${e.message}")
      false
    }

    private fun fieldValue(target: Any, name: String): Any? {
      // TakuReactHost delegates ReactHost by `host`; unwrap one level of Kotlin delegation first.
      val direct = findField(target.javaClass, name)
      if (direct != null) return direct.apply { isAccessible = true }.get(target)
      val inner = target.javaClass.declaredFields.firstOrNull { ReactHost::class.java.isAssignableFrom(it.type) }
        ?.apply { isAccessible = true }?.get(target) ?: return null
      return findField(inner.javaClass, name)?.apply { isAccessible = true }?.get(inner)
    }

    private fun findField(type: Class<*>, name: String): java.lang.reflect.Field? {
      var c: Class<*>? = type
      while (c != null) {
        c.declaredFields.firstOrNull { it.name == name }?.let { return it }
        c = c.superclass
      }
      return null
    }
  }
}
