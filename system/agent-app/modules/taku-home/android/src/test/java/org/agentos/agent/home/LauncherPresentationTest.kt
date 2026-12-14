package org.agentos.agent.home

import org.agentos.agent.home.apps.HomePages
import org.agentos.agent.home.apps.LaunchableApp
import org.agentos.agent.home.apps.LauncherPresentation
import org.agentos.agent.home.apps.Slot
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class LauncherPresentationTest {
  private fun app(pkg: String, activity: String = "Main") = LaunchableApp(
    "$pkg/.$activity", pkg, pkg, false, false, -1,
    LauncherPresentation.iconAsset(pkg, null),
  )

  @Test fun groupsShippedTakuAppsWithoutLosingActivitiesOrGroupingUnrelatedApps() {
    val apps = listOf(app("org.agentos.agent"), app("org.agentos.agent", "Second"),
      app("org.agentos.assistant"), app("org.agentos.memorytests"), app("example.social"))
    val grid = LauncherPresentation.grid(apps, "My Taku")
    val folder = grid.filterIsInstance<Slot.Folder>().single()
    assertEquals("My Taku", folder.name)
    assertEquals(LauncherPresentation.TAKU_FOLDER_ID, folder.id)
    assertEquals(3, folder.apps.size)
    val keys = grid.flatMap { when (it) { is Slot.WebApp, is Slot.Widget -> emptyList(); is Slot.App -> listOf(it.key); is Slot.Folder -> it.apps } }
    assertEquals(apps.map { it.key }.sorted(), keys.sorted())
    assertEquals(keys.size, keys.toSet().size)
    assertTrue(grid.contains(Slot.App("org.agentos.memorytests/.Main")))
  }

  @Test fun singleTakuAppStaysLaunchableWithoutAnEmptyFolder() {
    assertEquals(listOf(Slot.App("org.agentos.agent/.Main")), LauncherPresentation.grid(listOf(app("org.agentos.agent"))))
    assertTrue(LauncherPresentation.grid(emptyList()).isEmpty())
  }

  @Test fun homeRequiresAnExplicitAllowedActivityForItsOwnPackage() {
    assertFalse(LauncherPresentation.listed("org.agentos.agent", "org.agentos.agent"))
    for (pkg in listOf("org.agentos.assistant", "org.agentos.memory", "com.android.chrome"))
      assertTrue(pkg, LauncherPresentation.listed(pkg, "org.agentos.agent"))
    val catalog = File("src/main/java/org/agentos/agent/home/apps/AppCatalog.kt").readText()
    assertTrue(catalog.contains("LauncherPresentation.listed(it.componentName.packageName, context.packageName, it.componentName.className)"))
    assertFalse(catalog.contains("endsWith(\".MainActivity\")"))
  }

  @Test fun onlyLiveLabHasALauncherIconAndStaysOutOfTheFolder() {
    val home = "org.agentos.agent"
    val lab = "org.agentos.agent.bridge.livelab.LiveLabActivity"
    assertFalse(LauncherPresentation.listed(home, home, "org.agentos.agent.MainActivity"))
    assertTrue(LauncherPresentation.listed(home, home, lab))
    for (hidden in listOf(null, "org.agentos.agent.OtherActivity", "org.agentos.agent.home.HomeActivity"))
      assertFalse("$hidden stays hidden", LauncherPresentation.listed(home, home, hidden))
    // The same class name in another package is just that package's activity.
    assertTrue(LauncherPresentation.listed("org.example", home, lab))
    val apps = listOf(app("org.agentos.assistant"), app("org.agentos.memory"),
      LaunchableApp("$home/$lab", home, "Live Lab", false, false, -1, null))
    val grid = LauncherPresentation.grid(apps)
    assertTrue("Live Lab is a standalone slot", grid.contains(Slot.App("$home/$lab")))
    assertEquals(apps.take(2).map { it.key }, grid.filterIsInstance<Slot.Folder>().single().apps)
    // The real manifest that ships the icon: taku-agent's LiveLabActivity with MAIN/LAUNCHER and the label "Live Lab".
    val manifest = File("../../taku-agent/android/src/main/AndroidManifest.xml").readText()
    assertTrue(Regex("android:name=\"${Regex.escape(lab)}\"[^>]*android:label=\"Live Lab\"").containsMatchIn(manifest))
  }

  @Test fun upgradeDropsTheConversationFromSavedSlotsAndPreservesTheOtherItems() {
    val lab = app("org.agentos.agent", "bridge.livelab.LiveLabActivity")
    val notes = app("com.example.notes")
    val memory = app("org.agentos.memory")
    val agent = app("org.agentos.agent", "MainActivity")
    val folder = Slot.Folder("mine", "My apps", listOf(notes.key, memory.key))
    val expected = listOf(listOf(Slot.App(lab.key), folder))
    val installed = listOf(notes.key, lab.key, memory.key)
    val old = listOf(listOf(Slot.App(lab.key), Slot.App(agent.key), folder))
    assertEquals(expected, HomePages.reconcile(old, installed))
    val grouped = folder.copy(apps = listOf(notes.key, agent.key, memory.key))
    assertEquals(expected, HomePages.reconcile(listOf(listOf(Slot.App(lab.key), grouped)), installed))
    assertEquals(expected, HomePages.reconcile(expected, installed))
  }

  @Test fun systemEntryUsesAnExplicitConversationWithoutCreatingAThread() {
    val controller = File("src/main/java/org/agentos/agent/home/ui/HomeController.kt").readText()
    val entry = controller.substringAfter("fun openAgent() {").substringBefore("fun openTextInput()")
    assertTrue(entry.contains("""Intent(Intent.ACTION_MAIN).setClassName(context.packageName, "org.agentos.agent.MainActivity")"""))
    for (path in listOf("catalog.launch", "CATEGORY_LAUNCHER", "makeMainActivity", "openConversation", "putExtra"))
      assertFalse(path, entry.contains(path))
  }

  @Test fun homeActivityKeepsItsHomeEntryAndOnlyItDeclaresHome() {
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
      .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
    val ns = "http://schemas.android.com/apk/res/android"
    fun Element.names(tag: String) = getElementsByTagName(tag).let { l -> (0 until l.length).map { (l.item(it) as Element).getAttributeNS(ns, "name") } }
    val activities = doc.getElementsByTagName("activity").let { l -> (0 until l.length).map { l.item(it) as Element } }
    val home = activities.single { it.getAttributeNS(ns, "name") == "org.agentos.agent.home.HomeActivity" }
    assertEquals("true", home.getAttributeNS(ns, "exported"))
    val homeFilter = home.getElementsByTagName("intent-filter").let { l -> (0 until l.length).map { l.item(it) as Element } }
      .single { "android.intent.category.HOME" in it.names("category") }
    assertEquals(listOf("android.intent.action.MAIN"), homeFilter.names("action"))
    assertEquals(setOf("android.intent.category.HOME", "android.intent.category.DEFAULT"), homeFilter.names("category").toSet())
    // The home library adds no launcher icons of its own. Live Lab owns its filter.
    for (activity in activities) {
      val categories = activity.names("category")
      assertFalse(activity.getAttributeNS(ns, "name"), "android.intent.category.LAUNCHER" in categories)
      if (activity !== home) assertFalse(activity.getAttributeNS(ns, "name"), "android.intent.category.HOME" in categories)
    }
  }

  @Test fun coreAppsFollowDesignOrderAndUseAvailableLocalAssets() {
    val apps = listOf(app("com.android.camera2"), app("com.android.messaging"), app("com.android.dialer"), app("com.android.chrome"))
    val byKey = apps.associateBy { it.key }
    assertEquals(listOf("phone", "browser", "message", "camera"),
      LauncherPresentation.grid(apps).map { byKey[(it as Slot.App).key]?.iconAsset })
    (apps.mapNotNull { it.iconAsset } + LauncherPresentation.takuIcons.values).forEach {
      assertTrue("Missing vector $it", File("src/main/assets/launcher/$it.svg").length() > 0)
    }
    assertNull(LauncherPresentation.iconAsset("example.social", null))
    assertEquals("browser", LauncherPresentation.iconAsset("example.browser", "browser"))
  }

  @Test fun brandIconsStayExceptCoreRolesAndAospUtilities() {
    // Issue #32 H6: Taku, Google and third-party apps keep their icons.
    for (pkg in listOf("org.agentos.agent", "org.agentos.memory", "com.google.android.apps.photos", "com.android.vending", "com.google.android.calendar"))
      assertNull(pkg, LauncherPresentation.iconAsset(pkg, null))
    assertNull(LauncherPresentation.iconAsset("com.google.android.apps.photos", "gallery"))
    assertEquals("camera", LauncherPresentation.iconAsset("com.example.camera", "camera"))
    assertEquals("settings", LauncherPresentation.iconAsset("com.android.settings", "settings"))
  }
}
