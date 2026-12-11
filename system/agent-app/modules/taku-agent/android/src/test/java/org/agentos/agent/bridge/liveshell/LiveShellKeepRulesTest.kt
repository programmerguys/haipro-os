package org.agentos.agent.bridge.liveshell

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import expo.modules.kotlin.modules.Module
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.agentos.agent.bridge.liveshell.control.SystemControlBridgeModule
import org.agentos.agent.bridge.liveshell.data.LiveDataBridgeModule
import org.agentos.agent.bridge.liveshell.island.LiveIslandBridgeModule
import org.agentos.agent.bridge.liveshell.island.LiveIslandLauncher
import org.agentos.agent.bridge.liveshell.notif.LiveNotificationListenerService
import org.agentos.agent.bridge.liveshell.notif.NotificationBridgeModule
import org.agentos.agent.bridge.liveshell.overlay.InsetsRegionHook
import org.agentos.agent.bridge.liveshell.overlay.OverlayWindowBridgeModule
import org.agentos.agent.bridge.liveshell.overlay.TouchableRegionController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Wave 2B must survive a minified release: Expo builds the three bridges from expo-module.config.json by class name,
 * the listener is named only in the manifest, and the overlay hook is reflection both ways. These tests pin
 * consumer-rules.pro, the manifest and the module config against the real classes.
 */
class LiveShellKeepRulesTest {
  private fun upward(relative: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
    .flatMap { sequenceOf(File(it, "modules/taku-agent/android/$relative"), File(it, "modules/taku-agent/$relative"), File(it, relative)) }
    .first { it.isFile }

  private val rules: String = upward("consumer-rules.pro")
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  private fun keepBody(className: String): String? =
    Regex("""-keep class ${Regex.escape(className)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  private val modules = listOf(SystemControlBridgeModule::class.java, NotificationBridgeModule::class.java, OverlayWindowBridgeModule::class.java,
    LiveIslandBridgeModule::class.java, LiveDataBridgeModule::class.java)

  @Test fun everyBridgeModuleIsKeptWithItsConstructor() {
    for (module in modules) {
      assertTrue(module.name, Module::class.java.isAssignableFrom(module))
      assertTrue(module.name, Modifier.isPublic(module.getConstructor().modifiers))
      val body = keepBody(module.name)
      assertNotNull("consumer-rules.pro keeps ${module.name}", body)
      assertTrue(body!!, body.contains("public <init>();"))
    }
  }

  @Test fun expoModuleConfigListsEveryBridge() {
    val listed = JSONObject(upward("expo-module.config.json").readText()).getJSONObject("android").getJSONArray("modules")
    val names = (0 until listed.length()).map { listed.getString(it) }.toSet()
    for (module in modules) assertTrue("expo-module.config.json lists ${module.name}", module.name in names)
    // Every listed name is a real Module (a typo would only fail at app start).
    for (name in names) assertTrue(name, Module::class.java.isAssignableFrom(Class.forName(name, false, javaClass.classLoader)))
  }

  @Test fun theListenerServiceAndItsCallbacksAreKept() {
    val service = LiveNotificationListenerService::class.java
    assertTrue(NotificationListenerService::class.java.isAssignableFrom(service))
    service.getConstructor()
    service.getMethod("onNotificationPosted", StatusBarNotification::class.java)
    service.getMethod("onNotificationRemoved", StatusBarNotification::class.java)
    val body = keepBody(service.name)
    assertNotNull("consumer-rules.pro keeps ${service.name}", body)
    for (member in listOf("public <init>();", "public void onListenerConnected();", "public void onListenerDisconnected();",
      "public void onNotificationPosted(android.service.notification.StatusBarNotification);",
      "public void onNotificationRemoved(android.service.notification.StatusBarNotification);")) {
      assertTrue(member, body!!.contains(member))
    }
  }

  @Test fun theManifestBindsTheListenerOnlyForTheSystem() {
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
      .newDocumentBuilder().parse(upward("src/main/AndroidManifest.xml"))
    val ns = "http://schemas.android.com/apk/res/android"
    val services = doc.getElementsByTagName("service")
    val ours = (0 until services.length).map { services.item(it) as Element }
      .singleOrNull { it.getAttributeNS(ns, "name") == LiveNotificationListenerService::class.java.name }
    assertNotNull("the module manifest declares the listener", ours)
    assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", ours!!.getAttributeNS(ns, "permission"))
    val actions = ours.getElementsByTagName("action")
    assertEquals("android.service.notification.NotificationListenerService", (actions.item(0) as Element).getAttributeNS(ns, "name"))
    // Nothing privileged: a privileged permission without a privapp allowlist entry stops a priv-app build from booting.
    val requested = doc.getElementsByTagName("uses-permission")
    val names = (0 until requested.length).map { (requested.item(it) as Element).getAttributeNS(ns, "name") }
    for (privileged in listOf("android.permission.NETWORK_SETTINGS", "android.permission.NETWORK_AIRPLANE_MODE",
      "android.permission.BLUETOOTH_PRIVILEGED", "android.permission.WRITE_SECURE_SETTINGS")) {
      assertTrue("module manifest must not request $privileged", privileged !in names)
    }
  }

  @Test fun theOverlayReflectionPathIsKept() {
    for (kept in listOf(InsetsRegionHook::class.java, TouchableRegionController::class.java)) {
      val body = keepBody(kept.name)
      assertNotNull("consumer-rules.pro keeps ${kept.name}", body)
      assertEquals("*;", body!!.trim())
    }
  }

  @Test fun theIslandLauncherEntriesTakuHomeCallsAreKept() {
    val launcher = LiveIslandLauncher::class.java
    launcher.getMethod("ensure", android.content.Context::class.java, String::class.java)
    launcher.getMethod("hide", String::class.java)
    val body = keepBody(launcher.name)
    assertNotNull("consumer-rules.pro keeps ${launcher.name}", body)
    for (member in listOf("public static ** INSTANCE;", "public void ensure(android.content.Context, java.lang.String);", "public void hide(java.lang.String);"))
      assertTrue(member, body!!.contains(member))
  }

  @Test fun withoutTheHiddenInsetsApiTheHookIsAbsentNotBroken() {
    // The local android.jar has no hidden ViewTreeObserver API: resolve answers null, and the window then refuses
    // every claim and stays pass-through (OverlayWindowHost.apply → fault("noRegionApi")).
    assertNull(InsetsRegionHook.resolve())
  }
}
