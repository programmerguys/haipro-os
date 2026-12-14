// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.agentos.agent.bridge.regions.RegionSlots
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real service owner, signed slots, active decision, and restart. Only Hermes is a JVM stand-in. */
class SystemProgramTest {
  @get:Rule val tmp = TemporaryFolder()
  private var now = 1000L
  private var bus = LiveDataBus { now }
  private val programs = mutableListOf<SystemProgram>()
  private fun owner(store: File): SystemProgram {
    val program = SystemProgram(DataResolution(bus), store, { code, raw ->
      val names = JSONObject(raw).getJSONObject("conflicts")
      val choices = JSONObject()
      for (topic in names.keys()) {
        choices.put(topic, when (code) {
          "bad" -> "unknown"
          "fail-on-other" -> if (topic == "other") error("EVALUATION_FAILED") else "app"
          else -> code
        })
      }
      JSONObject().put("choices", choices).toString()
    }, { true }, { true })
    programs.add(program)
    return program
  }
  @After fun finish() { programs.forEach { it.retire() } }

  private fun conflicting() {
    val entries = JSONObject()
    for (name in listOf("origin", "other")) entries.put(name, JSONObject().put("value", "remote").put("at", 990))
    assertTrue(bus.offerBroker(JSONObject().put("schema", LiveDataBus.SCHEMA)
      .put("boot", "independent").put("seq", 1).put("topics", entries).toString()))
    assertNull(bus.set("origin", "\"local\""))
    assertEquals("local", value())
  }
  private fun value() = bus.snapshot().getJSONObject("topics").getJSONObject("origin").getString("value")
  private fun SystemProgram.edit(base: String, code: String, op: String = "apply") =
    call(op, JSONObject().put("base", base).put("source", code))
  private fun SystemProgram.current() = call("read", JSONObject())

  @Test fun realBusValidationRestartAndIndependentUndo() {
    conflicting()
    val dir = tmp.newFolder()
    val a = owner(dir)
    assertEquals("builtin", a.current().getString("revision"))
    assertTrue(a.edit("builtin", "broker", "probe").getBoolean("trialOnly"))
    assertEquals("local", value())
    val active = a.edit("builtin", "broker")
    val rev = active.getString("revision")
    assertTrue(active.getBoolean("verified"))
    assertEquals("remote", value())
    assertThrows(IllegalArgumentException::class.java) { a.edit("builtin", "app") }
    assertThrows(IllegalArgumentException::class.java) { a.edit(rev, "bad") }
    assertEquals("remote", value())
    a.retire()
    assertEquals("local", value())
    bus = LiveDataBus { now }
    conflicting()
    val b = owner(dir)
    b.restore()
    assertTrue(b.current().getBoolean("verified"))
    assertEquals("remote", value())
    val later = b.edit(rev, "app")
    assertEquals("local", value())
    val restored = b.edit(later.getString("revision"), "", "undo")
    assertEquals(rev, restored.getString("revision"))
    assertEquals("remote", value())
    val reset = b.edit(rev, "", "reset")
    assertFalse(reset.getBoolean("active"))
    assertEquals("local", value())
  }

  @Test fun invalidLiveResultRestoresRealPreviousDecision() {
    conflicting()
    val host = owner(tmp.newFolder())
    val previous = host.edit("builtin", "broker").getString("revision")
    val second = host.edit(previous, "fail-on-other").getString("revision")
    assertThrows(IllegalArgumentException::class.java) { host.edit(second, "bad") }
    assertEquals(second, host.current().getString("revision"))
    assertEquals("local", value())
    assertNull(bus.set("other", "\"new\""))
    val deadline = System.nanoTime() + 5_000_000_000L
    var observation: JSONObject
    do {
      observation = host.current()
      if (observation.optInt("rollbacks") > 0 && observation.optBoolean("verified")) break
      Thread.sleep(10)
    } while (System.nanoTime() < deadline)
    assertEquals(previous, observation.getString("revision"))
    assertTrue(observation.getBoolean("verified"))
    assertEquals("remote", value())
    assertEquals("remote", bus.snapshot().getJSONObject("topics").getJSONObject("other").getString("value"))
  }

  @Test fun wrongIdentityOrTamperedUndoCannotBecomeANewSignedProgram() {
    conflicting()
    val dir = tmp.newFolder()
    val host = owner(dir)
    val r1 = host.edit("builtin", "broker").getString("revision")
    val r2 = host.edit(r1, "app").getString("revision")
    val path = File(dir, "undo.json")
    val journal = JSONObject(path.readText())
    val slots = RegionSlots(File(dir, "slots"))
    val checkpoint = journal.getJSONObject(r2)
    assertThrows(IllegalArgumentException::class.java) { slots.predecessor(r1, checkpoint) }
    checkpoint.put("value", "forgery")
    path.writeText(journal.toString())
    assertThrows(IllegalArgumentException::class.java) { host.edit(r2, "", "undo") }
    assertEquals(r2, host.current().getString("revision"))
    path.writeText("{broken")
    assertFalse(host.edit(r2, "", "reset").getBoolean("active"))
    assertEquals("local", value())
  }
}
