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

  /** A broker thread that claims the request like the real one (rename) and answers after [delayMs]. */
  private fun broker(dir: File, delayMs: Long = 0, answer: (JSONObject) -> JSONObject): Thread = Thread {
    val request = File(dir, "request.json")
    val claimed = File(dir, ".request.claimed")
    val deadline = System.currentTimeMillis() + 5_000
    while (System.currentTimeMillis() < deadline) {
      if (request.isFile && request.renameTo(claimed)) {
        val asked = JSONObject(claimed.readText())
        claimed.delete()
        Thread.sleep(delayMs)
        val tmp = File(dir, ".result.json.tmp")
        tmp.writeText(answer(asked).put("id", asked.getString("id")).toString())
        tmp.renameTo(File(dir, "result.json"))
        return@Thread
      }
      Thread.sleep(5)
    }
  }.also { it.start() }

  @Test fun tapRunsUndoThroughTheBroker() {
    val dir = tempDir()
    var asked: JSONObject? = null
    val b = broker(dir) { asked = it; JSONObject().put("ok", true).put("outcome", "committed").put("seq", 7) }
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO)
    b.join()
    assertEquals(EvolveRescue.Verdict.Done(true, "committed", null, 7L), verdict)
    assertEquals("undo", asked!!.getString("action"))
    assertTrue(asked!!.getLong("atMs") > 0)
    assertFalse("result consumed", File(dir, "result.json").exists())
    assertFalse(File(dir, "request.json").exists())
  }

  @Test fun brokerDownWithdrawsTheRequest() {
    val dir = tempDir()
    var clock = 0L
    val verdict = EvolveRescue.run(dir, EvolveRescue.CLEAN, now = { clock }, sleep = { clock += it }, claimWaitMs = 1_000, resultWaitMs = 5_000)
    assertEquals(EvolveRescue.Verdict.BrokerDown, verdict)
    assertFalse("an unclaimed request must not fire later", File(dir, "request.json").exists())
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
      File(dir, "request.json").renameTo(File(dir, ".request.claimed")) // claimed, never answered
    }, claimWaitMs = 1_000, resultWaitMs = 2_000)
    assertEquals(EvolveRescue.Verdict.StillRunning, verdict)
  }

  @Test fun anOldUnclaimedRequestIsReplacedAndOthersResultsIgnored() {
    val dir = tempDir().also { it.mkdirs() }
    File(dir, "request.json").writeText("""{"id":"old","action":"clean","atMs":1}""")
    File(dir, "result.json").writeText("""{"id":"someone-else","ok":true}""")
    var seen: JSONObject? = null
    val b = broker(dir) { seen = it; JSONObject().put("ok", false).put("code", "EVOLVE_NOTHING_TO_UNDO") }
    val verdict = EvolveRescue.run(dir, EvolveRescue.UNDO) as EvolveRescue.Verdict.Done
    b.join()
    assertEquals("undo", seen!!.getString("action"))
    assertNotEquals("old", seen!!.getString("id"))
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
