package org.agentos.agent.bridge.hotbundle

import android.app.Application
import android.content.Context
import com.facebook.react.ReactHost
import expo.modules.core.interfaces.ApplicationLifecycleListener
import expo.modules.core.interfaces.Package
import expo.modules.core.interfaces.ReactNativeHostHandler

/**
 * The JS bundle loader hook for hot slots, autolinked by Expo (a `*Package.kt` importing
 * `expo.modules.core.interfaces.Package`). ExpoReactHostFactory asks every host handler for
 * `getJSBundleFile` before falling back to `assets://index.android.bundle`, so this needs no change to
 * the generated MainApplication or the single TakuReactHost, and it returns null (APK bundle) unless a
 * verified slot is active. It is the same seam expo-updates uses; a later milestone can grow it into a
 * dedicated ReactHostDelegate without touching callers.
 */
class HotBundlePackage : Package {
  override fun createApplicationLifecycleListeners(context: Context?): List<ApplicationLifecycleListener> =
    listOf(object : ApplicationLifecycleListener {
      override fun onCreate(application: Application) = HotBundleRuntime.install(application)
    })

  override fun createReactNativeHostHandlers(context: Context?): List<ReactNativeHostHandler> =
    listOf(object : ReactNativeHostHandler {
      override fun getJSBundleFile(useDeveloperSupport: Boolean): String? = HotBundleRuntime.bundleFile(useDeveloperSupport)

      override fun onDidCreateReactHost(context: Context, reactNativeHost: ReactHost) = HotBundleRuntime.onReactHost(context, reactNativeHost)

      // With no host handlers ExpoReactHostDelegate rethrows instance exceptions; once any handler is
      // registered it only notifies them. Release builds have no other handler, so rethrow to keep the
      // exact crash semantics; dev builds leave errors to the dev launcher's handler.
      override fun onReactInstanceException(useDeveloperSupport: Boolean, exception: Exception) {
        if (useDeveloperSupport) return
        HotBundleRuntime.recordCrash()
        throw exception
      }
    })
}
