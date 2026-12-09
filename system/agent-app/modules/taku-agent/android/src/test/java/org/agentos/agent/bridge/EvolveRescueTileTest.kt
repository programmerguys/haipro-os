// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge

import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/**
 * The rescue tile's file protocol against a stand-in broker (the real one is `EvolveActions.serveTile`, covered by
 * `test-liveos-evolve-host.sh`), and its manifest contract.
 */
class EvolveRescueTileTest {
  private fun tempDir(): File = Files.createTempDirectory("evolve-rescue").toFile()

  private fun waiting(dir: File): List<File> =
    dir.listFiles { _, name -> name.startsWith("req-") && name.endsWith(".json") }.orEmpty().sortedBy { it.lastModified() }

  /**
   * A broker thread that claims requests like the real one (every waiting `req-<id>.json` renamed away first, then
   * each answered in `res-<id>.json` after [delayMs]) until it has answered [count] of them.
   */
  private fun broker(dir: File, delayMs: Long = 0, count: Int = 1, answer: (JSONObject) -> JSONObject): Thread = Thread {
    var answered = 0
    val deadline = System.currentTimeMillis() + 10_000
    while (answered < count && System.currentTimeMillis() < deadline) {
      val claims = waiting(dir).mapNotNull { request ->
        val id = request.name.removePrefix("req-").removeSuffix(".json")
        File(dir, ".req-$id.claimed").takeIf { request.renameTo(it) }?.let { id to it }
      }
      for ((id, claimed) in claims) {
        val asked = JSONObject(claimed.readText())
        claimed.delete()
        Thread.sleep(delayMs)
        val tmp = File(dir, ".res-$id.json.tmp")
        tmp.writeText(answer(asked).put("id", asked.getString("id")).toString())
        tmp.renameTo(File(dir, "res-$id.json"))
        answered++
      }
      Thread.sleep(5)
    }
  }.also { it.start() }

  private fun leftovers(dir: File) = dir.listFiles().orEmpty().map { it.name }.sorted()

  @Test fun tapRunsUndoThroughTheBroker() {
    val dir = tempDir()
    var asked: JSONObject? = null
    val b = broker(dir) { asked = it; JSONObject().put("ok", true).put("outcome", "committed").put("seq", 7) }
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO)
    b.join()
    assertEquals(EvolveRescue.Verdict.Done(true, "committed", null, 7L), verdict)
    assertEquals("undo", asked!!.getString("action"))
    assertTrue(asked!!.getLong("atMs") > 0)
    assertEquals("request and answer both gone", emptyList<String>(), leftovers(dir))
  }

  @Test fun brokerDownWithdrawsTheRequest() {
    val dir = tempDir()
    var clock = 0L
    val verdict = EvolveRescue.run(dir, EvolveRescue.CLEAN, now = { clock }, sleep = { clock += it }, claimWaitMs = 1_000, resultWaitMs = 5_000)
    assertEquals(EvolveRescue.Verdict.BrokerDown, verdict)
    assertEquals("an unclaimed request must not fire later", emptyList<String>(), leftovers(dir))
  }

  @Test fun aSlowActionAfterTheClaimIsWaitedFor() {
    val dir = tempDir()
    val b = broker(dir, delayMs = 300) { JSONObject().put("ok", true).put("outcome", "partial") }
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO, claimWaitMs = 1_000, resultWaitMs = 5_000)
    b.join()
    assertEquals("partial", (verdict as EvolveRescue.Verdict.Done).outcome)
  }

  @Test fun claimedButUnansweredIsStillRunningNotDown() {
    val dir = tempDir()
    var clock = 0L
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO, now = { clock }, sleep = {
      clock += it
      waiting(dir).forEach { r -> r.renameTo(File(dir, "." + r.name.removeSuffix(".json") + ".claimed")) } // claimed, never answered
    }, claimWaitMs = 1_000, resultWaitMs = 2_000)
    assertEquals(EvolveRescue.Verdict.StillRunning, verdict)
  }

  /** The G2 race: a tap and a long-press at once. Both must reach the broker and each must get its own answer. */
  @Test fun twoRequestsAtOnceBothRunAndEachGetsItsOwnAnswer() {
    val dir = tempDir().also { it.mkdirs() }
    val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
    val start = java.util.concurrent.CountDownLatch(1)
    val verdicts = arrayOfNulls<EvolveRescue.Verdict>(2)
    val callers = listOf(EvolveRescue.UNDO, EvolveRescue.CLEAN).mapIndexed { i, action ->
      Thread { start.await(); verdicts[i] = EvolveRescue.run(dir, action, claimWaitMs = 2_000, resultWaitMs = 5_000) }.also { it.start() }
    }
    start.countDown()
    // Wait until both requests are on disk before the broker looks, so neither can be the only one it sees.
    val deadline = System.currentTimeMillis() + 2_000
    while (waiting(dir).size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(2)
    assertEquals("both requests side by side, neither overwritten", 2, waiting(dir).size)
    val b = broker(dir, delayMs = 50, count = 2) { asked ->
      seen += asked.getString("action")
      JSONObject().put("ok", true).put("outcome", if (asked.getString("action") == "clean") "clean" else "committed")
    }
    callers.forEach { it.join() }
    b.join()
    assertEquals(setOf("undo", "clean"), seen.toSet())
    assertEquals(2, seen.size)
    assertEquals("committed", (verdicts[0] as EvolveRescue.Verdict.Done).outcome)
    assertEquals("clean", (verdicts[1] as EvolveRescue.Verdict.Done).outcome)
    assertEquals(emptyList<String>(), leftovers(dir))
  }

  /** A request giving up withdraws its own file only: another caller's waiting request and answer stay put. */
  @Test fun aTimeoutWithdrawsOnlyItsOwnRequest() {
    val dir = tempDir().also { it.mkdirs() }
    File(dir, "req-other.json").writeText("""{"id":"other","action":"clean","atMs":1}""")
    File(dir, "res-someone.json").writeText("""{"id":"someone","ok":true}""")
    var clock = 0L
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO, now = { clock }, sleep = { clock += it },
      claimWaitMs = 1_000, resultWaitMs = 5_000, newId = { "mine" })
    assertEquals(EvolveRescue.Verdict.BrokerDown, verdict)
    assertEquals(listOf("req-other.json", "res-someone.json"), leftovers(dir))
  }

  @Test fun anotherRequestsAnswerIsNeverTakenForOurs() {
    val dir = tempDir().also { it.mkdirs() }
    // An answer under our file name that names someone else (a torn or misplaced write) is not ours.
    File(dir, "res-mine.json").writeText("""{"id":"someone-else","ok":true}""")
    var seen: JSONObject? = null
    val b = broker(dir) { seen = it; JSONObject().put("ok", false).put("code", "EVOLVE_NOTHING_TO_UNDO") }
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO, newId = { "mine" }) as EvolveRescue.Verdict.Done
    b.join()
    assertEquals("mine", seen!!.getString("id"))
    assertEquals("EVOLVE_NOTHING_TO_UNDO", verdict.code)
    assertFalse(verdict.ok)
  }

  @Test fun parsesResultsDefensively() {
    assertNull(EvolveRescue.parseResult(null, "a"))
    assertNull(EvolveRescue.parseResult("{\"id\":\"a\"", "a"))
    assertNull(EvolveRescue.parseResult("{\"id\":\"b\",\"ok\":true}", "a"))
    assertEquals(EvolveRescue.Verdict.Done(true, null, null, null), EvolveRescue.parseResult("{\"id\":\"a\",\"ok\":true,\"seq\":null}", "a"))
    try { EvolveRescue.run(tempDir(), "commit"); fail("only undo and clean") } catch (_: IllegalArgumentException) {}
  }

  @Test fun manifestDeclaresTheTileAndAGuardedLongPress() {
    val android = "http://schemas.android.com/apk/res/android"
    val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
      .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
    fun named(tag: String, name: String): Element? {
      val nodes = manifest.getElementsByTagName(tag)
      return (0 until nodes.length).map { nodes.item(it) as Element }.firstOrNull { it.getAttributeNS(android, "name") == name }
    }
    val tile = named("service", EvolveRescueTileService::class.java.name)!!
    assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.getAttributeNS(android, "permission"))
    assertEquals("android.service.quicksettings.action.QS_TILE",
      (tile.getElementsByTagName("action").item(0) as Element).getAttributeNS(android, "name"))
    val longPress = named("activity", EvolveRescueCleanActivity::class.java.name)!!
    assertEquals("android.service.quicksettings.action.QS_TILE_PREFERENCES",
      (longPress.getElementsByTagName("action").item(0) as Element).getAttributeNS(android, "name"))
    assertEquals("true", longPress.getAttributeNS(android, "excludeFromRecents"))
    // The package's other tile shares this long-press activity: it must check which tile was pressed.
    val source = File("src/main/java/org/agentos/agent/bridge/EvolveRescueTileService.kt").readText()
    assertTrue(source.contains("if (pressed != ComponentName(this, EvolveRescueTileService::class.java))"))
    assertTrue(source.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
  }
}
