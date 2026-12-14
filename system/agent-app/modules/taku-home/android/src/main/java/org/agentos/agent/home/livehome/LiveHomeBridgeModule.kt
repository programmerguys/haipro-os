package org.agentos.agent.home.livehome

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.LaunchableApp
import org.json.JSONObject

/**
 * `HomeBridge`: the live desktop's native contract (JS side: `src/livehome/HomeBridge.ts`). Every
 * answer is a JSON string so the contract stays one parser on each side.
 *
 * - `listApps()` → `[{packageName, activityName, label, iconUri, installTime}]`: the native desktop's
 *   own catalog and listing rule, including Live Lab; icons as cached PNG file URIs.
 * - `launchApp(pkg, activity?)`, `openAppInfo(pkg)`, `requestUninstall(pkg)` → `{ok, error?}`: only for
 *   apps the desktop lists. Live Lab must be launched with its exact activity name.
 * - `getLayout()` → string | null, `saveLayout(json)` → `{ok, error?}`: `files/live_home_layout.json`.
 * - `requestNativeFallback(reason)`: trip the breaker and switch Home to the golden desktop now.
 * - `reportReady()`: the first frame is up (the breaker's arm/commit).
 * - `openLiveApp(tool)` → `{ok, error?}`: one of Taku's live system tools (`clock` | `calc` | `files` | `settings`, the
 *   same as `liveapp://<tool>`; bridge/livehosts/sysapps/LiveSysAppActivity.kt). Unknown tools are refused.
 * - `openControlCenter()` → `{ok}`: the live control center overlay (LiveControlCenterLauncher; a no-op unless the
 *   live switch allows it).
 * - `setStatusBarStyle(style)` → `{ok, error?}`: `light` (light icons, for a dark live desktop) or `dark` (dark
 *   icons, Home's native default); LiveStatusBar.kt.
 * - event `onPackagesChanged` `{packageName, change}` after the catalog took the install/removal/update.
 */
class LiveHomeBridgeModule : Module() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var packages: LauncherApps.Callback? = null
  private val packageJobs = mutableListOf<Job>()

  private val context: Context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuHomeBridge")
    Events(EVENT_PACKAGES_CHANGED)

    AsyncFunction("listApps") Coroutine { ->
      val context = context
      withContext(Dispatchers.IO) {
        val catalog = AppCatalog.get(context)
        val icons = LiveHomeIcons(context, catalog)
        val pm = context.packageManager
        val apps = LiveHomeApps.project(
          loadedApps(catalog), context.packageName,
          installTime = { pkg -> runCatching { pm.getPackageInfo(pkg, 0).firstInstallTime }.getOrDefault(0L) },
          iconUri = icons::uri,
        )
        LiveHomeApps.toJson(apps)
      }
    }

    AsyncFunction("launchApp") Coroutine { packageName: String, activityName: String? ->
      val context = context
      val apps = loadedApps(AppCatalog.get(context))
      val app = LiveHomeApps.resolve(apps, context.packageName, packageName, activityName)
        ?: return@Coroutine error("APP_NOT_FOUND")
      // LauncherApps.startMainActivity, exactly as the native desktop launches an icon.
      if (AppCatalog.get(context).launch(app.key)) ok() else error("LAUNCH_FAILED")
    }

    AsyncFunction("openAppInfo") Coroutine { packageName: String ->
      val context = context
      val app = listedApp(context, packageName) ?: return@Coroutine error("APP_NOT_FOUND")
      AppCatalog.get(context).openAppInfo(app.key)
      ok()
    }

    AsyncFunction("requestUninstall") Coroutine { packageName: String ->
      val context = context
      val app = listedApp(context, packageName) ?: return@Coroutine error("APP_NOT_FOUND")
      // The system's own confirmation dialog decides; a system app is refused by the platform itself.
      if (app.system) return@Coroutine error("SYSTEM_APP")
      AppCatalog.get(context).uninstall(app.packageName)
      ok()
    }

    AsyncFunction("getLayout") Coroutine { ->
      val context = context
      withContext(Dispatchers.IO) { LiveHomeRuntime.layout(context).read() }
    }

    AsyncFunction("saveLayout") Coroutine { layoutJson: String ->
      val context = context
      when (val result = withContext(Dispatchers.IO) { LiveHomeRuntime.layout(context).write(layoutJson) }) {
        LiveHomeLayoutStore.Result.Ok -> ok()
        is LiveHomeLayoutStore.Result.Error -> error(result.code)
      }
    }

    Function("requestNativeFallback") { reason: String ->
      LiveHomeRuntime.fallback(context, reason.ifBlank { "unspecified" })
    }

    Function("reportReady") { LiveHomeRuntime.ready(context) }
    Function("reportCalendarHeight") { height: Int -> LiveHomeRuntime.calendarHeight(height) }

    Function("openLiveApp") { tool: String? ->
      if (!org.agentos.agent.bridge.livehosts.sysapps.SysAppRoute.known(tool)) return@Function error("TOOL_UNKNOWN")
      if (org.agentos.agent.bridge.livehosts.sysapps.LiveSysApps.open(context, tool!!)) ok() else error("LAUNCH_FAILED")
    }

    Function("openControlCenter") {
      org.agentos.agent.bridge.liveshell.overlay.LiveControlCenterLauncher.open(context, "home-bridge")
      ok()
    }

    Function("setStatusBarStyle") { style: String? ->
      if (LiveStatusBar.request(style)) ok() else error("STYLE_UNKNOWN")
    }

    OnStartObserving(EVENT_PACKAGES_CHANGED) { watchPackages(context) }
    OnStopObserving(EVENT_PACKAGES_CHANGED) { unwatchPackages(context) }
    OnDestroy {
      runCatching { unwatchPackages(context) }
      scope.coroutineContext[Job]?.cancel()
    }
  }

  /** The catalog lists asynchronously after process start; wait briefly for its first listing. */
  private suspend fun loadedApps(catalog: AppCatalog): List<LaunchableApp> =
    catalog.apps.value.ifEmpty { withTimeoutOrNull(LOAD_TIMEOUT_MS) { catalog.apps.first { it.isNotEmpty() } } ?: catalog.apps.value }

  /** App info and uninstall address an installed package. They never start its launcher activity. */
  private suspend fun listedApp(context: Context, packageName: String): LaunchableApp? =
    LiveHomeApps.visible(loadedApps(AppCatalog.get(context)), context.packageName).firstOrNull { it.packageName == packageName }

  private fun watchPackages(context: Context) {
    if (packages != null) return
    val launcher = context.getSystemService(LauncherApps::class.java) ?: return
    val catalog = AppCatalog.get(context)
    val icons = LiveHomeIcons(context, catalog)
    fun changed(packageName: String, change: String) {
      icons.invalidate(packageName)
      // AppCatalog refreshes on the same callback, asynchronously: send once its listing moved (or a
      // short while later, for an update that keeps the same activities) so a reread sees the change.
      val previous = catalog.apps.value
      packageJobs.removeAll { !it.isActive }
      packageJobs += scope.launch {
        withTimeoutOrNull(SETTLE_TIMEOUT_MS) { catalog.apps.first { it !== previous } }
        sendEvent(EVENT_PACKAGES_CHANGED, mapOf("packageName" to packageName, "change" to change))
      }
    }
    val callback = object : LauncherApps.Callback() {
      override fun onPackageRemoved(packageName: String, user: UserHandle) = changed(packageName, "removed")
      override fun onPackageAdded(packageName: String, user: UserHandle) = changed(packageName, "added")
      override fun onPackageChanged(packageName: String, user: UserHandle) = changed(packageName, "changed")
      override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) =
        packageNames.forEach { changed(it, "available") }
      override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) =
        packageNames.forEach { changed(it, "unavailable") }
    }
    launcher.registerCallback(callback, Handler(Looper.getMainLooper()))
    packages = callback
  }

  private fun unwatchPackages(context: Context) {
    val callback = packages ?: return
    packages = null
    context.getSystemService(LauncherApps::class.java)?.unregisterCallback(callback)
    packageJobs.forEach { it.cancel() }
    packageJobs.clear()
  }

  private fun ok() = JSONObject().put("ok", true).toString()
  private fun error(code: String) = JSONObject().put("ok", false).put("error", code).toString()

  private companion object {
    const val EVENT_PACKAGES_CHANGED = "onPackagesChanged"
    const val LOAD_TIMEOUT_MS = 3_000L
    const val SETTLE_TIMEOUT_MS = 1_500L
  }
}
