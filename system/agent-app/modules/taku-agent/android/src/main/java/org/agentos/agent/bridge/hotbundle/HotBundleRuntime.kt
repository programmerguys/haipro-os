package org.agentos.agent.bridge.hotbundle

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.security.FileIntegrityManager
import android.util.Log
import com.facebook.react.ReactHost
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Process-wide glue between [HotBundleSlotManager] and the app: trust anchors, the JS bundle hook used
 * by [HotBundlePackage], Activity-driven watchdog arming, crash recording, the root-only drill inbox and
 * the in-place ReactHost reload after a rollback. With no trusted key installed (the default build)
 * every launch resolves to the APK's own bundle and nothing here changes the start-up path.
 */
object HotBundleRuntime {
  private const val TAG = "HotBundle"
  /** Read-only trust locations: the APK asset and system partitions; never app-writable storage. */
  private const val TRUST_ASSET = "hot-bundle/trust.json"
  private val SYSTEM_TRUST = listOf("/system_ext/etc/haipro/hot-bundle-trust.json", "/product/etc/haipro/hot-bundle-trust.json")
  private const val INBOX = "hot_inbox"
  private const val CRASH_EARLY_DELAY_MS = 1_500L

  @Volatile private var manager: HotBundleSlotManager? = null
  @Volatile private var plan: LaunchPlan? = null
  @Volatile private var foreground = false
  private var watchdog: HotBundleWatchdog? = null
  private var reactHost: WeakReference<ReactHost>? = null
  private val main by lazy { Handler(Looper.getMainLooper()) }
  private val timers by lazy { Handler(HandlerThread("hot-bundle-watchdog").apply { start() }.looper) }
  private val io = Executors.newSingleThreadExecutor { Thread(it, "hot-bundle-io") }

  @Synchronized
  fun install(application: Application) {
    if (manager != null) return
    val created = try { createManager(application) } catch (e: Exception) {
      Log.w(TAG, "hot bundles off: ${e.message}")
      return
    }
    manager = created
    watchdog = HotBundleWatchdog(created, { delay, task ->
      val runnable = Runnable { runCatching { task.run() }.onFailure { Log.w(TAG, "watchdog task failed", it) } }
      timers.postDelayed(runnable, delay)
      Cancellable { timers.removeCallbacks(runnable) }
    }, ::onRollback)
    installCrashRecorder()
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
      override fun onActivityResumed(activity: Activity) { foreground = true; maybeArm() }
      override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
      override fun onActivityStarted(activity: Activity) {}
      override fun onActivityPaused(activity: Activity) {}
      override fun onActivityStopped(activity: Activity) {}
      override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
      override fun onActivityDestroyed(activity: Activity) {}
    })
    if (created.enabled) io.execute { consumeInbox(application) }
  }

  private fun createManager(context: Context): HotBundleSlotManager {
    val anchors = ArrayList<TrustAnchors>()
    try {
      context.assets.open(TRUST_ASSET).use { anchors += TrustAnchors.parse(it.readBytes().toString(Charsets.UTF_8)) }
    } catch (_: java.io.FileNotFoundException) {
    } catch (e: Exception) { Log.w(TAG, "APK trust ignored: ${e.message}") }
    for (path in SYSTEM_TRUST) {
      val file = File(path)
      if (!file.isFile) continue
      try { anchors += TrustAnchors.parse(file.readText()) } catch (e: Exception) { Log.w(TAG, "$path ignored: ${e.message}") }
    }
    // No trust = feature off: skip even the reflective API lookup.
    val verity: FsVerity = if (anchors.isNotEmpty() && Build.VERSION.SDK_INT >= 35) AndroidFsVerity(context) else FsVerity.Unsupported
    return HotBundleSlotManager(
      root = File(context.filesDir, "hot_slots"),
      verifier = HotBundleVerifier(TrustAnchors.merge(*anchors.toTypedArray())),
      fsVerity = verity,
      log = { Log.i(TAG, it) },
    )
  }

  /** [HotBundlePackage]'s `getJSBundleFile`: a slot file path, or null for the APK bundle. */
  fun bundleFile(useDeveloperSupport: Boolean): String? {
    if (useDeveloperSupport) return null
    val current = manager ?: return null
    val resolved = synchronized(this) { plan ?: current.resolveForLaunch().also { plan = it } }
    Log.i(TAG, "JS from ${resolved.slot.id} build=${resolved.buildId} trial=${resolved.trial} (${resolved.reason})")
    maybeArm()
    return resolved.bundlePath
  }

  fun onReactHost(host: ReactHost) {
    reactHost = WeakReference(host)
  }

  /** Called from JS once its first frame committed (see src/native/hotBundle.ts). */
  fun commitReady(): String {
    val current = plan?.takeIf { it.slot != Slot.BUILTIN } ?: return JSONObject().put("result", "builtin").toString()
    val dog = watchdog ?: return JSONObject().put("result", "off").toString()
    if (current.drill == "withhold-commit") {
      Log.w(TAG, "drill withhold-commit: ignoring the first-frame commit of ${current.buildId}")
      return JSONObject().put("result", "withheld").toString()
    }
    val result = dog.commitReady(current)
    if (current.drill == "crash-early") {
      main.postDelayed({ throw IllegalStateException("hot-bundle drill crash-early (${current.buildId})") }, CRASH_EARLY_DELAY_MS)
    }
    return JSONObject().put("result", result.javaClass.simpleName).put("buildId", current.buildId ?: JSONObject.NULL).toString()
  }

  fun statusJson(): String = manager?.statusJson(plan)?.toString() ?: JSONObject().put("enabled", false).toString()

  /** Records an instance exception before the host rethrows it (see [HotBundlePackage]). */
  fun recordCrash() {
    val current = plan ?: return
    if (current.slot == Slot.BUILTIN) return
    runCatching { manager?.recordCrash() }
  }

  private fun maybeArm() {
    val current = plan ?: return
    if (!foreground || current.slot == Slot.BUILTIN) return
    io.execute { watchdog?.arm(current) }
  }

  private fun installCrashRecorder() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
      recordCrash()
      previous?.uncaughtException(thread, error)
    }
  }

  private fun onRollback(event: RollbackEvent) {
    Log.w(TAG, "rolled back ${event.from.id}(${event.badBuildId}) -> ${event.to.id}: ${event.reason}")
    val current = manager ?: return
    watchdog?.disarm()
    // Same single ReactHost, reloaded: its delegate asks bundleFile() again and gets the fallback.
    plan = current.resolveForLaunch(promotePending = false)
    val host = reactHost?.get() ?: return
    main.post { runCatching { host.reload("hot-bundle rollback: ${event.reason}") }.onFailure { Log.w(TAG, "reload failed", it) } }
  }

  /**
   * Root-only drill trigger: `files/hot_inbox/{manifest.json,index.android.bundle}` (adb root shell can
   * write there, other apps cannot) is staged once and removed; the outcome lands in
   * `hot_inbox/last_result.json`. The staged build is tried on the next cold start.
   */
  private fun consumeInbox(context: Context) {
    val inbox = File(context.filesDir, INBOX)
    val envelope = File(inbox, HotBundleSlotManager.MANIFEST_FILE)
    val bundle = File(inbox, HotBundleManifest.BUNDLE_FILE)
    if (!envelope.isFile || !bundle.isFile) return
    val current = manager ?: return
    val result = try { bundle.inputStream().use { current.stage(envelope.readBytes(), it) } } catch (e: Exception) {
      StageResult.Rejected("IO_ERROR", e.message ?: "")
    }
    val json = when (result) {
      is StageResult.Staged -> JSONObject().put("result", "staged").put("slot", result.slot.id).put("buildId", result.manifest.buildId)
        .put("fsVerity", result.verityDigest != null)
      is StageResult.Rejected -> JSONObject().put("result", "rejected").put("code", result.code).put("detail", result.detail)
    }
    envelope.delete()
    bundle.delete()
    runCatching { AtomicFile(File(inbox, "last_result.json")).write(json.toString(2).toByteArray()) }
    Log.i(TAG, "inbox: $json")
  }
}

/**
 * fs-verity through FileIntegrityManager's `setupFsVerity(File)` / `getFsVerityDigest(File)`. They exist in
 * the platform since Android 15 but are not in the public SDK stubs (android-36/37 only expose
 * `isApkVeritySupported`), so they are looked up reflectively. When hidden-API policy, the filesystem or
 * the kernel refuses, the reason is logged once and launches fall back to the full SHA-256 check.
 */
private class AndroidFsVerity(context: Context) : FsVerity {
  private val manager: Any? = context.getSystemService(FileIntegrityManager::class.java)
  private val setup = lookup("setupFsVerity")
  private val digestOf = lookup("getFsVerityDigest")

  private fun lookup(name: String): java.lang.reflect.Method? = try {
    FileIntegrityManager::class.java.getMethod(name, File::class.java)
  } catch (e: Exception) {
    Log.i("HotBundle", "fs-verity API $name unavailable (${e.javaClass.simpleName}); bundles are re-hashed on launch")
    null
  }

  override fun enable(file: File): String? {
    val method = setup ?: return null
    return try {
      method.invoke(manager, file)
      digest(file)
    } catch (e: Exception) {
      val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
      Log.i("HotBundle", "fs-verity not enabled for ${file.name}: ${cause.javaClass.simpleName} ${cause.message}")
      null
    }
  }

  override fun digest(file: File): String? = try {
    (digestOf?.invoke(manager, file) as? ByteArray)?.let(::hex)
  } catch (_: Exception) { null }
}
