// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DataResolutionTest {
  private var now = 1000L
  private val bus = LiveDataBus { now }
  private val owner = DataResolution(bus)
  private fun write(seq: Int = 1, at: Long = 950, ttl: Long = 0, boot: String = "a") = bus.offerBroker(
    """{"schema":"haipro.live-data/1","seq":$seq,"boot":"$boot","topics":{"x":{"value":"remote-secret","source":"app","at":$at,"ttlMs":$ttl},"other":{"value":7,"at":950}}}""")
  private fun setup(at: Long = 950, ttl: Long = 0, localTtl: Long = 0): InputFrame {
    assertTrue(write(at = at, ttl = ttl))
    assertNull(bus.set("x", "\"local-secret\"", localTtl))
    return owner.capture()
  }
  private fun result(writer: String = "broker") = JSONObject("""{"choices":{"x":"$writer"}}""")
  private fun current() = bus.snapshot().getJSONObject("topics").optJSONObject("x")?.getString("value")

  @Test fun exposesOnlyConflictingNamesAndTimingFromRealOwners() {
    val frame = setup(ttl = 250, localTtl = 400)
    val facts = frame.facts.toString()
    assertEquals("livedata.resolve", owner.name)
    assertFalse(facts.contains("secret") || facts.contains("source") || facts.contains("value") || facts.contains("other"))
    val conflicts = frame.facts.getJSONObject("conflicts")
    assertEquals(1, conflicts.length())
    assertEquals(950L, conflicts.getJSONObject("x").getJSONObject("broker").getLong("at"))
    assertEquals(400L, conflicts.getJSONObject("x").getJSONObject("app").getLong("ttlMs"))
    val raw = bus.localJson()
    val selection = owner.validate(frame, result())
    assertTrue(owner.publish(frame, selection) { true })
    assertEquals("remote-secret", current())
    assertEquals(raw, bus.localJson())
    assertEquals(facts, owner.capture().facts.toString())
    assertTrue(owner.publish(frame, null) { true })
    assertEquals("local-secret", current())
  }

  @Test fun eitherWriterCanWinAndOmittedChoicesKeepDefault() {
    val frame = setup(at = 1100)
    assertEquals("remote-secret", current())
    assertTrue(owner.publish(frame, owner.validate(frame, result("app"))) { true })
    assertEquals("local-secret", current())
    assertTrue(owner.publish(frame, owner.validate(frame, JSONObject("""{"choices":{}}"""))) { true })
    assertEquals("remote-secret", current())
    assertTrue(write(2, at = now))
    assertEquals("local-secret", current())
  }

  @Test fun effectiveReadsTheActualMergedOwnersIncludingDefaultsAndRejectsStaleFrames() {
    setup(ttl = 60)
    assertNull(bus.set("other", "8"))
    val frame = owner.capture()
    fun actual() = owner.effective(frame)!!.getJSONObject("choices")
    assertEquals("app", actual().getString("x"))
    assertTrue(owner.publish(frame, result()) { true })
    assertEquals("remote-secret", current())
    assertEquals("app", bus.snapshot().getJSONObject("topics").getJSONObject("x").getString("source"))
    assertEquals("broker", actual().getString("x"))
    assertEquals("app", actual().getString("other"))
    assertFalse(actual().toString().contains("secret"))
    assertTrue(owner.publish(frame, null) { true })
    assertEquals("app", actual().getString("x"))
    now += 10
    assertNull(owner.effective(frame))
    val afterExpiry = owner.capture()
    assertEquals(setOf("other"), owner.effective(afterExpiry)!!.getJSONObject("choices").keys().asSequence().toSet())
    assertNull(bus.set("other", "9"))
    assertNull(owner.effective(afterExpiry))
  }

  @Test fun identicalEntriesAreDistinguishedByOwnership() {
    val frame = setup(at = now)
    assertNull(bus.set("x", "\"remote-secret\""))
    assertNull(owner.effective(frame))
    val fresh = owner.capture()
    assertTrue(owner.publish(fresh, result()) { true })
    assertEquals("broker", owner.effective(fresh)!!.getJSONObject("choices").getString("x"))
  }

  @Test fun rejectsUnknownNonconflictingFabricatedOrMutableChoices() {
    val frame = setup()
    for (bad in listOf("{}", """{"choices":[]}""", """{"choices":{"x":"clear"}}""",
      """{"choices":{"x":true}}""", """{"choices":{"x":null}}""", """{"choices":{"other":"broker"}}""",
      """{"choices":{"x":{"ttlMs":2000}}}""", """{"choices":{"x":"app"},"value":"fake"}""")) {
      val failure = assertThrows(IllegalArgumentException::class.java) { owner.validate(frame, JSONObject(bad)) }
      assertEquals("LIVEDATA_RESOLUTION_INVALID", failure.message)
    }
    val candidate = owner.validate(frame, result())
    candidate.getJSONObject("choices").put("x", "changed")
    assertThrows(IllegalArgumentException::class.java) { owner.publish(frame, candidate) { error("bad accept") } }
    frame.facts.getJSONObject("conflicts").put("other", JSONObject())
    assertFalse(owner.publish(frame, JSONObject("""{"choices":{"other":"app"}}""")) { error("bad accept") })
    assertEquals("local-secret", current())
  }

  @Test fun publishesUnderOwnerLockOnceAndNeverFeedsOutputBackAsInput() {
    val frame = setup()
    var accepts = 0
    var outputs = 0
    var inputs = 0
    val stop = owner.listen { assertFalse(Thread.holdsLock(bus)); inputs++ }
    bus.onResolutionChanged = { assertFalse(Thread.holdsLock(bus)); outputs++ }
    assertFalse(owner.publish(frame, result()) { assertTrue(Thread.holdsLock(bus)); accepts++; false })
    assertEquals("local-secret", current())
    assertTrue(owner.publish(frame, result()) { assertTrue(Thread.holdsLock(bus)); accepts++; true })
    assertEquals(2, accepts)
    assertEquals(1, outputs)
    assertEquals(0, inputs)
    assertFalse(write(1))
    assertEquals(0, inputs)
    assertEquals("remote-secret", current())
    assertNull(bus.set("x", "\"new\""))
    assertEquals(1, inputs)
    assertEquals("new", current())
    assertFalse(owner.publish(frame, result()) { error("stale accept") })
    stop()
    assertTrue(write(2))
    assertEquals(1, inputs)
  }

  @Test fun rejectsResponsesArrivingAfterExpiryEvenWithoutANewWrite() {
    val frame = setup(ttl = 60)
    assertTrue(owner.publish(frame, result()) { true })
    assertEquals(10L, bus.expiryDelay())
    assertEquals("remote-secret", current())
    now += 10
    assertEquals("local-secret", current())
    assertFalse(owner.publish(frame, result()) { error("expired accept") })
    var expired = 0
    owner.listen { expired++ }
    assertTrue(bus.expireResolution())
    assertFalse(bus.expireResolution())
    assertEquals(1, expired)
    assertNull(bus.expiryDelay())
    assertEquals(0, owner.capture().facts.getJSONObject("conflicts").length())
    assertFalse(owner.publish(frame, null) { error("stale reset") })
  }

  @Test fun anEmptyChoiceCanStillDependOnTheConflictCount() {
    val frame = setup(localTtl = 20)
    val empty = owner.validate(frame, JSONObject("""{"choices":{}}"""))
    assertTrue(owner.publish(frame, empty) { true })
    assertEquals(20L, bus.expiryDelay())
    now += 20
    assertEquals("remote-secret", current())
    val fresh = owner.capture()
    assertNotEquals(frame.epoch, fresh.epoch)
    assertEquals(0, fresh.facts.getJSONObject("conflicts").length())
    assertFalse(bus.expireResolution())
  }

  @Test fun brokerClearAndBootChangeCannotResurrectSelectedData() {
    val frame = setup()
    assertTrue(owner.publish(frame, result()) { true })
    assertTrue(bus.offerBroker("""{"schema":"haipro.live-data/1","seq":2,"boot":"a","topics":{}}"""))
    assertEquals("local-secret", current())
    assertFalse(owner.publish(frame, result()) { error("withdrawn accept") })
    assertTrue(write(0, boot = "b"))
    assertEquals("local-secret", current())
    val next = owner.capture()
    assertTrue(owner.publish(next, result()) { true })
    owner.reset()
    owner.reset()
    assertFalse(owner.publish(next, result()) { error("old program") })
    assertEquals("local-secret", current())
  }

  @Test fun writerRemovalWhileEvaluatorIsInFlightNeverCallsAccept() {
    val ready = CountDownLatch(1)
    val resume = CountDownLatch(1)
    var outcome: Boolean? = null
    var accepts = 0
    setup(at = 1100)
    val worker = thread {
      val frame = owner.capture()
      val selection = owner.validate(frame, result("app"))
      ready.countDown()
      if (resume.await(3, TimeUnit.SECONDS)) outcome = owner.publish(frame, selection) { accepts++; true }
    }
    assertTrue(ready.await(3, TimeUnit.SECONDS))
    assertNull(bus.set("x", null))
    resume.countDown()
    worker.join(3000)
    assertEquals(false, outcome)
    assertEquals(0, accepts)
    assertEquals("remote-secret", current())
  }

  @Test fun unrelatedAndIdenticalWritesNeverExposeTheDefaultWhileRecalculationIsBlocked() {
    val initial = setup()
    assertTrue(owner.publish(initial, result()) { true })
    val ready = CountDownLatch(1)
    val resume = CountDownLatch(1)
    var stale: Boolean? = null
    var accepted = false
    val worker = thread {
      val frame = owner.capture()
      val next = owner.validate(frame, result("app"))
      ready.countDown()
      if (resume.await(3, TimeUnit.SECONDS)) stale = owner.publish(frame, next) { accepted = true; true }
    }
    val observed = mutableListOf<String?>()
    val stop = owner.listen { observed.add(current()) }
    try {
      assertTrue(ready.await(3, TimeUnit.SECONDS))
      assertNull(bus.set("unrelated", "123"))
      assertTrue(write(2))
      assertNull(bus.set("x", "\"local-secret\""))
      now++
      assertNull(bus.set("x", "\"local-secret\""))
      assertNull(bus.set("unrelated", null))
      assertEquals(List(5) { "remote-secret" }, observed)
      assertNull(owner.effective(initial))
      val pending = owner.capture()
      assertEquals(initial.epoch + 5, pending.epoch)
      assertEquals("broker", owner.effective(pending)!!.getJSONObject("choices").getString("x"))
    } finally {
      stop()
      resume.countDown()
      worker.join(3000)
    }
    assertEquals(false, stale)
    assertFalse(accepted)
    assertEquals("remote-secret", current())
    assertTrue(owner.publish(owner.capture(), result("app")) { true })
    assertEquals("local-secret", current())
  }

  @Test fun unrelatedExpiryRemovalAndReadditionKeepOnlyUnchangedWinners() {
    setup(ttl = 150)
    assertNull(bus.set("other", "8", ttlMs = 10))
    val both = JSONObject("""{"choices":{"x":"broker","other":"broker"}}""")
    assertTrue(owner.publish(owner.capture(), both) { true })
    fun other() = bus.snapshot().getJSONObject("topics").getJSONObject("other").getInt("value")
    assertEquals(7, other())
    assertEquals(10L, bus.expiryDelay())
    now += 10
    assertEquals("remote-secret", current()) // before the timer runs
    assertTrue(bus.expireResolution())
    assertEquals(90L, bus.expiryDelay())
    assertEquals("remote-secret", current())
    var rescheduled = 0
    bus.onExpiryChanged = { assertFalse(Thread.holdsLock(bus)); rescheduled++ }
    assertNull(bus.set("other", "8", ttlMs = 10))
    assertEquals(8, other()) // the old choice must not resurrect on an identical re-add
    assertEquals(10L, bus.expiryDelay())
    assertNull(bus.set("other", null))
    assertEquals(2, rescheduled)
    assertEquals(90L, bus.expiryDelay())
    assertEquals("remote-secret", current())
    now += 90
    assertEquals("local-secret", current())
  }

  @Test fun reparsedStructuredBrokerValuesSurviveOnlyUntilARealChange() {
    fun broker(seq: Int, objectText: String, label: String = "agent", boot: String = "one") =
      bus.offerBroker("""{"schema":"haipro.live-data/1","seq":$seq,"boot":"$boot","topics":{
        "x":{"value":$objectText,"at":950,"source":"$label"},"other":{"value":$seq,"at":900}}}""")
    val original = """{"a":[1,{"k":null}],"b":true}"""
    val reordered = """{"b":true,"a":[1,{"k":null}]}"""
    assertTrue(broker(1, original))
    assertNull(bus.set("x", "\"local\""))
    assertTrue(owner.publish(owner.capture(), result()) { true })
    assertTrue(broker(2, reordered))
    assertEquals("broker", owner.effective(owner.capture())!!.getJSONObject("choices").getString("x"))
    assertTrue(broker(3, original.replace("null", "false")))
    assertEquals("local", current())
    assertTrue(broker(4, original))
    assertEquals("local", current())
    assertTrue(owner.publish(owner.capture(), result()) { true })
    assertTrue(broker(5, original, label = "another"))
    assertEquals("local", current())
    assertTrue(owner.publish(owner.capture(), result()) { true })
    assertTrue(broker(0, original, label = "another", boot = "two"))
    assertEquals("local", current())
  }
}
