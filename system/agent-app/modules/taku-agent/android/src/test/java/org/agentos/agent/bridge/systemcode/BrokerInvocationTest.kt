// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrokerInvocationTest {
  @get:Rule val tmp = TemporaryFolder()
  private val allow = AtomicBoolean(true)
  private val online = AtomicBoolean(true)
  private val listening = AtomicInteger()
  private val programs = mutableListOf<SystemProgram>()
  private val entered = CountDownLatch(1)
  private val resume = CountDownLatch(1)
  private fun arguments(prompt: String = "user secret") = JSONObject().put("prompt", prompt)
    .put("skills", JSONArray(listOf("first", "second"))).put("builtin", JSONObject.NULL)

  private fun host(dir: File = tmp.newFolder()): SystemProgram {
    val owner = SkillHint {
      listening.incrementAndGet()
      val cancel: () -> Unit = { listening.decrementAndGet() }
      cancel
    }
    return SystemProgram(owner, dir, { code, raw ->
      val facts = JSONObject(raw)
      val prompt = facts.getString("prompt")
      if (prompt.startsWith("hold")) {
        entered.countDown()
        check(resume.await(5, TimeUnit.SECONDS))
      }
      val name = when {
        code == "rejected" -> "absent"
        prompt.isEmpty() -> JSONObject.NULL
        prompt == "hold-fail" || code == "bad" -> "absent"
        else -> code
      }
      JSONObject().put("skill", name).toString()
    }, online::get, { allow.get() }).also(programs::add)
  }
  @After fun stop() { resume.countDown(); programs.forEach { it.retire() } }
  private fun SystemProgram.change(base: String, source: String, op: String = "apply") =
    call(op, JSONObject().put("source", source).put("base", base)).getString("revision")
  private fun SystemProgram.status() = call("read", JSONObject())

  @Test fun publicationIsNotAnInvocationAndPrivateInputDoesNotBecomeAStatusOrLedger() {
    val dir = tmp.newFolder()
    val p = host(dir)
    val rev = p.change("builtin", "first")
    assertEquals(1, listening.get())
    assertTrue(p.status().getBoolean("ready"))
    assertFalse(p.status().getBoolean("verified"))
    assertEquals(0, p.status().getInt("evaluations"))
    val test = p.call("probe", JSONObject().put("source","second").put("base",rev).put("facts",arguments()))
    assertEquals("second", test.getJSONObject("output").getString("skill"))
    assertEquals(0, p.status().getInt("evaluations"))
    val answer = p.invoke(arguments())
    assertEquals(rev, answer.getString("revision"))
    assertEquals("first", answer.getJSONObject("output").getString("skill"))
    assertEquals(1, p.status().getInt("evaluations"))
    assertFalse(p.status().toString().contains("user secret"))
    assertFalse(dir.walkTopDown().any { it.isFile && it.readText().contains("user secret") })
    p.retire()
    val cold = host(dir)
    assertTrue(cold.status().getBoolean("ready"))
    assertEquals(rev, cold.invoke(arguments()).getString("revision"))
    cold.change(rev,"","reset")
    assertFalse(cold.status().getBoolean("ready"))
    assertThrows(IllegalStateException::class.java) { cold.invoke(arguments()) }
  }

  @Test fun previousRequestFinishesFromItsOwnBytesEvenAfterItsSlotIsReused() {
    val p = host()
    val first = p.change("builtin", "first")
    val work = FutureTask { p.invoke(arguments("hold")) }
    thread { work.run() }
    assertTrue(entered.await(4, TimeUnit.SECONDS))
    val second = p.change(first, "second")
    val active = p.change(second, "bad")
    assertEquals(active, p.status().getString("revision"))
    resume.countDown()
    assertEquals(first, work.get(3, TimeUnit.SECONDS).getString("revision"))
    assertEquals(0, p.status().getInt("evaluations"))
    assertThrows(IllegalArgumentException::class.java) { p.invoke(arguments()) }
    assertEquals(second, p.status().getString("revision"))
    assertEquals(1, p.status().getInt("rollbacks"))
    assertEquals(second, p.invoke(arguments()).getString("revision"))
  }

  @Test fun recoveryFromBadVersionDoesNotCancelALeasedHealthyPredecessor() {
    val p = host()
    val first = p.change("builtin", "first")
    val work = FutureTask { p.invoke(arguments("hold")) }
    thread { work.run() }
    assertTrue(entered.await(4, TimeUnit.SECONDS))
    p.change(first, "bad")
    assertThrows(IllegalArgumentException::class.java) { p.invoke(arguments()) }
    assertEquals(first, p.status().getString("revision"))
    assertEquals(1, p.status().getInt("rollbacks"))
    resume.countDown()
    assertEquals(first, work.get(3, TimeUnit.SECONDS).getString("revision"))
  }

  @Test fun bindFailureIsNotProgramPoisonAndLostTransportCannotAttestReadiness() {
    val reachable = AtomicBoolean(false)
    val active = AtomicBoolean(false)
    var lost: () -> Unit = {}
    val owner = SkillHint(active::get) { callback ->
      check(reachable.get()) { "BROKER_BIND_FAILED" }
      active.set(true)
      lost = callback
      val close: () -> Unit = { active.set(false) }
      close
    }
    val p = SystemProgram(owner, tmp.newFolder(), { _, _ -> """{"skill":null}""" },
      online::get, { true }).also(programs::add)
    assertEquals("BROKER_BIND_FAILED",assertThrows(IllegalStateException::class.java) {
      p.change("builtin","first")
    }.message)
    reachable.set(true)
    val first = p.change("builtin","first")
    assertTrue(p.status().getBoolean("ready"))
    active.set(false)
    reachable.set(false)
    lost()
    assertFalse(p.status().getBoolean("ready"))
    reachable.set(true)
    val back = p.call("verify", JSONObject())
    assertEquals(first,back.getString("revision"))
    assertTrue(back.getBoolean("ready"))
    assertEquals(0,back.getInt("rollbacks"))
  }

  @Test fun lateFailureCannotQuarantineSuccessor() {
    val p = host()
    val first = p.change("builtin", "first")
    val work = FutureTask { runCatching { p.invoke(arguments("hold-fail")) }.isFailure }
    thread { work.run() }
    assertTrue(entered.await(4, TimeUnit.SECONDS))
    val next = p.change(first, "second")
    resume.countDown()
    assertTrue(work.get(3, TimeUnit.SECONDS))
    assertEquals(next, p.invoke(arguments()).getString("revision"))
    assertEquals(0, p.status().getInt("rollbacks"))
    assertEquals(first, p.change(next,"","undo"))
  }

  @Test fun revokeDuringWorkDiscardsResultWithoutPoisoningVersion() {
    val p = host()
    p.change("builtin", "first")
    val work = FutureTask { runCatching { p.invoke(arguments("hold")) }.exceptionOrNull()?.message }
    thread { work.run() }
    assertTrue(entered.await(4, TimeUnit.SECONDS))
    allow.set(false)
    resume.countDown()
    assertEquals("PERMISSION_DENIED",work.get(3, TimeUnit.SECONDS))
    assertFalse(p.status().getBoolean("ready"))
    assertEquals(0,p.status().getInt("rollbacks"))
  }

  @Test fun malformedRequestsCannotPoisonProgramOrStageForeignSkill() {
    val p = host()
    val rev = p.change("builtin", "first")
    for (bad in listOf(arguments("发".repeat(1366)), arguments().put("builtin","missing"),
      arguments().put("skills", JSONArray(listOf("first","first"))),arguments().put("path","/data"),
      arguments().put("skills",JSONArray().put("bad/path")),arguments().put("prompt",5))) {
      assertThrows(IllegalArgumentException::class.java) { p.invoke(bad) }
    }
    assertThrows(IllegalArgumentException::class.java) { p.change(rev,"rejected") }
    assertEquals(0,p.status().getInt("rollbacks"))
    assertEquals(rev,p.invoke(arguments()).getString("revision"))
    online.set(false)
    assertThrows(IllegalStateException::class.java) { p.invoke(arguments()) }
  }
}
