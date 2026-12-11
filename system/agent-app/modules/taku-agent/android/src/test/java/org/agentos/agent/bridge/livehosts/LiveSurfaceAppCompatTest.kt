package org.agentos.agent.bridge.livehosts

import androidx.appcompat.app.AppCompatActivity
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.agentos.agent.bridge.livehosts.lock.LiveLockCanvasActivity
import org.agentos.agent.bridge.livehosts.sysapps.LiveSysAppActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * main@1aaddebb crashed the whole app on the Pixel 9 the moment the lock canvas or `liveapp://clock` resumed: the
 * shared React host hands the Activity to Expo's `AppContext.onHostResume`, which checks `activity is
 * AppCompatActivity`, and LiveSurfaceActivity was a ComponentActivity. JVM tests never resume an Activity, so these
 * pin the two halves of the fix statically: the class hierarchy, and an AppCompat theme on both Activities (an
 * AppCompatActivity in a framework theme dies in onCreate with "You need to use a Theme.AppCompat theme").
 */
class LiveSurfaceAppCompatTest {
  private fun upward(relative: String): File? = generateSequence(File("").absoluteFile) { it.parentFile }
    .flatMap { sequenceOf(File(it, "modules/taku-agent/android/$relative"), File(it, relative)) }
    .firstOrNull { it.exists() }

  private val ns = "http://schemas.android.com/apk/res/android"
  private fun parse(file: File): Document =
    DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

  private val activities = listOf(LiveLockCanvasActivity::class.java, LiveSysAppActivity::class.java)

  /** Every `<style>` in the module's res/values, by name. */
  private val styles: Map<String, Element> by lazy {
    val dir = upward("src/main/res/values")!!
    dir.listFiles { f -> f.name.endsWith(".xml") }!!.flatMap { file ->
      val nodes = parse(file).getElementsByTagName("style")
      (0 until nodes.length).map { nodes.item(it) as Element }
    }.associateBy { it.getAttribute("name") }
  }

  /** The style's ancestry, the module's own styles first, ending at the first library / framework parent. */
  private fun chain(reference: String): List<String> {
    var name = reference.removePrefix("@style/")
    val seen = mutableListOf<String>()
    while (true) {
      seen += name
      val style = styles[name] ?: return seen
      name = style.getAttribute("parent").removePrefix("@style/").ifEmpty {
        name.substringBeforeLast('.', missingDelimiterValue = "").ifEmpty { return seen }
      }
      check(name !in seen) { "style cycle at $name" }
    }
  }

  /** The value [item] gets from the first style in [chain] that sets it. */
  private fun item(chain: List<String>, item: String): String? = chain.firstNotNullOfOrNull { name ->
    val items = styles[name]?.getElementsByTagName("item") ?: return@firstNotNullOfOrNull null
    (0 until items.length).map { items.item(it) as Element }.firstOrNull { it.getAttribute("name") == item }?.textContent?.trim()
  }

  private fun assertAppCompatTranslucent(where: String, theme: String) {
    val chain = chain(theme)
    assertTrue("$where: $theme must resolve to Theme.AppCompat.*, got $chain", chain.last().startsWith("Theme.AppCompat"))
    assertEquals("$where: translucent", "true", item(chain, "android:windowIsTranslucent"))
    assertEquals("$where: transparent window", "@android:color/transparent", item(chain, "android:windowBackground"))
    assertEquals("$where: no action bar", "false", item(chain, "windowActionBar") ?: "false".takeIf { chain.last().contains("NoActionBar") })
  }

  @Test fun theLiveSurfaceIsAnAppCompatActivity() {
    assertTrue(AppCompatActivity::class.java.isAssignableFrom(LiveSurfaceActivity::class.java))
    for (activity in activities) {
      assertTrue(activity.name, LiveSurfaceActivity::class.java.isAssignableFrom(activity))
      assertTrue(activity.name, AppCompatActivity::class.java.isAssignableFrom(activity))
    }
  }

  @Test fun bothActivitiesWearAnAppCompatTranslucentThemeInTheModuleManifest() {
    val manifest = parse(upward("src/main/AndroidManifest.xml")!!)
    val nodes = manifest.getElementsByTagName("activity")
    val declared = (0 until nodes.length).map { nodes.item(it) as Element }.associateBy { it.getAttributeNS(ns, "name") }
    for (activity in activities) {
      val theme = declared[activity.name]?.getAttributeNS(ns, "theme")
      assertNotNull(activity.name, theme)
      assertTrue("${activity.name} must not use a framework theme: $theme", theme!!.startsWith("@style/"))
      assertAppCompatTranslucent(activity.name, theme)
    }
    assertEquals("@style/Theme.Taku.LiveSurface.Translucent.Fullscreen",
      declared[LiveLockCanvasActivity::class.java.name]!!.getAttributeNS(ns, "theme"))
    assertEquals("true", item(chain("Theme.Taku.LiveSurface.Translucent.Fullscreen"), "android:windowFullscreen"))
  }

  /**
   * The app's merged manifest, when a build left one (`:app:processReleaseMainManifest`): nothing between the module
   * and the APK (an app manifest, a config plugin) may swap the themes back. Without a build newer than the module
   * manifest this checks nothing.
   */
  @Test fun theMergedManifestKeepsTheThemesWhenBuilt() {
    val merged = listOf("release", "debug").mapNotNull { variant ->
      val name = variant.replaceFirstChar(Char::uppercaseChar)
      upward("android/app/build/intermediates/merged_manifest/$variant/process${name}MainManifest/AndroidManifest.xml")
    }.firstOrNull() ?: return
    // A build older than the module manifest describes some other checkout; only a fresh merge is evidence.
    if (merged.lastModified() < upward("src/main/AndroidManifest.xml")!!.lastModified()) return
    val nodes = parse(merged).getElementsByTagName("activity")
    val declared = (0 until nodes.length).map { nodes.item(it) as Element }.associateBy { it.getAttributeNS(ns, "name") }
    for (activity in activities) {
      val theme = declared[activity.name]?.getAttributeNS(ns, "theme")
      assertNotNull("$merged declares ${activity.name}", theme)
      assertTrue("$merged: ${activity.name} theme $theme", theme!!.startsWith("@style/Theme.Taku.LiveSurface.Translucent"))
    }
  }
}
