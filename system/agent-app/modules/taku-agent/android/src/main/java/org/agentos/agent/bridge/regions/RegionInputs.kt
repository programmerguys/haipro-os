package org.agentos.agent.bridge.regions

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.ContextCompat
import org.agentos.agent.bridge.liveshell.data.LiveData
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The signed config determines what the evaluator can see. It never receives an Android object. */
internal object RegionInputs {
  private val scheduler by lazy {
    ScheduledThreadPoolExecutor(1) { r -> Thread(r, "RegionFacts").apply { isDaemon = true } }
      .apply { removeOnCancelPolicy = true }
  }

  fun normalize(config: JSONObject) = RegionInputSpec.normalize(config)

  /** Worker-only. Can also be used by an authorized background job without mounting a view. */
  fun read(context: Context, config: JSONObject): JSONObject {
    return snapshot(context, config).data
  }

  internal fun snapshot(context: Context, config: JSONObject): RegionInputSpec.Facts {
    if (!RegionInputSpec.hasFacts(config)) return RegionInputSpec.empty()
    check(Looper.myLooper() !== Looper.getMainLooper()) { "REGION_WORKER_REQUIRED" }
    val topics = if (!config.has("topics")) null else runCatching {
      JSONObject(LiveData.get(context).snapshot()).getJSONObject("topics")
    }.getOrNull()
    val battery = if (!config.optBoolean("battery")) null else runCatching {
      val manager = context.getSystemService(BatteryManager::class.java) ?: return@runCatching null
      val percent = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
      if (percent in 0..100) JSONObject().put("percent", percent).put("charging", manager.isCharging) else null
    }.getOrNull()
    val outputs by lazy(LazyThreadSafetyMode.NONE) {
      context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        ?.map { it.type }?.toSet()
    }
    return RegionInputSpec.project(config, topics, battery, System.currentTimeMillis(), TimeZone.getDefault()) { name ->
      when (name) {
        "nextAlarm" -> context.getSystemService(AlarmManager::class.java)?.let {
          it.nextAlarmClock?.triggerTime ?: JSONObject.NULL
        }
        "storage" -> StatFs(Environment.getDataDirectory().absolutePath).let {
          RegionInputSpec.storage(it.availableBytes, it.freeBytes, it.totalBytes)
        }
        "memory" -> context.getSystemService(ActivityManager::class.java)?.let { manager ->
          val info = ActivityManager.MemoryInfo()
          manager.getMemoryInfo(info)
          RegionInputSpec.memory(info.availMem, info.totalMem, info.lowMemory)
        }
        "network" -> defaultNetwork(context)
        "dark" -> when (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) {
          Configuration.UI_MODE_NIGHT_YES -> true
          Configuration.UI_MODE_NIGHT_NO -> false
          else -> null
        }
        "powerSave" -> context.getSystemService(PowerManager::class.java)?.isPowerSaveMode
        "headphones", "bluetoothAudio" -> outputs?.let { RegionInputSpec.audioClass(it, name == "bluetoothAudio") }
        else -> null
      }
    }
  }

  // No SSID, addresses, network identifier, package names or active probes.
  private fun defaultNetwork(context: Context): JSONObject? {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) return null
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val network = manager.activeNetwork ?: return JSONObject().put("available", false).put("internet", false)
      .put("validated", false).put("metered", JSONObject.NULL)
    val caps = manager.getNetworkCapabilities(network) ?: return null
    return JSONObject().put("available", true)
      .put("internet", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
      .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
      .put("metered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
  }

  /**
   * start/stop are safe from main or the channel worker. Register first and take one initial
   * snapshot, closing the read-before-subscribe race. The callback must enqueue, never evaluate,
   * and the mount owner still checks generation/visibility on receipt.
   */
  fun watch(context: Context, config: JSONObject, authorized: () -> Boolean = { true }, changed: () -> Unit): () -> Unit {
    val watched = RegionInputSpec.watchConfig(config)
    if (!RegionInputSpec.hasFacts(watched)) return {}
    val observer = Observer(context.applicationContext, watched, authorized, changed)
    scheduler.execute { observer.start() }
    return observer::stop
  }

  private class Observer(
    private val app: Context,
    private val config: JSONObject,
    private val authorized: () -> Boolean,
    private val changed: () -> Unit,
  ) {
    private val closed = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val onTopic: (String) -> Unit = { enqueue() }
    private val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) = enqueue()
    }
    // Only accessed by the scheduler.
    private val unregister = mutableListOf<() -> Unit>()
    private var bus: LiveData? = null
    private var last: String? = null
    private var expiry: ScheduledFuture<*>? = null

    fun start() {
      if (closed.get()) return
      if (config.has("topics")) {
        bus = runCatching { LiveData.get(app) }.getOrNull()
        bus?.listen(onTopic)
      }
      val device = RegionInputSpec.deviceKeys(config)
      val filter = IntentFilter().apply {
        if (config.has("clock") || config.has("topics") || "timezone" in device || "nextAlarm" in device) {
          addAction(Intent.ACTION_TIME_CHANGED)
          addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        if (config.has("clock")) addAction(Intent.ACTION_DATE_CHANGED)
        if (config.optString("clock") == "minute") addAction(Intent.ACTION_TIME_TICK)
        if (config.optBoolean("battery")) addAction(Intent.ACTION_BATTERY_CHANGED)
        if ("nextAlarm" in device) addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        if ("dark" in device) addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        if ("powerSave" in device) addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
      }
      if (filter.countActions() > 0) runCatching {
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        unregister.add { app.unregisterReceiver(receiver) }
      }
      if ("network" in device && app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) ==
        PackageManager.PERMISSION_GRANTED) runCatching {
        val manager = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val callback = object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) = enqueue()
          override fun onLost(network: Network) = enqueue()
          override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = enqueue()
        }
        manager.registerDefaultNetworkCallback(callback)
        unregister.add { manager.unregisterNetworkCallback(callback) }
      }
      if ("headphones" in device || "bluetoothAudio" in device) runCatching {
        val manager = requireNotNull(app.getSystemService(AudioManager::class.java))
        val callback = object : AudioDeviceCallback() {
          override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = enqueue()
          override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = enqueue()
        }
        manager.registerAudioDeviceCallback(callback, null)
        unregister.add { manager.unregisterAudioDeviceCallback(callback) }
      }
      enqueue()
    }

    private fun enqueue() {
      if (closed.get() || !pending.compareAndSet(false, true)) return
      // One read per burst even when the producer is a main-thread broadcast receiver.
      scheduler.schedule({
        pending.set(false)
        if (!closed.get()) refresh()
      }, 48, TimeUnit.MILLISECONDS)
    }

    private fun refresh() {
      if (!authorized()) { stop(); return }
      val facts = snapshot(app, config)
      expiry?.cancel(false)
      expiry = facts.expiresAt?.let { until ->
        val delay = (until - System.currentTimeMillis()).coerceAtLeast(1L)
        scheduler.schedule({ enqueue() }, delay, TimeUnit.MILLISECONDS)
      }
      if (last == facts.fingerprint || closed.get()) return
      last = facts.fingerprint
      runCatching { changed() }
    }

    fun stop() {
      if (!closed.compareAndSet(false, true)) return
      scheduler.execute {
        expiry?.cancel(false)
        bus?.unlisten(onTopic)
        unregister.forEach { runCatching(it) }
        unregister.clear()
      }
    }
  }

  /**
   * Invoke once after a verified real gesture/explicit Agent action and a successful state commit.
   * Never call while evaluating a scene, attaching a window, previewing tests or recovering a slot.
   * Failures are receipts and must never cause a replay of the input.
   */
  fun perform(context: Context, config: JSONObject, id: String, owner: String = ""): JSONObject {
    val action = config.optJSONObject("actions")?.optJSONObject(id) ?: return JSONObject()
    val kind = action.optString("type")
    val receipt = JSONObject().put("id", id).put("type", kind).put("ok", false)
    fun error(code: String) = receipt.put("code", code)
    if (Looper.myLooper() === Looper.getMainLooper()) return error("REGION_WORKER_REQUIRED")
    return try {
      if (context.getSystemService(PowerManager::class.java)?.isInteractive != true ||
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) {
        return error("TARGET_NOT_VISIBLE")
      }
      when (kind) {
        "launch" -> {
          val key = action.getString("key")
          val result = context.contentResolver.call(Uri.parse("content://org.agentos.agent.home"),
            "launchVisible", JSONObject().put("key", key).toString(), null)?.getString("result")
            ?: return error("HOME_UNAVAILABLE")
          val response = JSONObject(result)
          if (!response.optBoolean("ok")) return error(response.optString("code", "LAUNCH_FAILED"))
          if (response.optJSONObject("result")?.optString("effect") != "launched") return error("LAUNCH_FAILED")
          receipt.put("ok", true).put("effect", "launched").put("key", key)
        }
        "publish" -> {
          if (owner.isBlank()) return error("INVALID_ACTION_OWNER")
          val bus = LiveData.get(context)
          RegionInputSpec.publish(owner, action, bus::set) { topic ->
            JSONObject(bus.snapshot()).getJSONObject("topics").optJSONObject(topic)
          }.put("id", id).put("type", kind)
        }
        else -> error("INVALID_ACTION_TYPE")
      }
    } catch (_: SecurityException) {
      error("PERMISSION_DENIED")
    } catch (_: Exception) {
      error("ACTION_FAILED")
    }
  }
}
