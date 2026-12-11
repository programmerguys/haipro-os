package org.agentos.agent.bridge.liveshell.control

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * [QuickPlatform] on real Android. The app is platform-signed (Home holds WRITE_SECURE_SETTINGS and
 * INTERNAL_SYSTEM_WINDOW), but this module asks for nothing privileged: a write the platform refuses answers
 * `needsUser` with the Settings screen that does it by hand, never a crash. Which writes the Pixel 9 build grants
 * directly (Wi-Fi / Bluetooth as a system app, airplane through `ConnectivityManager.setAirplaneMode`) is a device
 * round question; the fallbacks keep every switch usable until then.
 */
class AndroidQuickPlatform(context: Context) : QuickPlatform {
  private val context = context.applicationContext
  private val camera: CameraManager? = this.context.getSystemService(CameraManager::class.java)
  private val torchCamera: String? by lazy { findTorchCamera() }

  /** The torch has no getter: the callback ([QuickStateObserver]) keeps the last value, null until the first one. */
  @Volatile var torchOn: Boolean? = null
    internal set

  override fun readSwitch(key: QuickKey): Boolean = when (key) {
    QuickKey.WIFI -> wifi().isWifiEnabled
    QuickKey.BLUETOOTH -> { requireBluetoothConnect(); bluetooth().isEnabled }
    QuickKey.FLASHLIGHT -> { torchCamera ?: throw UnsupportedOperationException("noTorch"); torchOn ?: throw IllegalStateException("torchUnknown") }
    QuickKey.DND -> notifications().currentInterruptionFilter.let {
      it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }
    QuickKey.AIRPLANE -> Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
  }

  override fun writeSwitch(key: QuickKey, on: Boolean): WriteOutcome = when (key) {
    QuickKey.WIFI -> {
      @Suppress("DEPRECATION")
      if (wifi().setWifiEnabled(on)) WriteOutcome.Applied else WriteOutcome.NeedsUser(Settings.Panel.ACTION_WIFI, "platformRefused")
    }
    QuickKey.BLUETOOTH -> {
      if (!bluetoothConnectGranted()) {
        WriteOutcome.NeedsUser(Settings.ACTION_BLUETOOTH_SETTINGS, "BLUETOOTH_CONNECT")
      } else {
        @Suppress("DEPRECATION", "MissingPermission")
        val done = if (on) bluetooth().enable() else bluetooth().disable()
        if (done) WriteOutcome.Applied else WriteOutcome.NeedsUser(Settings.ACTION_BLUETOOTH_SETTINGS, "platformRefused")
      }
    }
    QuickKey.FLASHLIGHT -> {
      val id = torchCamera ?: return WriteOutcome.Unsupported("noTorch")
      val manager = camera ?: return WriteOutcome.Unsupported("noCamera")
      manager.setTorchMode(id, on)
      torchOn = on
      WriteOutcome.Applied
    }
    QuickKey.DND -> {
      val manager = notifications()
      if (!manager.isNotificationPolicyAccessGranted) {
        WriteOutcome.NeedsUser(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, "notificationPolicyAccess")
      } else {
        manager.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        WriteOutcome.Applied
      }
    }
    QuickKey.AIRPLANE -> setAirplaneMode(on)
  }

  override fun readBrightness(): Double =
    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255.0

  override fun readAutoBrightness(): Boolean =
    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC

  override fun writeBrightness(value: Double): WriteOutcome {
    if (!Settings.System.canWrite(context)) return WriteOutcome.NeedsUser(Settings.ACTION_MANAGE_WRITE_SETTINGS, "WRITE_SETTINGS")
    Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, Math.round(value * 255).toInt().coerceIn(1, 255))
    return WriteOutcome.Applied
  }

  override fun readVolume(stream: VolumeStream): Double {
    val audio = audio()
    val type = streamType(stream)
    val min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(type) else 0
    val max = audio.getStreamMaxVolume(type)
    if (max <= min) throw IllegalStateException("noRange")
    return (audio.getStreamVolume(type) - min).toDouble() / (max - min)
  }

  override fun writeVolume(stream: VolumeStream, value: Double): WriteOutcome {
    val audio = audio()
    val type = streamType(stream)
    val min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(type) else 0
    val max = audio.getStreamMaxVolume(type)
    // The ring stream throws SecurityException while Do Not Disturb holds it; the switchboard answers `denied`.
    audio.setStreamVolume(type, Math.round(min + value * (max - min)).toInt(), 0)
    return WriteOutcome.Applied
  }

  override fun readBattery(): Battery {
    val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
      ?: throw IllegalStateException("noBatteryBroadcast")
    val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    if (level < 0 || scale <= 0) throw IllegalStateException("noBatteryLevel")
    val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    return Battery(level.toDouble() / scale, charging)
  }

  /** `ConnectivityManager.setAirplaneMode` is a system API (NETWORK_AIRPLANE_MODE); refused → the Settings screen. */
  private fun setAirplaneMode(on: Boolean): WriteOutcome = try {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    ConnectivityManager::class.java.getMethod("setAirplaneMode", Boolean::class.javaPrimitiveType).invoke(manager, on)
    WriteOutcome.Applied
  } catch (refused: java.lang.reflect.InvocationTargetException) {
    WriteOutcome.NeedsUser(Settings.ACTION_AIRPLANE_MODE_SETTINGS, QuickSwitchboard.reasonOf(refused.targetException ?: refused))
  } catch (missing: ReflectiveOperationException) {
    WriteOutcome.NeedsUser(Settings.ACTION_AIRPLANE_MODE_SETTINGS, QuickSwitchboard.reasonOf(missing))
  }

  private fun findTorchCamera(): String? = try {
    val manager = camera ?: return null
    manager.cameraIdList.firstOrNull { id ->
      val traits = manager.getCameraCharacteristics(id)
      traits.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
        traits.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }
  } catch (_: RuntimeException) {
    null
  }

  internal fun torchCameraId(): String? = torchCamera

  private fun bluetoothConnectGranted(): Boolean = Build.VERSION.SDK_INT < 31 ||
    context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

  private fun requireBluetoothConnect() {
    if (!bluetoothConnectGranted()) throw SecurityException("BLUETOOTH_CONNECT")
  }

  private fun wifi(): WifiManager = context.getSystemService(WifiManager::class.java) ?: throw UnsupportedOperationException("noWifi")
  private fun bluetooth(): BluetoothAdapter =
    context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw UnsupportedOperationException("noBluetooth")
  private fun notifications(): NotificationManager = context.getSystemService(NotificationManager::class.java)
  private fun audio(): AudioManager = context.getSystemService(AudioManager::class.java)
  private fun streamType(stream: VolumeStream): Int = when (stream) {
    VolumeStream.MEDIA -> AudioManager.STREAM_MUSIC
    VolumeStream.RING -> AudioManager.STREAM_RING
  }
}

/**
 * Turns the platform's change signals into one debounced callback while React listens: the state broadcasts
 * (Wi-Fi, Bluetooth, airplane, ringer, volume, battery, Do Not Disturb), the brightness settings and the torch
 * callback. Main thread. [start] twice is a no-op; [stop] releases everything.
 */
class QuickStateObserver(context: Context, private val platform: AndroidQuickPlatform, private val onChange: () -> Unit) {
  private val context = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private val fire = Runnable { onChange() }
  private var receiver: BroadcastReceiver? = null
  private var settings: ContentObserver? = null
  private var torch: CameraManager.TorchCallback? = null

  fun start() {
    if (receiver != null) return
    val filter = IntentFilter().apply {
      addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
      addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
      addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
      addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
      addAction(VOLUME_CHANGED_ACTION)
      addAction(Intent.ACTION_BATTERY_CHANGED)
      addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
    }
    val broadcasts = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) = schedule()
    }
    ContextCompat.registerReceiver(context, broadcasts, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    receiver = broadcasts
    val observer = object : ContentObserver(main) {
      override fun onChange(selfChange: Boolean) = schedule()
    }
    runCatching {
      context.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, observer)
      context.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, observer)
      settings = observer
    }
    val id = platform.torchCameraId()
    val manager = context.getSystemService(CameraManager::class.java)
    if (id != null && manager != null) {
      val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
          if (cameraId == id) { platform.torchOn = enabled; schedule() }
        }
        override fun onTorchModeUnavailable(cameraId: String) {
          if (cameraId == id) { platform.torchOn = false; schedule() }
        }
      }
      runCatching { manager.registerTorchCallback(callback, main); torch = callback }
    }
  }

  /** Re-reads at [at] (a pending switch's deadline) even when no broadcast arrives. */
  fun recheckAt(at: Long, now: Long = System.currentTimeMillis()) {
    main.postDelayed({ onChange() }, (at - now).coerceAtLeast(0) + 50)
  }

  fun stop() {
    main.removeCallbacksAndMessages(null)
    receiver?.let { runCatching { context.unregisterReceiver(it) } }
    settings?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
    torch?.let { cb -> runCatching { context.getSystemService(CameraManager::class.java)?.unregisterTorchCallback(cb) } }
    receiver = null
    settings = null
    torch = null
  }

  private fun schedule() {
    main.removeCallbacks(fire)
    main.postDelayed(fire, DEBOUNCE_MS)
  }

  private companion object {
    /** AudioManager.VOLUME_CHANGED_ACTION is hidden; the broadcast itself is sticky-free and public in practice. */
    const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
    const val DEBOUNCE_MS = 120L
  }
}
