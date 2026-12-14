package org.agentos.agent.home.livehome

import org.agentos.agent.home.apps.LaunchableApp
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** HomeBridge's pure half: listing rule, request resolution, icon file naming, layout persistence. */
class LiveHomeBridgeTest {
  private val home = "org.agentos.agent"

  private fun app(key: String, label: String = key, system: Boolean = false) =
    LaunchableApp(key, key.substringBefore('/'), label, false, system, -1)

  private val catalog = listOf(
    app("org.agentos.agent/.MainActivity", "Agent"),
    app("com.android.chrome/com.google.android.apps.chrome.Main", "Chrome"),
    app("com.example.notes/.Main", "Notes"),
    app("com.example.notes/.QuickNote", "Quick note"),
    app("$home/.bridge.livelab.LiveLabActivity", "Live Lab"),
    app("$home/.home.HomeActivity", "Home"),
    app("broken.entry", "No activity"),
  )

  @Test fun listsLiveLabWithoutAddingAgentOrHome() {
    val listed = LiveHomeApps.project(catalog, home, installTime = { 42L }, iconUri = { "file:///icons/${it.key}" })
    assertEquals(listOf("Chrome", "Notes", "Quick note", "Live Lab"), listed.map { it.label })
    assertEquals("$home.bridge.livelab.LiveLabActivity", listed.single { it.packageName == home }.activityName)
    val chrome = listed.first()
    assertEquals("com.android.chrome", chrome.packageName)
    assertEquals("com.google.android.apps.chrome.Main", chrome.activityName)
    assertEquals(42L, chrome.installTime)
    assertEquals("com.example.notes.QuickNote", listed[2].activityName)
  }

  @Test fun jsonCarriesTheContractFieldsAndNullForAMissingIcon() {
    val listed = LiveHomeApps.project(catalog.take(3), home, installTime = { 7L }, iconUri = { if (it.label == "Notes") null else "file:///x.png" })
    val json = JSONArray(LiveHomeApps.toJson(listed))
    assertEquals(2, json.length())
    val first = json.getJSONObject(0)
    assertEquals(setOf("packageName", "activityName", "label", "iconUri", "installTime"), first.keys().asSequence().toSet())
    assertEquals("file:///x.png", first.getString("iconUri"))
    assertTrue(json.getJSONObject(1).isNull("iconUri"))
  }

  @Test fun neverLaunchesLiveLabForAnAgentOrPackageOnlyRequest() {
    assertNull(LiveHomeApps.resolve(catalog, home, home))
    assertNull(LiveHomeApps.resolve(catalog, home, home, " "))
    assertNull(LiveHomeApps.resolve(catalog, home, home, "$home.MainActivity"))
    assertNull(LiveHomeApps.resolve(catalog, home, home, ".MainActivity"))
    assertEquals("$home/.bridge.livelab.LiveLabActivity", LiveHomeApps.resolve(catalog, home, home, "$home.bridge.livelab.LiveLabActivity")?.key)
    assertNull(LiveHomeApps.resolve(catalog, home, home, "$home.home.HomeActivity"))
    assertNull(LiveHomeApps.resolve(catalog, home, "com.unknown"))
    assertNull(LiveHomeApps.resolve(catalog, home, ""))
    assertEquals("com.example.notes/.Main", LiveHomeApps.resolve(catalog, home, "com.example.notes")?.key)
    assertEquals("com.example.notes/.QuickNote", LiveHomeApps.resolve(catalog, home, "com.example.notes", "com.example.notes.QuickNote")?.key)
    // An activity the desktop does not list is not launchable through the bridge.
    assertNull(LiveHomeApps.resolve(catalog, home, "com.example.notes", "com.example.notes.Secret"))
  }

  @Test fun iconFilesAreSafePerActivityAndInvalidatedPerPackage() {
    val notes = LiveHomeApps.iconFileName("com.example.notes/.Main")
    assertEquals("com.example.notes@.Main.png", notes)
    assertFalse(LiveHomeApps.iconFileName("../../evil/..\\x").contains('/'))
    assertTrue(LiveHomeApps.iconBelongsTo(notes, "com.example.notes"))
    assertFalse(LiveHomeApps.iconBelongsTo(notes, "com.example.note"))
    assertFalse(LiveHomeApps.iconBelongsTo(LiveHomeApps.iconFileName("com.example.notes_pro/.Main"), "com.example.notes"))
  }

  @Test fun layoutRoundTripsAtomicallyAndRefusesNonObjects() {
    val dir = Files.createTempDirectory("live-home").toFile()
    val store = LiveHomeLayoutStore(File(dir, LiveHomeLayoutStore.FILE))
    assertNull(store.read())
    val doc = """{"version":1,"mode":"3d","items":[{"key":"com.example.notes/.Main","x":1,"y":2,"z":-0.5}]}"""
    assertEquals(LiveHomeLayoutStore.Result.Ok, store.write(doc))
    assertEquals(doc, store.read())
    assertEquals(LiveHomeLayoutStore.Result.Error("LAYOUT_INVALID"), store.write("[1,2]"))
    assertEquals(LiveHomeLayoutStore.Result.Error("LAYOUT_INVALID"), store.write("{broken"))
    assertEquals(LiveHomeLayoutStore.Result.Error("LAYOUT_TOO_LARGE"), store.write("{\"a\":\"" + "x".repeat(LiveHomeLayoutStore.MAX_BYTES) + "\"}"))
    // Refusals never touch the saved document, and no temp file is left behind.
    assertEquals(doc, store.read())
    assertEquals(listOf(LiveHomeLayoutStore.FILE), dir.list()!!.toList())
    // A corrupt file on disk reads as "no layout", not as garbage handed to JS.
    File(dir, LiveHomeLayoutStore.FILE).writeText("{not json")
    assertNull(store.read())
    dir.deleteRecursively()
  }

  @Test fun layoutIsItsOwnFileApartFromHotSlotsAndNativePages() {
    assertEquals("live_home_layout.json", LiveHomeLayoutStore.FILE)
    val source = File("src/main/java/org/agentos/agent/home/livehome").listFiles()!!.joinToString("\n") { it.readText() }
    assertFalse("the live desktop never reaches into hot-bundle slots", source.contains("hot_slots") || source.contains("HotSlotStore") || source.contains("HotBundle"))
    assertFalse("the live desktop never rewrites the native desktop's pages", source.contains("HomeLayoutRepository"))
  }
}
