package org.agentos.agent.bridge.livelab

import android.app.Activity
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Live Lab must survive a minified release and stay a launcher icon: the Activity is named only in the manifest (and
 * by its card buttons' PendingIntents). These tests pin consumer-rules.pro and the manifest against the real classes.
 */
class LiveLabKeepRulesTest {
  private fun upward(relative: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
    .flatMap { sequenceOf(File(it, "modules/taku-agent/android/$relative"), File(it, relative)) }
    .first { it.isFile }

  private val rules: String = upward("consumer-rules.pro")
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  private fun keepBody(className: String): String? =
    Regex("""-keep class ${Regex.escape(className)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  private val ns = "http://schemas.android.com/apk/res/android"

  @Test fun everyLiveLabClassIsKept() {
    val activity = LiveLabActivity::class.java
    assertTrue(Activity::class.java.isAssignableFrom(activity))
    activity.getConstructor()
    assertTrue(keepBody(activity.name)!!.contains("public <init>();"))
    LiveLabIsland::class.java.getConstructor(android.content.Context::class.java)
    assertTrue(keepBody(LiveLabIsland::class.java.name)!!.contains("public <init>(android.content.Context);"))
    assertNotNull(LiveLabIslandPayloads::class.java.getField("INSTANCE"))
    assertTrue(keepBody(LiveLabIslandPayloads::class.java.name)!!.contains("public static ** INSTANCE;"))
  }

  @Test fun theManifestMakesItALauncherIconInItsOwnTask() {
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
      .newDocumentBuilder().parse(upward("src/main/AndroidManifest.xml"))
    val activities = doc.getElementsByTagName("activity").let { l -> (0 until l.length).map { l.item(it) as Element } }
    val lab = activities.single { it.getAttributeNS(ns, "name") == LiveLabActivity::class.java.name }
    assertEquals("Live Lab", lab.getAttributeNS(ns, "label"))
    assertEquals("true", lab.getAttributeNS(ns, "exported"))
    assertEquals("@drawable/livelab_ic_launcher", lab.getAttributeNS(ns, "icon"))
    assertEquals("org.agentos.agent.livelab", lab.getAttributeNS(ns, "taskAffinity"))
    assertEquals("singleTask", lab.getAttributeNS(ns, "launchMode"))
    val filter = lab.getElementsByTagName("intent-filter").item(0) as Element
    fun names(tag: String) = filter.getElementsByTagName(tag).let { l -> (0 until l.length).map { (l.item(it) as Element).getAttributeNS(ns, "name") } }
    assertEquals(listOf("android.intent.action.MAIN"), names("action"))
    assertEquals(listOf("android.intent.category.LAUNCHER"), names("category"))
    // The only launcher entry this library adds.
    val launchers = activities.filter { a ->
      a.getElementsByTagName("category").let { l -> (0 until l.length).any { (l.item(it) as Element).getAttributeNS(ns, "name") == "android.intent.category.LAUNCHER" } }
    }
    assertEquals(listOf(lab), launchers)
    for (icon in listOf("livelab_ic_launcher", "livelab_ic_task", "livelab_ic_plane", "livelab_ic_done"))
      assertTrue(icon, upward("src/main/res/drawable/$icon.xml").length() > 0)
  }

  @Test fun theIslandIsSystemUisAndLiveLabOnlyPostsNotifications() {
    val source = upward("src/main/java/org/agentos/agent/bridge/livelab/LiveLabIsland.kt").readText()
    assertTrue(source.contains("content://com.android.systemui.island"))
    assertTrue(source.contains("\"taku.island.v2\""))
    // No window of its own: SystemUI is the only island presenter.
    for (forbidden in listOf("WindowManager", "addView", "TYPE_APPLICATION_OVERLAY", "OverlayWindowHost"))
      assertTrue(forbidden, !source.contains(forbidden))
  }
}
