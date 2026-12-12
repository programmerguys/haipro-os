package org.agentos.agent.bridge.hotbundle

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.security.FileIntegrityManager
import android.util.Log
import android.view.Choreographer
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import com.facebook.react.ReactHost
import com.facebook.react.ReactInstanceEventListener
import com.facebook.react.bridge.ReactContext
import com.facebook.react.common.build.ReactBuildConfig
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** No raw diagnostics, paths or exception messages cross the provider boundary. */
internal fun readRuntimeEvidence(
  manager: HotBundleSlotManager?,
  plan: LaunchPlan?,
  delivered: LaunchPlan?,
  hasCoordinator: Boolean = false,
  hasTrigger: Boolean = false,
  watchingInbox: Boolean = false,
  unchanged: () -> Boolean,
): JSONObject {
  fun absent(state: String) = JSONObject().put("schema", HotBundleSlotManager.RUNTIME_SCHEMA)
    .put("state", state).put("enabled", JSONObject.NULL).put("autoCut", JSONObject.NULL)
    .put("autoCutReady", JSONObject.NULL)
    .put("trustedKeys", JSONObject.NULL).put("hostAbi", JSONObject.NULL).put("plan", JSONObject.NULL)
  if (manager == null) return absent("uninitialized")
  return try {
    val result = manager.runtimeEvidence(plan, delivered)
    result.put("autoCutReady", result.getBoolean("autoCut") && hasCoordinator && hasTrigger && watchingInbox)
    if (unchanged()) result else absent("unknown")
  } catch (_: Exception) { absent("unknown") }
}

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
  private const val INBOX_NOT_READY_RETRY_MS = 250L
  private const val INBOX_PARKED_RETRY_MS = 500L
  private const val INBOX_PARKED_MAX_MS = 5_000L
  private const val INBOX_REWATCH_MS = 1_000L
  private const val CRASH_EARLY_DELAY_MS = 1_500L
  /** How long a reload Task is watched for a fault; a slower reload is logged, not treated as failed. */
  private const val RELOAD_WATCH_MS = 60_000L

  private val trustStartup = DelegatedTrustStartup()
  @Volatile private var manager: HotBundleSlotManager? = null
  @Volatile private var plan: LaunchPlan? = null
  /** The plan React Native actually loaded (single-file seam or split loader); commits need it. */
  @Volatile private var delivered: LaunchPlan? = null
  /** Resumed Activities that really host React; the watchdog only runs while one is in front. */
  private val reactForeground = ReactForegroundTracker()
  /** Whether [HotBundleSplitLoader] owns the host's loader; split slots are unlaunchable otherwise. */
  @Volatile private var splitLoaderInstalled = false
  private var prewarmer: HotBundlePrewarmer? = null
  @Volatile private var coordinator: HotCutCoordinator? = null
  /** W2 PR-2: inbox pushes stage without a restart; the observer must stay strongly reachable. */
  @Volatile private var inboxObserver: FileObserver? = null
  @Volatile private var inboxWatchLost = false
  private var inboxDebouncer: HotInboxDebouncer? = null
  /** A push refused only because a TRIAL was running; retried when that TRIAL commits. */
  @Volatile private var inboxParked = false
  private var parkedDelay = INBOX_PARKED_RETRY_MS / 2
  @Volatile private var autoCut: HotCutAutoTrigger? = null
  @Volatile private var snapshot: HotCutStateSnapshot? = null
  /** Off-screen surface bookkeeping for cuts; the surface owner registers its surfaces here. */
  val surfaces = SurfaceLazyInvalidationRegistry()
  /** Set by the surface owner (Taku Home's card pool) to detach off-screen surfaces before a cut. */
  @Volatile var surfaceController: SurfaceController? = null
  /**
   * Surface owners rebuilt around every reload this runtime issues (hot cut, rollback, APK fallback)
   * instead of being restarted in place: the -1 page's broker (see [ReloadParticipant]).
   */
  private val reloadParticipants = ReloadParticipants { message, error -> Log.w(TAG, message, error) }
  private val minusOneReloads = object : ReloadParticipant {
    override fun beforeReload() = org.agentos.agent.bridge.surface.MinusOneReloads.beforeReload()
    override fun afterReload() = org.agentos.agent.bridge.surface.MinusOneReloads.afterReload()
  }
  /** Set by the five-shell pool (bridge/shells/FiveShells): hears each cut's phases. Null by default. */
  @Volatile var cutListener: HotCutListener? = null
  /** Posts `onHotCutQuiesce {token, deadline}` to the JS runtime that owns this emitter. */
  fun interface QuiesceEmitter {
    fun emit(token: Long, deadlineMs: Long)
  }

  /**
   * The current JS participant (set by the TakuAgentModule of the live runtime); null while none
   * listens. Owned by identity: during `host.reload()` the new runtime's module can subscribe before
   * the old module's `OnDestroy` runs, so a module only ever clears *its own* emitter
   * ([releaseQuiesceEmitter]), never a newer one.
   */
  val quiesceEmitter = AtomicReference<QuiesceEmitter?>(null)
  private val barrier = HotCutAnimationBarrier({ token, deadline -> quiesceEmitter.get()?.let { it.emit(token, deadline); true } ?: false })

  /** The JS runtime behind [emitter] subscribed: it is now the barrier's participant. */
  fun listenQuiesce(emitter: QuiesceEmitter) = quiesceEmitter.set(emitter)

  /** The runtime behind [emitter] is gone; clears the slot only if nobody newer took it meanwhile. */
  fun releaseQuiesceEmitter(emitter: QuiesceEmitter?): Boolean {
    if (emitter == null) return false
    busyEmitter.compareAndSet(emitter, null)
    return quiesceEmitter.compareAndSet(emitter, null)
  }
  private var watchdog: HotBundleWatchdog? = null
  /** Anti-brick escape hatch (volume up + down held 3 s, or the adb broadcast); see [escapeToGoldenShell]. */
  @Volatile private var escapeHatch: EscapeHatchController? = null
  @Volatile private var appContext: Context? = null
  /**
   * Host hook: told (with the trigger) after the escape hatch forced the golden shell, so a host can drop
   * its own React-driven state. The runtime itself already reloaded React onto the APK bundle and brought
   * this app's native Home to the front.
   */
  val escapeListeners = CopyOnWriteArrayList<(String) -> Unit>()
  private var reactHost: WeakReference<ReactHost>? = null
  private val main by lazy { Handler(Looper.getMainLooper()) }
  private val timers by lazy { Handler(HandlerThread("hot-bundle-watchdog").apply { start() }.looper) }
  /** Slow work: inbox staging (copy, patch, seal, warm) and hot cuts (which wait on the JS barrier). */
  private val io = Executors.newSingleThreadExecutor { Thread(it, "hot-bundle-io") }
  /** Short state transitions only (arm, disarm, commit): never queued behind [io]'s long jobs. */
  private val control = guarded("hot-bundle-control")
  private val reloadWatch = guarded("hot-bundle-reload-watch")
  private val armer = HotBundleArmer(control, { plan }, { reactForeground.foreground }, { watchdog?.arm(it) }, { watchdog?.disarm() })
  private val commitGate = HotBundleCommitGate(control, ::commitNow)
  // Home depends on the bridge. Register its process-wide shim without reversing that dependency.
  @Volatile var endVoiceArm: (() -> Unit)? = null
  private val settlement = CutSettlement { endVoiceArm?.invoke() }
  private val busyEmitter = AtomicReference<QuiesceEmitter?>(null)
  private var foregroundActivity: WeakReference<Activity>? = null

  fun moduleLaunch(): LaunchPlan? = delivered

  fun inputBusy(owner: QuiesceEmitter?, active: Boolean): Boolean {
    if (owner == null || owner !== quiesceEmitter.get()) return false
    if (active) busyEmitter.set(owner) else busyEmitter.compareAndSet(owner, null)
    return true
  }

  /** Called on the cut I/O executor. Never block the main or JS thread on an IME inspection. */
  private fun inputReady(): Boolean {
    val owner = quiesceEmitter.get() ?: return false
    if (owner === busyEmitter.get()) return false
    val checked = CountDownLatch(1)
    var clear = false
    if (!main.post {
        try {
          val focus = foregroundActivity?.get()?.currentFocus
          clear = when {
            focus == null -> true
            focus is EditText -> focus.text?.let {
              BaseInputConnection.getComposingSpanStart(it) < 0 && BaseInputConnection.getComposingSpanEnd(it) < 0
            } ?: false
            else -> !focus.onCheckIsTextEditor()
          }
        } catch (e: RuntimeException) { Log.w(TAG, "input inspection failed", e) }
        finally { checked.countDown() }
      }) return false
    return checked.await(100, TimeUnit.MILLISECONDS) && clear && owner === quiesceEmitter.get() && owner !== busyEmitter.get()
  }
  /** Escape, rollback and hot-cut plan changes run under this runtime's monitor (see [PlanTransitions]). */
  private val transitions = PlanTransitions(this)
  private val reloadGuard = HotBundleReloadGuard(::startReload, ::fallbackToBuiltin) { message, error -> Log.e(TAG, message, error) }

  /** A single-thread executor whose task failures are logged instead of killing the process. */
  private fun guarded(name: String): Executor {
    val thread = Executors.newSingleThreadExecutor { Thread(it, name) }
    return Executor { task -> thread.execute { runCatching { task.run() }.onFailure { Log.w(TAG, "$name task failed", it) } } }
  }

  @Synchronized
  fun install(application: Application) {
    // Live-OS seam (liveos/LiveOsHost.kt): idempotent, independent of hot bundles, never fails this install.
    try { org.agentos.agent.bridge.liveos.LiveOsHost.install(application) } catch (e: Throwable) {
      if (e is VirtualMachineError) throw e
      Log.w(TAG, "Live-OS off: ${e.message}")
    }
    // Before the hot-bundle manager: the hatch must work even when hot bundles are off or failed to start.
    installEscapeHatch(application)
    if (trustStartup.started) return
    // Opt-in only (files/five_shell_pool); off, nothing is created and no controller is set.
    try { org.agentos.agent.bridge.shells.FiveShells.install(application) } catch (e: Exception) { Log.w(TAG, "five shells off: ${e.message}") }
    // The -1 page's broker windows (SurfaceControlViewHost) are rebuilt around each reload, never restarted in place.
    reloadParticipants.add(minusOneReloads)
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
      override fun onActivityResumed(activity: Activity) {
        // Only a React host counts: a native page (setup, menu review) shows no JS frame to wait for.
        if (!reactForeground.onResumed(activity)) return
        foregroundActivity = WeakReference(activity)
        maybeArm()
        // A first-frame report JS sent before this Activity resumed is replayed after its first frame.
        Choreographer.getInstance().postFrameCallback { if (reactForeground.foreground) commitGate.onForeground(plan) }
      }
      override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
      override fun onActivityStarted(activity: Activity) {}
      override fun onActivityPaused(activity: Activity) = leftForeground(activity)
      override fun onActivityStopped(activity: Activity) = leftForeground(activity)
      override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
      override fun onActivityDestroyed(activity: Activity) = leftForeground(activity)
    })
    val anchors = ArrayList<TrustAnchors>()
    var delegated = false
    try {
      val trust = application.assets.open(TRUST_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
      val fixed = TrustAnchors.parse(trust)
      if (fixed.size > 0) anchors += fixed
      // DeviceSignerTrust.resolve requires an empty APK key list. System keys below
      // are independent and cannot replace the delegated key on a broker outage.
      delegated = fixed.size == 0 && JSONObject(trust).optJSONObject("deviceSigner") != null
    } catch (_: java.io.FileNotFoundException) {
    } catch (e: Exception) { Log.w(TAG, "APK trust ignored: ${e.message}") }
    for (path in SYSTEM_TRUST) {
      val file = File(path)
      if (!file.isFile) continue
      try { anchors += TrustAnchors.parse(file.readText()) } catch (e: Exception) { Log.w(TAG, "$path ignored: ${e.message}") }
    }
    trustStartup.start(
      fixed = TrustAnchors.merge(*anchors.toTypedArray()), delegated = delegated,
      disabled = { File(application.filesDir, "hot_slots/disabled").exists() },
      read = { DeviceSignerTrust.fromInstalledApk(application) },
      install = { installManager(application, it) },
    )
  }

  /** Freeze trust only when the one host actually needs JS. Home can construct a
   * ReactHost well before the broker starts, without asking it to load a bundle. */
  @Synchronized
  private fun planForLoad(useDeveloperSupport: Boolean): LaunchPlan? {
    trustStartup.beforeLoad(!useDeveloperSupport && !ReactBuildConfig.DEBUG &&
      manager == null && plan == null && delivered == null)
    if (useDeveloperSupport) return null
    return manager?.let { currentPlan(it) }
  }

  private fun installManager(application: Application, anchors: TrustAnchors) {
    val created = try { createManager(application, anchors) } catch (e: Exception) {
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
    if (created.enabled) {
      prewarmer = HotBundlePrewarmer(created, io, log = { Log.i(TAG, it) })
      snapshot = try { HotCutStateSnapshot(File(application.filesDir, "hot_cut/state.kv")) } catch (e: Exception) {
        Log.w(TAG, "hot-cut snapshot off: ${e.message}"); null
      }
      coordinator = HotCutCoordinator(created, barrier, surfaces, snapshot, object : SurfaceController {
        override fun detach(id: String) { surfaceController?.detach(id) }
      }, ::reloadForCut, log = { Log.i(TAG, it) }, listener = { cutListener }, foreground = { reactForeground.foreground },
        inputReady = ::inputReady, abandon = { endVoiceArm?.invoke() })
      val onIo = HotBundleScheduler { delay, task ->
        val runnable = Runnable { io.execute { runCatching { task.run() }.onFailure { Log.w(TAG, "hot-bundle io task failed", it) } } }
        timers.postDelayed(runnable, delay)
        Cancellable { timers.removeCallbacks(runnable) }
      }
      val cutter = coordinator!!
      autoCut = HotCutAutoTrigger(onIo, allowed = { created.autoCutAllowed }, cut = { cutter.hotCut() }, log = { Log.i(TAG, it) })
      watchInbox(application, onIo)
    }
    if (created.enabled) io.execute { drainInbox(application) }
  }

  private fun createManager(context: Context, anchors: TrustAnchors): HotBundleSlotManager {
    // No trust = feature off: skip even the reflective API lookup.
    val verity: FsVerity = if (anchors.size > 0 && Build.VERSION.SDK_INT >= 35) AndroidFsVerity(context) else FsVerity.Unsupported
    return HotBundleSlotManager(
      root = File(context.filesDir, "hot_slots"),
      verifier = HotBundleVerifier(anchors),
      fsVerity = verity,
      log = { Log.i(TAG, it) },
      splitSupported = { splitLoaderInstalled },
      // APK upgraded / reinstalled since the slots were written: they are reset to the APK bundle.
      apkFingerprint = ApkFingerprint.current(context),
    )
  }

  // ------------------------------------------------------------------------------- escape hatch

  private fun installEscapeHatch(application: Application) {
    if (escapeHatch != null) return
    appContext = application.applicationContext
    val onTimers = HotBundleScheduler { delay, task ->
      val runnable = Runnable { runCatching { task.run() }.onFailure { Log.w(TAG, "escape-hatch task failed", it) } }
      timers.postDelayed(runnable, delay)
      Cancellable { timers.removeCallbacks(runnable) }
    }
    val hatch = EscapeHatchController(onTimers, onEscape = { trigger -> control.execute { escapeToGoldenShell(trigger) } })
    escapeHatch = hatch
    application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
      override fun onActivityResumed(activity: Activity) {
        try { EscapeKeyWindowCallback.attach(activity, hatch) } catch (e: Exception) { Log.w(TAG, "escape keys off for ${activity.javaClass.simpleName}: ${e.message}") }
      }
      override fun onActivityPaused(activity: Activity) = hatch.reset()
      override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
      override fun onActivityStarted(activity: Activity) {}
      override fun onActivityStopped(activity: Activity) {}
      override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
      override fun onActivityDestroyed(activity: Activity) {}
    })
    Log.i(TAG, "escape hatch on (volume up + down ${EscapeHatchController.HOLD_MS} ms, ${EscapeHatchController.ACTION_ESCAPE_TO_GOLDEN_SHELL})")
  }

  /**
   * [EscapeHatchReceiver]: the process may have been started just for this broadcast. [done] (the
   * receiver's `PendingResult.finish`) runs only after the control thread persisted the outcome, so a
   * process started for the broadcast is not reclaimed before the golden lock is on disk.
   */
  fun onEscapeBroadcast(context: Context, action: String?, done: () -> Unit = {}) {
    if (appContext == null) appContext = context.applicationContext
    val task: ((String) -> Unit)? = when (action) {
      EscapeHatchController.ACTION_ESCAPE_TO_GOLDEN_SHELL -> ::escapeToGoldenShell
      EscapeHatchController.ACTION_UNLOCK_GOLDEN_SHELL -> ::unlockGoldenShell
      else -> null
    }
    if (task == null) {
      Log.w(TAG, "escape receiver ignored action $action")
      done()
      return
    }
    control.execute { try { task(EscapeHatchController.TRIGGER_BROADCAST) } finally { done() } }
  }

  /**
   * Control thread: golden lock + slots cleared (persisted first, so a crash right after still launches the
   * APK bundle), React reloaded onto the APK bundle if it ran a slot, host listeners told, native Home shown.
   */
  private fun escapeToGoldenShell(trigger: String) {
    sealForRescue()
    val current = manager
    // The lock and the read of the running plan are one step against a hot cut or rollback adopting a
    // slot: one that adopted before is seen here and reloaded away; one after is refused by the lock.
    val (running, event) = transitions.atomically {
      val persisted = current?.let {
        try { it.escapeToGolden(trigger) } catch (e: Exception) { Log.e(TAG, "escape hatch could not persist the golden lock", e); null }
      }
      plan to persisted
    }
    Log.w(TAG, "escape hatch ($trigger): golden shell ${when { current == null -> "n/a (hot bundles off)"; event != null -> "locked"; else -> "lock NOT persisted" }}; was ${running?.slot?.id ?: "-"}(${running?.buildId})")
    if (running != null && running.slot != Slot.BUILTIN) {
      if (event != null) {
        onRollback(event)
      } else if (fallbackToBuiltin()) {
        // No lock on disk: resolving again would hand back the same slot, so the APK bundle is forced in memory.
        reloadGuard.reload("hot-bundle escape ($trigger): lock not persisted")
      }
    }
    for (listener in escapeListeners) runCatching { listener(trigger) }.onFailure { Log.w(TAG, "escape listener failed", it) }
    appContext?.let { context ->
      main.post {
        try {
          val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          if (home.resolveActivity(context.packageManager) != null) context.startActivity(home)
        } catch (e: Exception) { Log.w(TAG, "escape hatch: native Home not started: ${e.message}") }
      }
    }
  }

  @Synchronized
  private fun sealForRescue() = trustStartup.beforeLoad(mayRetry = false)

  private fun unlockGoldenShell(trigger: String) {
    sealForRescue()
    val unlocked = try { manager?.clearGoldenLock(trigger) } catch (e: Exception) { Log.w(TAG, "golden unlock failed", e); null }
    Log.i(TAG, "golden shell unlock ($trigger): ${unlocked ?: "hot bundles off"}")
  }

  private fun leftForeground(activity: Activity) {
    if (foregroundActivity?.get() === activity) foregroundActivity = null
    if (reactForeground.onLeft(activity)) armer.background()
  }

  /** [HotBundlePackage]'s `getJSBundleFile`: a slot file path, or null for the APK bundle. */
  fun bundleFile(useDeveloperSupport: Boolean): String? {
    val resolved = planForLoad(useDeveloperSupport) ?: return null
    delivered = resolved.takeIf { it.bundlePath != null || it.slot == Slot.BUILTIN }
    return resolved.bundlePath
  }

  private fun currentPlan(current: HotBundleSlotManager): LaunchPlan {
    val resolved = synchronized(this) {
      plan ?: try { current.resolveForLaunch() } catch (e: Throwable) {
        // resolveForLaunch already degrades internally; this is the last line before a start-up crash loop.
        Log.e(TAG, "launch resolution failed; using the APK bundle", e)
        LaunchPlan.builtin(System.currentTimeMillis(), "resolve-error")
      }.also { plan = it }
    }
    Log.i(TAG, "JS from ${resolved.slot.id} build=${resolved.buildId} trial=${resolved.trial} layout=${if (resolved.split) "split" else "single"} (${resolved.reason})")
    maybeArm()
    return resolved
  }

  fun onReactHost(context: Context, host: ReactHost) {
    reactHost = WeakReference(host)
    // A pending delegated signer has no manager yet. Let this same loader ask for its
    // plan at loadScript time. Debug builds and ordinary no-trust builds keep Expo's loader.
    if (!trustStartup.loaderEligible(ReactBuildConfig.DEBUG) { manager?.enabled == true }) return
    val loader = HotBundleSplitLoader(context.assets, { planForLoad(false) }, { delivered = it }, mark = { coordinator?.mark(it) })
    splitLoaderInstalled = HotBundleSplitLoader.install(host, loader) { Log.w(TAG, it) }
    // Hot-cut timeline marks inside ReactHost.reload: the old context is about to be destroyed, and the
    // new bundle has been evaluated (a JS-queue task queued after the bundle scripts runs after them).
    try {
      host.addBeforeDestroyListener { coordinator?.mark(HotCutTimeline.DESTROY) }
      host.addReactInstanceEventListener(object : ReactInstanceEventListener {
        override fun onReactContextInitialized(context: ReactContext) {
          if (coordinator?.timeline != null) context.runOnJSQueueThread { coordinator?.mark(HotCutTimeline.EVALUATED) }
        }
      })
    } catch (e: Exception) { Log.w(TAG, "hot-cut phase marks off: ${e.message}") }
    Log.i(TAG, "split loader ${if (splitLoaderInstalled) "installed" else "unavailable; split slots disabled"}")
  }

  /**
   * Called from JS (synchronously, on the JS thread) once its first frame committed (see
   * src/native/hotBundle.ts). Only admits the report (see [HotBundleCommitGate]); the state fsync runs on
   * the control thread so it never delays the frames right after the first one.
   */
  fun commitReady(moduleLaunch: LaunchPlan? = delivered): String {
    if (manager == null || watchdog == null) return JSONObject().put("result", "off").toString()
    val current = plan
    if (current != null && !current.sameLaunch(moduleLaunch)) return JSONObject().put("result", "undelivered").toString()
    val result = commitGate.request(current, delivered, reactForeground.foreground)
    if (current != null && !current.trial && current.sameLaunch(delivered)) settlement.finish(current, null)
    when (result) {
      HotBundleCommitGate.WITHHELD -> Log.w(TAG, "drill withhold-commit: ignoring the first-frame commit of ${current?.buildId}")
      HotBundleCommitGate.DEFERRED -> Log.i(TAG, "first frame of ${current?.buildId} reported before a React Activity resumed; held")
      HotBundleCommitGate.UNDELIVERED -> Log.w(TAG, "first frame reported for ${current?.buildId}, which React Native did not load")
    }
    return JSONObject().put("result", result).put("buildId", current?.buildId ?: JSONObject.NULL)
      .put("launchAt", current?.launchAt ?: JSONObject.NULL).put("nativeSettlement", true).toString()
  }

  /** Control thread: settles the TRIAL of [current] unless a newer launch replaced it meanwhile. */
  private fun commitNow(current: LaunchPlan) {
    val dog = watchdog ?: return
    if (current !== plan || !current.sameLaunch(delivered)) return
    val result = dog.commitReady(current)
    Log.i(TAG, "first-frame commit of ${current.buildId}: $result")
    if (current !== plan || result !is CommitResult.Committed) return
    settlement.finish(current, result)
    // A push that arrived during this TRIAL was parked in the inbox: stage it now.
    coordinator?.let { cut ->
      val timeline = cut.timeline
      if (timeline != null && timeline.buildId == current.buildId && current === plan) {
        cut.onCommitReady()
        main.post { Choreographer.getInstance().postFrameCallback {
          if (current === plan && cut.timeline === timeline) cut.onFirstFrame()
        } }
      }
    }
    if (inboxParked) inboxDebouncer?.retry(0)
    if (current.drill == "crash-early") {
      main.postDelayed({ throw IllegalStateException("hot-bundle drill crash-early (${current.buildId})") }, CRASH_EARLY_DELAY_MS)
    }
  }

  fun runtimeEvidence(): JSONObject {
    val current = manager
    val selected = plan
    val handedOff = delivered
    val watcher = inboxObserver
    val lost = inboxWatchLost
    return readRuntimeEvidence(current, selected, handedOff, coordinator != null, autoCut != null, watcher != null && !lost) {
      current === manager && selected === plan && handedOff === delivered && watcher === inboxObserver && lost == inboxWatchLost
    }
  }

  fun statusJson(): String = manager?.statusJson(plan)?.apply {
    put("splitLoader", splitLoaderInstalled)
    put("inboxWatcher", inboxObserver != null)
    manager?.let { put("autoCut", it.autoCutAllowed) }
    autoCut?.let { a -> put("autoCutAttempts", a.attempts); a.lastOutcome?.let { put("autoCutLast", it.toString()) } }
    prewarmer?.lastReport?.let { r ->
      put("prewarm", JSONObject().put("stageMs", r.stageMs).put("warmMs", r.warmMs).put("warmedBytes", r.warmedBytes)
        .put("result", if (r.result is StageResult.Staged) "staged" else (r.result as StageResult.Rejected).code))
    }
    coordinator?.timeline?.let { put("hotCut", it.toJson()) }
    org.agentos.agent.bridge.shells.FiveShells.pool?.let { put("fiveShells", it.statusJson()) }
  }?.toString() ?: JSONObject().put("enabled", false).apply {
    org.agentos.agent.bridge.shells.FiveShells.pool?.let { put("fiveShells", it.statusJson()) }
  }.toString()

  // ---------------------------------------------------------------------------------- L2 hot cut (M1.3)

  /**
   * Runs one hot cut on the io thread (the barrier waits for JS, so it must never block the JS thread).
   * The outcome is logged and lands in [statusJson]; returns immediately.
   */
  fun requestHotCut(): String {
    val cut = coordinator ?: return JSONObject().put("result", "off").toString()
    io.execute {
      // hotCut() aborts its own surface cut on a throw; the runtime only records the outcome.
      val outcome = try { cut.hotCut() } catch (e: Exception) { HotCutCoordinator.Outcome.Skipped("error: ${e.message}") }
      Log.i(TAG, "hot-cut outcome: $outcome")
    }
    return JSONObject().put("result", "scheduled").toString()
  }

  /** JS answer to `onHotCutQuiesce` (src/native/hotCut.ts). */
  fun hotCutQuiesced(token: Long, cancelled: Int, frames: Int, busy: Boolean): Boolean = barrier.onQuiesced(token, cancelled, frames, busy)

  /** True when hot bundles are on in this process (a trusted key, not disabled); no disk access. */
  fun hotCutEnabled(): Boolean = coordinator != null

  /** Fine-grained snapshot store; null (and every call a no-op) while hot bundles are off. */
  fun snapshotStore(): HotCutStateSnapshot? = snapshot

  private fun reloadForCut(next: LaunchPlan) {
    val current = manager ?: return
    val adopted = transitions.adoptCut(current, next) {
      plan = next
      settlement.expect(next)
      delivered = null
      commitGate.reset()
    }
    // The coordinator drops the cut's bookkeeping on this throw; the escape / rollback that won owns the reload.
    if (!adopted) throw IllegalStateException("hot cut superseded: ${next.buildId} is no longer the launch (escape or rollback)")
    watchdog?.disarm()
    maybeArm()
    reloadGuard.reload("hot-bundle hot cut: ${next.buildId}")
  }

  /**
   * One `ReactHost.reload` on the main thread, watched off it: `TaskInterface` has no completion
   * callback, so a dedicated thread waits for it and reports a fault ([HotBundleReloadGuard] falls back).
   * A cancelled Task was superseded by a newer reload and is not a failure.
   */
  private fun startReload(reason: String, done: (Throwable?) -> Unit) {
    val host = reactHost?.get() ?: return done(null)
    main.post {
      // Same main-thread turn as the reload call: nothing can restart these surfaces in between.
      reloadParticipants.beforeReload()
      val task = try { host.reload(reason) } catch (e: Exception) {
        reloadParticipants.afterReload()
        return@post done(e)
      }
      reloadWatch.execute {
        val finished = try { task.waitForCompletion(RELOAD_WATCH_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { false }
        // Posted before done(): a fallback reload issued by done() runs its beforeReload after this.
        main.post { reloadParticipants.afterReload() }
        when {
          !finished -> { Log.w(TAG, "reload still running after ${RELOAD_WATCH_MS} ms ($reason)"); done(null) }
          task.isFaulted() -> done(task.getError() ?: IllegalStateException("reload faulted"))
          else -> done(null)
        }
      }
    }
  }

  /** In-process fallback to the APK bundle after a failed reload; false when that was already the plan. */
  private fun fallbackToBuiltin(): Boolean {
    synchronized(this) {
      if (plan?.slot == Slot.BUILTIN) return false
      plan = LaunchPlan.builtin(System.currentTimeMillis(), "reload-failed").also(settlement::expect)
      delivered = null
      commitGate.reset()
    }
    watchdog?.disarm()
    // A hot cut whose reload faulted never reaches its first frame: drop its timeline and surface cut
    // (surfaces woken meanwhile ran on the failed bundle and are recreated on their next wake).
    coordinator?.onRolledBack()
    return true
  }

  /** Records an instance exception before the host rethrows it (see [HotBundlePackage]). */
  fun recordCrash() {
    val current = plan ?: return
    if (current.slot == Slot.BUILTIN) return
    runCatching { manager?.recordCrash() }
  }

  private fun maybeArm() = armer.request()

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
    coordinator?.onRolledBack()
    // Same single ReactHost, reloaded: its delegate asks bundleFile() again and gets the fallback.
    // Nothing is delivered until the reload's loader reports it: a commit for the rolled-back build
    // arriving meanwhile must not settle the fallback.
    transitions.atomically {
      delivered = null
      plan = current.resolveForLaunch(promotePending = false).also(settlement::expect)
      commitGate.reset()
    }
    maybeArm()
    reloadGuard.reload("hot-bundle rollback: ${event.reason}")
  }

  /**
   * Watches `files/hot_inbox` (W2 PR-2): a settled push is staged right away on the io thread instead of
   * at the next cold start. Created by the app so it owns the directory; a linked inbox is never watched.
   */
  @Suppress("DEPRECATION")
  private fun watchInbox(context: Context, scheduler: HotBundleScheduler) {
    val inbox = File(context.filesDir, INBOX)
    if (java.nio.file.Files.isSymbolicLink(inbox.toPath())) {
      Log.w(TAG, "inbox is a symbolic link; not watched")
      return
    }
    if (!inbox.isDirectory && !inbox.mkdirs()) {
      Log.w(TAG, "inbox cannot be created; not watched")
      return
    }
    val debouncer = HotInboxDebouncer(inbox, scheduler, onSettled = { drainInbox(context) }, log = { Log.w(TAG, it) })
    inboxDebouncer = debouncer
    val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.ATTRIB or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    val observer = object : FileObserver(inbox.path, mask) {
      override fun onEvent(event: Int, path: String?) {
        if (event and (DELETE_SELF or MOVE_SELF) != 0) {
          if (inboxObserver === this) inboxWatchLost = true
          // The inbox went away (rm -rf by root): watch the recreated one shortly.
          main.postDelayed({ synchronized(this@HotBundleRuntime) { stopWatching(); watchInbox(context, scheduler) } }, INBOX_REWATCH_MS)
          return
        }
        debouncer.onEvent(path)
      }
    }
    observer.startWatching()
    inboxObserver = observer
    inboxWatchLost = false
    Log.i(TAG, "inbox watcher on")
  }

  /** Runs on the io thread: stages the inbox and decides what happens next. */
  private fun drainInbox(context: Context) {
    val outcome = try { consumeInbox(context) } catch (e: Throwable) {
      Log.w(TAG, "inbox ignored: ${e.javaClass.simpleName} ${e.message}")
      InboxOutcome.NOT_READY
    }
    inboxParked = outcome == InboxOutcome.PARKED
    // A TRIAL with nobody looking (no armed watchdog) can last until the next launch: back off to 5 s.
    parkedDelay = if (outcome == InboxOutcome.PARKED) minOf(parkedDelay * 2, INBOX_PARKED_MAX_MS) else INBOX_PARKED_RETRY_MS / 2
    when (outcome) {
      InboxOutcome.STAGED -> autoCut?.poke()
      InboxOutcome.NOT_READY -> inboxDebouncer?.retry(INBOX_NOT_READY_RETRY_MS)
      InboxOutcome.PARKED -> inboxDebouncer?.retry(parkedDelay)
      InboxOutcome.EMPTY, InboxOutcome.REJECTED -> Unit
    }
  }

  private enum class InboxOutcome { EMPTY, NOT_READY, PARKED, STAGED, REJECTED }

  /**
   * Root-only drill and delivery trigger: `files/hot_inbox/manifest.json` plus either `index.android.bundle`
   * (manifest v1) or the split layers / overlay / `*.hpd1` patches (manifest v2 / v3) — adb root shell can
   * write there, other apps cannot — is staged once (through [HotBundlePrewarmer]: rebuild, verify, seal,
   * page-cache warm) and removed; the outcome lands in `hot_inbox/last_result.json`. Runs at process start
   * and whenever the inbox watcher sees a push settle. A push this process cannot read yet (root has not
   * `chown`ed / `restorecon`ed it) and a push refused only because a TRIAL is running stay in the inbox.
   * The staged build is tried on the next cold start, right away by `TakuAgent.hotBundleHotCut()`, or by the
   * auto hot cut when `hot_slots/auto_cut` allows it.
   */
  private fun consumeInbox(context: Context): InboxOutcome {
    val inbox = File(context.filesDir, INBOX)
    // Never follow a link out of the inbox (nor delete through one): its content must be what root wrote.
    if (java.nio.file.Files.isSymbolicLink(inbox.toPath())) {
      Log.w(TAG, "inbox is a symbolic link; ignored")
      return InboxOutcome.EMPTY
    }
    val envelope = File(inbox, HotBundleSlotManager.MANIFEST_FILE)
    val bundle = File(inbox, HotBundleManifest.BUNDLE_FILE)
    val layerFiles = HotBundleManifest.OVERLAY_FILES.map { File(inbox, it) } +
      HotBundleManifest.SPLIT_FILES.map { File(inbox, it + HotBundleManifest.PATCH_SUFFIX) }
    val split = !bundle.isFile && layerFiles.any { it.isFile }
    if (!envelope.isFile || (!bundle.isFile && !split)) return InboxOutcome.EMPTY
    if (!HotInboxDebouncer.readable(listOf(envelope, bundle) + layerFiles)) {
      Log.i(TAG, "inbox not readable yet (owner/label still root's); waiting")
      return InboxOutcome.NOT_READY
    }
    val warm = prewarmer ?: return InboxOutcome.EMPTY
    var manifestSha256: String? = null
    val report = warm.runNow {
      try {
        // Bounded, link-refusing read: an oversized or linked manifest is a rejection, never an OOM.
        val envelopeBytes = BoundedFiles.readManifest(envelope)
        // A rejected manifest may have no usable buildId. Bind the verdict to the bytes we actually staged.
        manifestSha256 = sha256Hex(envelopeBytes)
        if (split) manager!!.stageSplit(envelopeBytes, inbox) else {
          BoundedFiles.rejectSymlink(bundle)
          bundle.inputStream().use { manager!!.stage(envelopeBytes, it) }
        }
      } catch (e: HotBundleRejected) {
        StageResult.Rejected(e.code, e.message ?: e.code)
      }
    }
    val result = report.result
    if (result is StageResult.Rejected && result.code == "TRIAL_IN_PROGRESS") {
      Log.i(TAG, "inbox parked until the running TRIAL settles")
      return InboxOutcome.PARKED
    }
    val json = when (result) {
      is StageResult.Staged -> JSONObject().put("result", "staged").put("slot", result.slot.id).put("buildId", result.manifest.buildId)
        .put("fsVerity", result.verityDigest != null).put("layout", result.manifest.layout)
        .put("stageMs", report.stageMs).put("warmMs", report.warmMs).put("warmedBytes", report.warmedBytes)
        .apply { result.manifest.baseBuildId?.let { put("baseBuildId", it) } }
      is StageResult.Rejected -> JSONObject().put("result", "rejected").put("code", result.code).put("detail", result.detail)
    }
    manifestSha256?.let { json.put("manifestSha256", it) }
    envelope.delete()
    bundle.delete()
    layerFiles.forEach { it.delete() }
    runCatching { AtomicFile(File(inbox, "last_result.json")).write(json.toString(2).toByteArray()) }
    Log.i(TAG, "inbox: $json")
    return if (result is StageResult.Staged) InboxOutcome.STAGED else InboxOutcome.REJECTED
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
