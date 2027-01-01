package org.agentos.agent.home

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

  @Test fun homeListsOnlyTakuAndLiveLabOfItsOwnPackage() {
    // Package-only judgement keeps the package hidden: Home itself is never an icon.
    assertFalse(LauncherPresentation.listed("org.agentos.agent", "org.agentos.agent"))
    for (pkg in listOf("org.agentos.assistant", "org.agentos.memory", "com.android.chrome"))
      assertTrue(pkg, LauncherPresentation.listed(pkg, "org.agentos.agent"))
    val catalog = File("src/main/java/org/agentos/agent/home/apps/AppCatalog.kt").readText()
    assertTrue(catalog.contains("LauncherPresentation.listed(it.componentName.packageName, context.packageName, it.componentName.className)"))
    assertFalse(catalog.contains("endsWith(\".MainActivity\")"))
  }

  @Test fun takuAndLiveLabAreTheOwnIconsHomeListsAndBothStayOutOfTheFolder() {
    val home = "org.agentos.agent"
    val lab = "org.agentos.agent.bridge.livelab.LiveLabActivity"
    val taku = "org.agentos.agent.MainActivity"
    // No -1 page: the standalone Agent needs its icon back on the desktop (reverses PR #167).
    assertTrue(LauncherPresentation.listed(home, home, taku))
    assertEquals(org.agentos.agent.bridge.StandaloneAgent.ACTIVITY, taku)
    assertTrue(LauncherPresentation.listed(home, home, lab))
    for (hidden in listOf(null, "org.agentos.agent.home.HomeActivity", "org.agentos.agent.bridge.SystemAiEntryActivity"))
      assertFalse("$hidden stays hidden", LauncherPresentation.listed(home, home, hidden))
    // The same class name in another package is just that package's activity.
    assertTrue(LauncherPresentation.listed("org.example", home, lab))
    val apps = listOf(app("org.agentos.assistant"), app("org.agentos.memory"),
      LaunchableApp("$home/$lab", home, "Live Lab", false, false, -1, null),
      LaunchableApp("$home/.MainActivity", home, "Taku", false, false, -1, null))
    val grid = LauncherPresentation.grid(apps)
    val folder = grid.filterIsInstance<Slot.Folder>().single()
    for (key in listOf("$home/$lab", "$home/.MainActivity")) {
      assertTrue("$key is a standalone slot", grid.contains(Slot.App(key)))
      assertFalse(folder.apps.contains(key))
    }
    // The real manifest that ships the icon: taku-agent's LiveLabActivity with MAIN/LAUNCHER and the label "Live Lab".
    val manifest = File("../../taku-agent/android/src/main/AndroidManifest.xml").readText()
    assertTrue(Regex("android:name=\"${Regex.escape(lab)}\"[^>]*android:label=\"Live Lab\"").containsMatchIn(manifest))
  }

  @Test fun takuLiveHasItsOwnIconThatOpensThePanel() {
    val home = "org.agentos.agent"
    val icon = "org.agentos.agent.live.TakuLiveIcon"
    assertTrue(LauncherPresentation.listed(home, home, icon))
    val key = "$home/.live.TakuLiveIcon"
    val apps = listOf(app("org.agentos.assistant"), app("org.agentos.memory"), LaunchableApp(key, home, "Taku Live", false, false, -1, null))
    assertTrue(LauncherPresentation.grid(apps).contains(Slot.App(key)))
    val alias = Regex("<activity-alias android:name=\"${Regex.escape(icon)}\".*?</activity-alias>", RegexOption.DOT_MATCHES_ALL)
      .find(File("src/main/AndroidManifest.xml").readText())!!.value
    assertTrue(alias.contains("android:targetActivity=\"org.agentos.agent.live.TakuLivePanelActivity\""))
    assertTrue(alias.contains("android.intent.category.LAUNCHER"))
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
    // No activity here is a launcher icon by itself: Taku Live's is an alias, and Taku's is MainActivity's generated
    // MAIN/LAUNCHER filter (LauncherPresentation.ownListed).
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
