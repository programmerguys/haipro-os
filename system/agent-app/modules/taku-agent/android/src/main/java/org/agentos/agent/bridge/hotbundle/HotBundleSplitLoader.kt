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
 * - split slot → `vendor.hbc` then `app.hbc` into the same Hermes runtime. Both loads are queued on the
 *   JS thread's scheduler from this one call, in order, before anything else can be: the vendor layer's
 *   prelude creates the `__d`/`__r` module registry, the app layer fills it and runs the entry. React
 *   Native flushes buffered calls (surface starts) after each script, but those flushes are queued
 *   behind the app layer, which is already in the queue;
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
) : JSBundleLoader() {
  override fun loadScript(delegate: JSBundleLoaderDelegate): String {
    val current = plan()
    return when {
      current != null && current.split -> {
        val (vendor, app) = current.layers
        delegate.loadScriptFromFile(vendor, vendor, false)
        delegate.loadScriptFromFile(app, app, false)
        delivered(current)
        app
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
