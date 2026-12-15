package org.agentos.agent.home.livehome

import org.agentos.agent.home.apps.LaunchableApp
import org.agentos.agent.home.apps.LauncherPresentation
import org.json.JSONArray
import org.json.JSONObject

/** One app as `HomeBridge.listApps()` hands it to JavaScript: a light record and a file URI, never pixels. */
data class LiveHomeApp(
  val packageName: String,
  val activityName: String,
  val label: String,
  /** `file://…/live_home_icons/<name>.png`, or null when the icon could not be drawn (JS shows a letter). */
  val iconUri: String?,
  val installTime: Long,
) {
  fun toJson(): JSONObject = JSONObject()
    .put("packageName", packageName).put("activityName", activityName).put("label", label)
    .put("iconUri", iconUri ?: JSONObject.NULL).put("installTime", installTime)
}

/**
 * The pure half of the Home bridge: which [AppCatalog][org.agentos.agent.home.apps.AppCatalog] entries
 * JavaScript sees and how a `(packageName, activityName?)` request maps back to one of them. The live
 * desktop lists exactly what the native desktop lists ([LauncherPresentation.listed]), so this package's
 * own activities never appear and can never be launched through the bridge, except Taku (the standalone Agent) and
 * Live Lab ([LauncherPresentation.ownListed]), which both desktops list. `openAgent()` is the dedicated way to Taku.
 */
object LiveHomeApps {
  /** The fully qualified activity class of a catalog key (`pkg/.Main` or `pkg/com.other.Main`). */
  fun activityName(key: String, packageName: String): String {
    val cls = key.substringAfter('/', "")
    return when {
      cls.isEmpty() -> ""
      cls.startsWith('.') -> packageName + cls
      else -> cls
    }
  }

  /** Apps the live desktop may show, in the catalog's (label-collated) order. */
  fun visible(apps: List<LaunchableApp>, homePackage: String): List<LaunchableApp> =
    apps.filter { activityName(it.key, it.packageName).let { cls -> cls.isNotEmpty() && LauncherPresentation.listed(it.packageName, homePackage, cls) } }

  fun project(
    apps: List<LaunchableApp>,
    homePackage: String,
    installTime: (String) -> Long,
    iconUri: (LaunchableApp) -> String?,
  ): List<LiveHomeApp> = visible(apps, homePackage).map {
    LiveHomeApp(it.packageName, activityName(it.key, it.packageName), it.label, iconUri(it), installTime(it.packageName))
  }

  /**
   * The listed activity a launch/info/uninstall request names: the exact activity when given, else the
   * package's first listed one. Null for anything not on the desktop (of this package only Taku and Live Lab are).
   */
  fun resolve(apps: List<LaunchableApp>, homePackage: String, packageName: String, activity: String? = null): LaunchableApp? {
    if (packageName.isBlank()) return null
    val candidates = visible(apps, homePackage).filter { it.packageName == packageName }
    if (activity.isNullOrBlank()) return candidates.firstOrNull()
    return candidates.firstOrNull { activityName(it.key, it.packageName) == activity }
  }

  /**
   * The cached icon's file name for a catalog key: `<package>@<activity>.png`, one file per activity.
   * `@` never occurs in a package name, so a package's files are exactly those starting `<package>@`.
   */
  fun iconFileName(key: String): String {
    val pkg = key.substringBefore('/')
    return safe(pkg) + "@" + safe(key.substringAfter('/', "")) + ".png"
  }

  /** Whether a cached icon file belongs to [packageName] (dropped when that package changes). */
  fun iconBelongsTo(fileName: String, packageName: String): Boolean = fileName.startsWith(safe(packageName) + "@")

  private fun safe(part: String) = part.replace(Regex("[^A-Za-z0-9._-]"), "_")

  fun toJson(apps: List<LiveHomeApp>): String = JSONArray().apply { apps.forEach { put(it.toJson()) } }.toString()
}
