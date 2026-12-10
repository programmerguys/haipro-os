// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import java.io.File
import java.nio.file.Files
import org.agentos.agent.bridge.liveos.LiveOsHost
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FusionInstallerTest {
  private lateinit var dir: File

  @Before fun setUp() {
    LiveOsHost.resetForTest()
    LiveOsHost.log = { _, _ -> }
    dir = Files.createTempDirectory("fusion-feed").toFile()
  }

  @After fun tearDown() {
    LiveOsHost.resetForTest()
    dir.deleteRecursively()
  }

  private fun write(seq: Long, boot: String = "b1") =
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":$seq,"at":1,"boot":"$boot"}""")

  @Test fun registersTheThreeCalls() {
    FusionInstaller.register(FusionInstaller.FeedFile(dir)) { JSONObject().put("ok", true).put("overApp", "system") }
    assertTrue(LiveOsHost.names().containsAll(FusionInstaller.CALLS))
    assertEquals(JSONObject.NULL, JSONObject(LiveOsHost.call(FusionInstaller.READ, "{}")).get("snapshot"))
    write(3)
    assertEquals(3, JSONObject(LiveOsHost.call(FusionInstaller.READ, "{}")).getJSONObject("snapshot").getInt("seq"))
    assertEquals("system", JSONObject(LiveOsHost.call(FusionInstaller.APPEARANCE, "{}")).getString("overApp"))
  }

  @Test fun waitReturnsAtOnceForANewerSeqOrAnotherBoot() {
    val feed = FusionInstaller.FeedFile(dir)
    write(5)
    val newer = feed.waitCall(JSONObject().put("afterSeq", 4).put("timeoutMs", 5000))
    assertFalse(newer.getBoolean("timedOut"))
    assertEquals(5, newer.getJSONObject("snapshot").getInt("seq"))
    val rebooted = feed.waitCall(JSONObject().put("afterSeq", 900).put("boot", "old").put("timeoutMs", 5000))
    assertFalse("a restarted broker answers at once", rebooted.getBoolean("timedOut"))
  }

  @Test fun waitTimesOutWithTheCurrentSnapshot() {
    val feed = FusionInstaller.FeedFile(dir)
    write(5)
    val started = System.nanoTime()
    val answer = feed.waitCall(JSONObject().put("afterSeq", 5).put("timeoutMs", 150))
    assertTrue(answer.getBoolean("timedOut"))
    assertEquals(5, answer.getJSONObject("snapshot").getInt("seq"))
    assertTrue((System.nanoTime() - started) / 1_000_000 < 3000)
  }

  @Test fun aChangeWakesAWaiter() {
    val feed = FusionInstaller.FeedFile(dir)
    write(1)
    val writer = Thread {
      Thread.sleep(100)
      write(2)
      feed.changed()
    }
    writer.start()
    val answer = feed.waitCall(JSONObject().put("afterSeq", 1).put("timeoutMs", 10_000))
    writer.join()
    assertFalse(answer.getBoolean("timedOut"))
    assertEquals(2, answer.getJSONObject("snapshot").getInt("seq"))
  }

  @Test fun anAbsentOrBrokenFileIsNull() {
    val feed = FusionInstaller.FeedFile(File(dir, "missing"))
    assertEquals(null, feed.read())
    File(dir, "feed.json").writeText("{")
    assertEquals(null, FusionInstaller.FeedFile(dir).read())
  }
}
