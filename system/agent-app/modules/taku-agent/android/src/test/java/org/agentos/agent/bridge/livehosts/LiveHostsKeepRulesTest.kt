package org.agentos.agent.bridge.livehosts

import android.app.Activity
import android.content.BroadcastReceiver
import expo.modules.kotlin.modules.Module
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.agentos.agent.bridge.livehosts.lock.LiveLockCanvasActivity
import org.agentos.agent.bridge.livehosts.lock.LockCanvasBridgeModule
import org.agentos.agent.bridge.livehosts.sysapps.LiveSysAppActivity
import org.agentos.agent.bridge.livehosts.sysapps.SysAppsBridgeModule
import org.agentos.agent.bridge.liveshell.overlay.LiveControlCenterLauncher
import org.agentos.agent.bridge.liveshell.overlay.LiveHostsReceiver
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The live hosts must survive a minified release: Expo builds TakuLockCanvas / TakuSysApps from expo-module.config.json
 * by class name, and the Activities and the receiver are named only in the module manifest. These tests pin
 * consumer-rules.pro, the manifest and the module config against the real classes.
 */
class LiveHostsKeepRulesTest {
  private fun upward(relative: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
    .flatMap { sequenceOf(File(it, "modules/taku-agent/android/$relative"), File(it, "modules/taku-agent/$relative"), File(it, relative)) }
    .first { it.isFile }

  private val rules: String = upward("consumer-rules.pro")
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  private fun keepBody(className: String): String? =
    Regex("""-keep class ${Regex.escape(className)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  private val ns = "http://schemas.android.com/apk/res/android"
  private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
    .newDocumentBuilder().parse(upward("src/main/AndroidManifest.xml"))

  private fun declared(tag: String, name: String): Element? {
    val nodes = manifest.getElementsByTagName(tag)
    return (0 until nodes.length).map { nodes.item(it) as Element }.singleOrNull { it.getAttributeNS(ns, "name") == name }
  }

  private val modules = listOf(LockCanvasBridgeModule::class.java, SysAppsBridgeModule::class.java)

  @Test fun bothModulesAreKeptAndListed() {
    val listed = JSONObject(upward("expo-module.config.json").readText()).getJSONObject("android").getJSONArray("modules")
    val names = (0 until listed.length()).map { listed.getString(it) }.toSet()
    for (module in modules) {
      assertTrue(module.name, Module::class.java.isAssignableFrom(module))
      assertTrue(module.name, Modifier.isPublic(module.getConstructor().modifiers))
      assertTrue(keepBody(module.name)!!.contains("public <init>();"))
      assertTrue("expo-module.config.json lists ${module.name}", module.name in names)
    }
  }

  @Test fun activitiesAreDeclaredAndKept() {
    for (activity in listOf(LiveLockCanvasActivity::class.java, LiveSysAppActivity::class.java)) {
      assertTrue(Activity::class.java.isAssignableFrom(activity))
      activity.getConstructor()
      assertNotNull("manifest declares ${activity.name}", declared("activity", activity.name))
      assertTrue(keepBody(activity.name)!!.contains("public <init>();"))
    }
    val lock = declared("activity", LiveLockCanvasActivity::class.java.name)!!
    assertEquals("android.permission.DUMP", lock.getAttributeNS(ns, "permission"))
    assertEquals("true", lock.getAttributeNS(ns, "showWhenLocked"))
    val action = (lock.getElementsByTagName("action").item(0) as Element).getAttributeNS(ns, "name")
    assertEquals(LiveLockCanvasActivity.ACTION_SHOW, action)
    val tools = declared("activity", LiveSysAppActivity::class.java.name)!!
    assertEquals(LiveSysAppActivity.SCHEME, (tools.getElementsByTagName("data").item(0) as Element).getAttributeNS(ns, "scheme"))
  }

  @Test fun theReceiverIsDumpGuardedKeptAndHandlesItsActions() {
    val receiver = LiveHostsReceiver::class.java
    assertTrue(BroadcastReceiver::class.java.isAssignableFrom(receiver))
    val entry = declared("receiver", receiver.name)
    assertNotNull(entry)
    assertEquals("android.permission.DUMP", entry!!.getAttributeNS(ns, "permission"))
    val actions = entry.getElementsByTagName("action").let { list -> (0 until list.length).map { (list.item(it) as Element).getAttributeNS(ns, "name") } }.toSet()
    assertEquals(setOf(
      LiveControlCenterLauncher.ACTION_OPEN, LiveControlCenterLauncher.ACTION_CLOSE, LiveControlCenterLauncher.ACTION_TOGGLE,
      LiveLockCanvasActivity.ACTION_SHOW, LiveHostsReceiver.ACTION_SET_LOCK_STATUS, LiveHostsReceiver.ACTION_OPEN_SYS_APP,
      org.agentos.agent.bridge.liveshell.island.LiveIslandLauncher.ACTION_SHOW, org.agentos.agent.bridge.liveshell.island.LiveIslandLauncher.ACTION_HIDE,
    ), actions)
    val body = keepBody(receiver.name)!!
    assertTrue(body.contains("public void onReceive(android.content.Context, android.content.Intent);"))
  }

  @Test fun theLauncherEntryIsKept() {
    val body = keepBody(LiveControlCenterLauncher::class.java.name)!!
    assertTrue(body.contains("public static ** INSTANCE;"))
    LiveControlCenterLauncher::class.java.getMethod("open", android.content.Context::class.java, String::class.java)
  }
}
