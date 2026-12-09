package org.agentos.agent.bridge.devwifi

import android.app.Application
import android.content.Context
import expo.modules.core.interfaces.ApplicationLifecycleListener
import expo.modules.core.interfaces.Package

/**
 * Autolinked by Expo (a `*Package.kt` importing `expo.modules.core.interfaces.Package`), like
 * HotBundlePackage. Installs the dev-only low-latency Wi-Fi lock; on a release build
 * [DevWifiLowLatencyController.install] returns after one flag check.
 */
class DevWifiLowLatencyPackage : Package {
  override fun createApplicationLifecycleListeners(context: Context?): List<ApplicationLifecycleListener> =
    listOf(object : ApplicationLifecycleListener {
      override fun onCreate(application: Application) = DevWifiLowLatencyController.install(application)
    })
}
