package org.agentos.agent.bridge.hotbundle

import android.content.Context
import android.os.Build
import java.io.File

/**
 * Identity of the installed APK, written next to the hot slots. Hot slots are JS built against one APK;
 * after an upgrade (`adb install -r`, an OTA, a store update) a slot staged under the old APK would keep
 * overriding the new APK's own bundle (and may call native code that no longer exists). The slot manager
 * compares this on every state transaction and resets the slots to the APK bundle when it changed.
 *
 * `versionCode` alone misses a reinstall of the same version with new JS, so `lastUpdateTime` (moves on
 * every install/update, survives reboots) and the base APK's size are folded in. A spurious change can
 * only reset the slots to the APK bundle: the safe direction.
 */
object ApkFingerprint {
  fun of(versionCode: Long, lastUpdateTime: Long, baseApkSize: Long): String = "vc=$versionCode;lut=$lastUpdateTime;len=$baseApkSize"

  /** The running APK's fingerprint, or null when the package manager cannot say (check skipped). */
  fun current(context: Context): String? = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    @Suppress("DEPRECATION")
    val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    val size = info.applicationInfo?.sourceDir?.let { File(it).length() } ?: 0L
    of(versionCode, info.lastUpdateTime, size)
  } catch (_: Exception) {
    null
  }
}
