package org.agentos.agent.bridge.livehosts.sysapps

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SysFilePolicyTest {
  private lateinit var base: File
  private lateinit var root: File
  private lateinit var outside: File

  @Before fun setUp() {
    base = Files.createTempDirectory("files").toFile()
    root = File(base, "root").apply { mkdirs() }
    outside = File(base, "outside").apply { mkdirs() }
    File(outside, "secret-diary.txt").writeText("nope")
    File(root, "notes").mkdirs()
    File(root, "notes/week-50.md").writeText("hello")
    File(root, "README.md").writeText("readme")
    File(root, ".env").writeText("TOKEN=1")
    File(root, "server.pem").writeText("key")
    File(root, ".ssh").mkdirs()
    File(root, "Docs").mkdirs()
  }

  private fun names(answer: JSONObject): List<String> {
    assertTrue(answer.toString(), answer.getBoolean("ok"))
    val entries = answer.getJSONArray("entries")
    return (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }
  }

  private fun error(answer: JSONObject): String {
    assertFalse(answer.toString(), answer.getBoolean("ok"))
    return answer.getString("error")
  }

  @Test fun textualChecksRefuseEveryTrickTheJsSideRefuses() {
    val refused = mapOf(
      "../outside" to "PATH_TRAVERSAL", "notes/../../outside" to "PATH_TRAVERSAL", "/etc" to "PATH_TRAVERSAL",
      "~/x" to "PATH_TRAVERSAL", "C:/x" to "PATH_TRAVERSAL", "file:/x" to "PATH_TRAVERSAL", "．．/x" to "PATH_TRAVERSAL",
      "․․" to "PATH_TRAVERSAL", "..." to "PATH_TRAVERSAL", "notes\\x" to "PATH_INVALID", "a\u0000b" to "PATH_INVALID",
      "%2e%2e/x" to "PATH_INVALID", "a//b" to "PATH_INVALID", ".ssh" to "PATH_SENSITIVE", "notes/id_rsa" to "PATH_SENSITIVE",
      "x/.env.local" to "PATH_SENSITIVE", "keys/a.PEM" to "PATH_SENSITIVE", "a".repeat(513) to "PATH_TOO_LONG",
      (1..17).joinToString("/") { "d" } to "PATH_TOO_LONG",
    )
    for ((path, code) in refused) {
      val check = SysFilePolicy.check(path)
      assertEquals(path, SysFilePolicy.Check.Refused(code), check)
      // Refusals never reach the disk: same answer from list().
      assertEquals(path, code, error(SysFilePolicy.list(root, path)))
    }
    assertEquals(SysFilePolicy.Check.Refused("PATH_INVALID"), SysFilePolicy.check(null))
    assertEquals(SysFilePolicy.Check.Ok(emptyList()), SysFilePolicy.check(""))
    assertEquals(SysFilePolicy.Check.Ok(emptyList()), SysFilePolicy.check("/"))
    assertEquals(SysFilePolicy.Check.Ok(listOf("notes")), SysFilePolicy.check("notes/"))
  }

  @Test fun listsDirectoriesFirstAndHidesSecrets() {
    assertEquals(listOf("Docs", "notes", "README.md"), names(SysFilePolicy.list(root, "")))
    assertEquals(listOf("week-50.md"), names(SysFilePolicy.list(root, "notes")))
    val entry = SysFilePolicy.list(root, "notes").getJSONArray("entries").getJSONObject(0)
    assertEquals("file", entry.getString("kind"))
    assertEquals(5L, entry.getLong("size"))
  }

  @Test fun aSymlinkOutOfTheRootIsNeitherListedNorEnterable() {
    Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
    Files.createSymbolicLink(File(root, "notes/inner").toPath(), File(root, "Docs").toPath())
    assertFalse("escape" in names(SysFilePolicy.list(root, "")))
    assertEquals("PATH_TRAVERSAL", error(SysFilePolicy.list(root, "escape")))
    // A link that stays inside the root is fine.
    assertTrue("inner" in names(SysFilePolicy.list(root, "notes")))
    assertEquals(emptyList<String>(), names(SysFilePolicy.list(root, "notes/inner")))
  }

  @Test fun aRootThatIsItselfASymlinkIsJudgedByItsTarget() {
    val link = File(base, "link-root")
    Files.createSymbolicLink(link.toPath(), root.toPath())
    assertEquals(listOf("Docs", "notes", "README.md"), names(SysFilePolicy.list(link, "")))
  }

  @Test fun missingAndWrongTargetsAnswerWithACode() {
    assertEquals(emptyList<String>(), names(SysFilePolicy.list(File(base, "never-created"), "")))
    assertEquals("NOT_FOUND", error(SysFilePolicy.list(File(base, "never-created"), "x")))
    assertEquals("NOT_FOUND", error(SysFilePolicy.list(root, "nope")))
    assertEquals("NOT_A_DIRECTORY", error(SysFilePolicy.list(root, "README.md")))
    assertEquals("ROOT_UNAVAILABLE", error(SysFilePolicy.list(null, "")))
  }

  @Test fun listingsAreCapped() {
    val big = File(root, "big").apply { mkdirs() }
    repeat(SysFilePolicy.LIST_MAX_ENTRIES + 20) { File(big, "f$it.txt").writeText("") }
    assertEquals(SysFilePolicy.LIST_MAX_ENTRIES, names(SysFilePolicy.list(root, "big")).size)
  }

  @Test fun insideComparesWholeSegments() {
    assertTrue(SysFilePolicy.inside(File("/a/root"), File("/a/root")))
    assertTrue(SysFilePolicy.inside(File("/a/root"), File("/a/root/x")))
    assertFalse(SysFilePolicy.inside(File("/a/root"), File("/a/root-evil/x")))
    assertFalse(SysFilePolicy.inside(File("/a/root"), File("/a")))
  }

  @Test fun routesMirrorTheJsRouter() {
    assertEquals("calc", SysAppRoute.parse("Calculator"))
    assertEquals("clock", SysAppRoute.parse("stopwatch"))
    assertEquals("files", SysAppRoute.parse(" documents "))
    assertEquals("settings", SysAppRoute.parse("prefs"))
    assertEquals("clock", SysAppRoute.parse("rm -rf"))
    assertEquals("clock", SysAppRoute.parse(null))
    assertTrue(SysAppRoute.known("calc"))
    assertFalse(SysAppRoute.known("rm -rf"))
    assertFalse(SysAppRoute.known(null))
    assertEquals(listOf("clock", "calc", "files", "settings"), SysAppRoute.TOOLS)
  }
}
