package org.agentos.agent.home.assistant

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageItemInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.icu.text.Transliterator
import android.os.Build
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.LaunchableApp
import java.text.Normalizer
import java.util.Locale

/** Opens an installed app by the name a person says. [AppCatalog] decides what is launchable. */
internal object TakuLiveApps {
  private const val TAG = "TakuLiveApps"
  private const val LISTED = 5

  /** [names] are labels in any language and script; the package name is matched separately. */
  class Named(val key: String, val pkg: String, val label: String, val names: Collection<String>)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var installed: List<Named> = emptyList()
  private var watching = false

  /**
   * Reads the names of the installed apps and keeps them current. That opens every package, which is
   * too slow for the main thread, so call this when a session starts: until the names are there,
   * [open] can only ask the model to try again.
   */
  fun prepare(context: Context) {
    check(Looper.myLooper() == Looper.getMainLooper())
    if (watching) return
    watching = true
    val app = context.applicationContext
    scope.launch { AppCatalog.get(app).apps.collect { installed = named(app, it) } }
  }

  /** Main thread. Null once the launch was handed to Android, else a short reason for the model. */
  fun open(context: Context, name: String): String? {
    prepare(context)
    val apps = installed
    if (apps.isEmpty()) return "The app list is still loading. Try again in a moment."
    val found = match(name, apps)
    val app = found.singleOrNull() ?: return unclear(name, found)
    return when {
      ScreenAccess.protectedWindow(app.pkg) ->
        "${app.label} is a protected screen that this session may not show. Ask the user to open it."
      // Android answers with its own dialog, which is a protected window and ends the session.
      suspended(context, app.pkg) -> "${app.label} is paused on this phone. Ask the user to unpause it."
      !AppCatalog.get(context).launch(app.key) -> "Android could not open ${app.label}."
      else -> null
    }
  }

  /** Whether there is one app that is called exactly this. False while nobody knows yet. */
  fun isName(name: String): Boolean = installed.filter { app -> app.names.any { words(it).joinToString("") == words(name).joinToString("") } }.distinctBy { it.pkg }.size == 1

  /** Every name of every app. */
  fun names(): List<String> = installed.flatMap { it.names }

  private val reader by lazy(::pinyin)

  /** How a Chinese character is read, or itself when this phone cannot tell. */
  fun syllable(char: Char): String =
    if (Build.VERSION.SDK_INT < 29) char.toString() else reader?.transliterate(char.toString()) ?: char.toString()

  private fun unclear(name: String, found: List<Named>): String {
    val asked = name.trim().take(40)
    if (found.isEmpty()) return "No installed app is called \"$asked\". Try its other Chinese or English name."
    val some = found.take(LISTED).joinToString { "${it.label} (${it.pkg})" }
    val more = if (found.size > LISTED) " and ${found.size - LISTED} more" else ""
    return "Several apps fit \"$asked\": $some$more. Ask which one, or open it by the name in brackets."
  }

  /**
   * The apps that fit [query] best, so one result is an answer and several are a question. A whole
   * name beats its beginning, which beats any other part. Last come queries such as "Google Maps"
   * for an app labelled Maps whose package names the maker.
   */
  fun match(query: String, apps: List<Named>): List<Named> {
    val said = words(query)
    // "应用宝" and "App Store" are names, so filler is dropped only when the full phrase fits nothing.
    for (words in listOf(said, withoutFiller(said)).distinct()) {
      val wanted = words.joinToString("")
      if (wanted.isEmpty()) continue
      val ranked = apps.mapNotNull { app -> rank(wanted, words, app)?.let { app to it } }
      val best = ranked.minOfOrNull { it.second } ?: continue
      // One app may have two icons with the same name.
      return ranked.filter { it.second == best }.map { it.first }.distinctBy { it.pkg to it.label }
    }
    return emptyList()
  }

  private fun rank(wanted: String, words: List<String>, app: Named): Int? {
    val names = app.names.map { words(it).joinToString("") }
    val parts = words(app.pkg)
    return when {
      wanted == parts.joinToString("") || wanted in names -> 0
      names.any { it.startsWith(wanted) } -> 1
      // Package parts are compared one by one: "com.microsoft" must not contain "mm".
      names.any { wanted in it } || parts.any { wanted in it } -> 2
      describes(words - FILLER, app.names.flatMap(::words) + parts) -> 3
      else -> null
    }
  }

  private fun describes(words: List<String>, own: List<String>) = words.size > 1 && own.containsAll(words)

  private val FILLER = setOf("the", "app", "apps", "application", "应用", "应用程序", "软件")
  // Chinese is written without spaces: "微信应用", "小红书app". "WhatsApp" must stay whole.
  private val FILLER_ENDING = Regex("(?<=\\p{IsHan})(应用程序|应用|软件|app)$")

  private fun withoutFiller(words: List<String>): List<String> =
    (words - FILLER).map { it.replace(FILLER_ENDING, "") }

  private val MARKS = Regex("\\p{M}+")
  private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

  /** Width, case, accents and punctuation vary in speech and in labels, so none of them count. */
  private fun words(text: String): List<String> =
    Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "").lowercase(Locale.ROOT)
      .split(SEPARATORS).filter { it.isNotEmpty() }

  private fun named(context: Context, listed: List<LaunchableApp>): List<Named> {
    val pinyin = pinyin()
    return listed.map { app ->
      val labels = setOf(app.label) + labels(context, app)
      Named(app.key, app.packageName, app.label, labels + labels.mapNotNull { spell(pinyin, it) })
    }
  }

  /** The phone may run in English while the user says the Chinese name, or the reverse. */
  private fun labels(context: Context, app: LaunchableApp): List<String> = try {
    val component = checkNotNull(ComponentName.unflattenFromString(app.key))
    val activity = context.packageManager.getActivityInfo(component, 0)
    val label = label(activity) ?: label(activity.applicationInfo)
    if (label == null) emptyList() else {
      val resources = context.createPackageContext(app.packageName, 0)
      listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH).map { locale ->
        resources.createConfigurationContext(Configuration().apply { setLocale(locale) }).getString(label)
      }
    }
  } catch (_: PackageManager.NameNotFoundException) {
    emptyList()
  } catch (e: RuntimeException) {
    Log.w(TAG, "no other label for ${app.packageName}", e)
    emptyList()
  }

  private fun label(item: PackageItemInfo): Int? = item.labelRes.takeIf { it != 0 }

  private fun pinyin(): Transliterator? =
    if (Build.VERSION.SDK_INT < 29) null
    else runCatching { Transliterator.getInstance("Han-Latin; Latin-ASCII") }.getOrNull()

  private fun spell(pinyin: Transliterator?, label: String): String? =
    if (Build.VERSION.SDK_INT < 29 || label.none { Character.isIdeographic(it.code) }) null
    else pinyin?.transliterate(label)

  private fun suspended(context: Context, pkg: String): Boolean = try {
    context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SUSPENDED != 0
  } catch (_: PackageManager.NameNotFoundException) { false }
}
