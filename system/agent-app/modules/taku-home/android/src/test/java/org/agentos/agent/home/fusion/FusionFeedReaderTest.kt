// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import java.io.File
import org.agentos.agent.home.fusion.core.FusionFeedReader
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reader rule and the strict parse, against the shared fixtures in spec/fusion/fixtures/feed. */
class FusionFeedReaderTest {
  private val fixtures: File = generateSequence(File("").absoluteFile) { it.parentFile }
    .map { File(it, "spec/fusion/fixtures/feed") }.first { it.isDirectory }

  private fun snap(seq: Long, boot: String = "b1") = """{"schema":"haipro.fusion-feed/1","seq":$seq,"at":1,"boot":"$boot"}"""

  @Test fun everyFixtureParsesAsItsNameSays() {
    val files = fixtures.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }
    assertTrue("at least 12 fixtures", files.size >= 12)
    for (file in files) {
      val parsed = FusionSnapshot.parse(file.readText())
      // lenient-*: schema-invalid only by keys a newer writer added; readers ignore them.
      if (file.name.startsWith("valid-") || file.name.startsWith("lenient-")) assertNotNull(file.name, parsed)
      else assertNull(file.name, parsed)
    }
  }

  @Test fun theFullFixtureKeepsItsFields() {
    val full = FusionSnapshot.parse(File(fixtures, "valid-full.json").readText())!!
    assertEquals(1287L, full.seq)
    val task = full.tasks!!.single()
    assertEquals(FusionSnapshot.State.Needs, task.state)
    assertEquals("要把修复推送到 PR #148 吗？", task.needs!!.text)
    assertTrue(task.needs!!.options.first().primary)
    assertEquals(FusionSnapshot.Counts(3, 1, 1), full.counts)
    assertEquals(311L, full.sidekey!!.edge)
    assertTrue(full.raw.containsKey("fleet"))
  }

  @Test fun unknownKeysFromANewerWriterAreIgnored() {
    val lenient = FusionSnapshot.parse(File(fixtures, "lenient-unknown-nested-fields.json").readText())!!
    val full = FusionSnapshot.parse(File(fixtures, "valid-full.json").readText())!!
    assertEquals(full.copy(raw = emptyMap()), lenient.copy(raw = emptyMap()))
    assertEquals(full.raw.keys, lenient.raw.keys)
    val head = snap(1).dropLast(1)
    assertEquals(1, FusionSnapshot.parse("$head,\"counts\":{\"running\":1,\"needs\":0,\"done\":0,\"later\":\"x\"}}")!!.counts!!.running)
    assertNull("a missing known key still fails", FusionSnapshot.parse("$head,\"counts\":{\"running\":1,\"needs\":0}}"))
    assertNull("a known key of the wrong type still fails", FusionSnapshot.parse("$head,\"counts\":{\"running\":-1,\"needs\":0,\"done\":0}}"))
  }

  @Test fun anEmptyBrokerSnapshotHasNoSections() {
    val empty = FusionSnapshot.parse(snap(1))!!
    assertNull(empty.tasks)
    assertNull(empty.counts)
    assertTrue(empty.raw.isEmpty())
  }

  @Test fun onlyANewerSeqReplacesTheHeldSnapshot() {
    val follower = FusionFeedReader.Follower()
    assertEquals(-1L, follower.snapshots.value.seq)
    assertTrue(follower.offer(snap(5)))
    assertFalse("same seq", follower.offer(snap(5)))
    assertFalse("older seq", follower.offer(snap(4)))
    assertTrue(follower.offer(snap(6)))
    assertEquals(6L, follower.snapshots.value.seq)
  }

  @Test fun aNewBootRealignsEvenToALowerSeq() {
    val follower = FusionFeedReader.Follower()
    follower.offer(snap(900, "old"))
    assertTrue("broker restarted: its seq started again", follower.offer(snap(1, "new")))
    assertEquals("new", follower.snapshots.value.boot)
    assertFalse(follower.offer(snap(1, "new")))
    assertTrue(follower.offer(snap(2, "new")))
  }

  @Test fun garbageNeverReplacesAndNeverThrows() {
    val follower = FusionFeedReader.Follower()
    follower.offer(snap(3))
    for (bad in listOf(null, "", "{", "[]", "null", """{"schema":"x","seq":9,"at":1,"boot":"b1"}""", "x".repeat(300_000)))
      assertFalse(follower.offer(bad))
    assertEquals(3L, follower.snapshots.value.seq)
  }
}
