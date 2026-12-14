// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.agentos.agent.bridge.liveshell.notif.ListenerPort
import org.agentos.agent.bridge.liveshell.notif.NotifRecord
import org.agentos.agent.bridge.liveshell.notif.NotificationAccess
import org.agentos.agent.bridge.liveshell.notif.NotificationBridgeCore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PreparedOwnersTest {
  private var now = 100L
  private var granted = true
  private var grantCalls = 0
  private val bus = LiveDataBus { now }
  private val core = NotificationBridgeCore(object : NotificationAccess {
    override fun permissionGranted(): Boolean {
      grantCalls++
      return granted
    }
  })
  private val port = object : ListenerPort {
    override fun open(key: String) = error("no action")
    override fun dismiss(key: String) = error("no action")
    override fun reply(key: String, text: String) = error("no action")
  }
  private val order = NotificationOrder(core)
  private val merge = DataResolution(bus)

  private fun record(time: Long) = NotifRecord(time.toString(), "example", null, "notice",
    null, null, time, null, null, null, false, false, true, false, false)

  @Before fun setup() {
    core.attach(port, listOf(record(1), record(2)))
    assertTrue(bus.offerBroker("""{"schema":"haipro.live-data/1","seq":1,
      "topics":{"x":{"value":"remote","at":90,"ttlMs":30}}}"""))
    assertNull(bus.set("x", "\"local\""))
  }

  private fun visible(): Pair<String, String> {
    val row = (core.listActive()["notifications"] as List<*>).first() as Map<*, *>
    return bus.snapshot().getJSONObject("topics").getJSONObject("x").getString("value") to row["key"].toString()
  }

  private fun resolution() = merge.prepare(merge.capture(), JSONObject("""{"choices":{"x":"broker"}}"""))
  private fun reversed() = order.prepare(order.capture(), JSONObject("""{"order":[1,0]}"""))

  @Test fun prepareFreezesDecisionsAndBothOwnersDeferObservation() {
    val events = mutableListOf<Pair<String, String>>()
    var ownerLockInCallback = false
    val observe: () -> Unit = {
      ownerLockInCallback = ownerLockInCallback || Thread.holdsLock(bus) || Thread.holdsLock(core)
      events += visible()
    }
    core.addListener(observe)
    bus.onResolutionChanged = observe
    val data = JSONObject("""{"choices":{"x":"broker"}}""")
    val ids = JSONObject("""{"order":[1,0]}""")
    val one = merge.prepare(merge.capture(), data)
    val two = order.prepare(order.capture(), ids)
    assertSame(bus, one.monitor)
    assertSame(core, two.monitor)
    data.getJSONObject("choices").put("x", "app")
    ids.getJSONArray("order").put(0, 0)
    assertEquals("local" to "2", visible())
    assertTrue(events.isEmpty())
    val calls = grantCalls
    synchronized(one.monitor) {
      synchronized(two.monitor) {
        assertTrue(one.validLocked() && two.validLocked())
        one.installLocked()
        two.installLocked()
        assertEquals(calls, grantCalls)
        assertTrue(events.isEmpty())
      }
    }
    one.notifyChanged()
    two.notifyChanged()
    assertFalse(ownerLockInCallback)
    assertEquals(List(2) { "remote" to "1" }, events)
    assertTrue(resolution().commit { true })
    assertTrue(reversed().commit { true })
    assertEquals(2, events.size)
  }

  @Test fun preparedValueCannotCrossTtlWriterOrClockChanges() {
    val late = resolution()
    now = 120L
    assertFalse(late.commit { error("expired") })
    now = 101L
    val earlier = resolution()
    now = 100L
    assertFalse(earlier.commit { error("wall-clock rewind") })
    val replaced = resolution()
    assertNull(bus.set("x", "\"new\""))
    assertFalse(replaced.commit { error("changed input") })
    assertEquals("new" to "2", visible())
  }

  @Test fun preparedOrderCannotCrossDisconnectOrObservedGrantRevocation() {
    val pending = reversed()
    core.detach(port)
    core.attach(port, listOf(record(1), record(2)))
    assertFalse(pending.commit { error("reattached") })
    val revoked = reversed()
    granted = false
    assertFalse(core.listActive()["permissionGranted"] as Boolean)
    assertFalse(revoked.commit { error("revoked") })
    assertFalse(core.connected)
  }

  @Test fun competingProjectionsOnTheSameInputCannotOverrideLaterWork() {
    val data = resolution()
    val ids = reversed()
    assertTrue(resolution().commit { true })
    assertTrue(reversed().commit { true })
    assertFalse(data.commit { error("superseded") })
    assertFalse(ids.commit { error("superseded") })
    assertEquals("remote" to "1", visible())
  }

  @Test fun resetRequiresNoGrantAndInvalidatesEveryPendingProjectionWithoutErasingFacts() {
    val facts = bus.localJson()
    assertTrue(resolution().commit { true })
    assertTrue(reversed().commit { true })
    val data = resolution()
    val ids = reversed()
    val calls = grantCalls
    granted = false
    assertTrue(merge.prepareReset().commit { true })
    assertTrue(order.prepareReset().commit { true })
    assertEquals(calls, grantCalls)
    assertFalse(data.commit { error("reset input") })
    assertFalse(ids.commit { error("reset order") })
    granted = true
    assertEquals("local" to "2", visible())
    assertEquals(facts, bus.localJson())
    assertNull(bus.expiryDelay())
  }
}
