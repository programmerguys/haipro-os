// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.agentos.agent.bridge.liveshell.notif.ListenerPort
import org.agentos.agent.bridge.liveshell.notif.NotifAction
import org.agentos.agent.bridge.liveshell.notif.NotifRecord
import org.agentos.agent.bridge.liveshell.notif.NotificationAccess
import org.agentos.agent.bridge.liveshell.notif.NotificationBridgeCore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationOrderTest {
  private var granted = true
  private var beforeGrant: () -> Unit = {}
  private val core = NotificationBridgeCore(object : NotificationAccess {
    override fun permissionGranted(): Boolean {
      beforeGrant()
      return granted
    }
  })
  private val binding = NotificationOrder(core)
  private var effects = 0
  private fun port() = object : ListenerPort {
    override fun open(key: String): Boolean { effects++; return true }
    override fun dismiss(key: String) { effects++ }
    override fun reply(key: String, text: String): Boolean { effects++; return true }
  }
  private val listener = port()
  private fun record(id: Int) = NotifRecord(
    key = "private-key-$id", packageName = "private.package", appLabel = "private app", title = "private title",
    text = "private message", subText = "private subtext", postTime = 1_700_000_000_000L + id,
    category = if (id == 0) "msg" else "private app-defined category",
    channelId = "private channel", groupKey = "private group", groupSummary = false,
    ongoing = id == 0, clearable = id != 0, openable = true, replyable = true,
    actions = listOf(NotifAction("private action", true)),
  )
  private fun attach() = core.attach(listener, listOf(record(1), record(0)))
  private fun order(vararg ids: Int) = JSONObject().put("order", JSONArray(ids.toList()))
  private fun ids(): List<Int> = (core.listActive()["notifications"] as List<*>).map {
    ((it as Map<*, *>)["key"] as String).substringAfterLast('-').toInt()
  }

  @Test fun metadataOnlyEvenWhenAnAppPutsTextInItsCategory() {
    attach()
    val frame = binding.capture()
    val items = frame.facts.getJSONArray("items")
    assertEquals("notifications.order", binding.name)
    assertEquals(1, frame.facts.length())
    assertEquals(2, items.length())
    assertEquals(0, items.getJSONObject(0).getInt("id"))
    assertEquals("msg", items.getJSONObject(0).getString("category"))
    assertEquals(1_700_000_000_000L, items.getJSONObject(0).getLong("time"))
    assertTrue(items.getJSONObject(0).getBoolean("ongoing"))
    assertFalse(items.getJSONObject(0).getBoolean("clearable"))
    assertTrue(items.getJSONObject(1).isNull("category"))
    assertFalse(frame.facts.toString().contains("private"))
    for (i in 0..1) assertEquals(setOf("id", "time", "ongoing", "clearable", "category"),
      items.getJSONObject(i).keys().asSequence().toSet())
  }

  @Test fun rejectSuppressionForgeryCoercionAndEffectsBeforeAccept() {
    attach()
    val frame = binding.capture()
    val bad = listOf("{}", """{"order":0}""", """{"order":[0]}""", """{"order":[0,0]}""",
      """{"order":[0,1,2]}""", """{"order":[-1,0]}""", """{"order":[1,2]}""",
      """{"order":[0,"1"]}""", """{"order":[0,true]}""", """{"order":[0,null]}""",
      """{"order":[0,1.5]}""", """{"order":[0,4294967297]}""", """{"order":[1,0],"open":1}""")
    for (raw in bad) {
      val error = assertThrows(IllegalArgumentException::class.java) { binding.validate(frame, JSONObject(raw)) }
      assertEquals("NOTIF_ORDER_INVALID", error.message)
    }
    val validated = binding.validate(frame, order(1, 0))
    validated.getJSONArray("order").put(0, 0)
    assertThrows(IllegalArgumentException::class.java) {
      binding.publish(frame, validated) { error("mutated output reached accept") }
    }
    assertEquals(listOf(0, 1), ids())
    assertEquals(0, effects)
  }

  @Test fun publicationChangesTheRealListWithoutFeedingBackIntoCapture() {
    attach()
    var inputs = 0
    var ui = 0
    var lockHeld = false
    val stop = binding.listen { inputs++; lockHeld = lockHeld || Thread.holdsLock(core) }
    core.addListener { ui++; lockHeld = lockHeld || Thread.holdsLock(core) }
    val frame = binding.capture()
    val reversed = binding.validate(frame, order(1, 0))
    assertFalse(binding.publish(frame, reversed) { false })
    assertEquals(listOf(0, 1), ids())
    assertEquals(order(0, 1).toString(), binding.effective(frame).toString())
    var accepted = 0
    assertTrue(binding.publish(frame, reversed) { accepted++; true })
    assertEquals(1, accepted)
    assertEquals(listOf(1, 0), ids())
    assertEquals(order(1, 0).toString(), binding.effective(frame).toString())
    assertEquals(frame.epoch, binding.capture().epoch)
    assertEquals(frame.facts.toString(), binding.capture().facts.toString())
    assertEquals(1, ui)
    assertTrue(binding.publish(frame, null) { true })
    assertEquals(listOf(0, 1), ids())
    assertEquals(order(0, 1).toString(), binding.effective(frame).toString())
    assertEquals(2, ui)
    assertEquals(0, inputs)
    core.posted(record(2), listener)
    assertEquals(null, binding.effective(frame))
    assertEquals(1, inputs)
    stop()
    core.removed(record(2).key, listener)
    assertEquals(1, inputs)
    assertEquals(0, effects)
    assertFalse(lockHeld)
  }

  @Test fun postingOrReplacingInvalidatesEvenEqualLengthFramesImmediately() {
    attach()
    val frame = binding.capture()
    assertTrue(binding.publish(frame, order(1, 0)) { true })
    core.posted(record(1).copy(text = "replacement"), listener)
    assertEquals(listOf(1, 0), ids())
    assertEquals("replacement", ((core.listActive()["notifications"] as List<*>).first() as Map<*, *>)["text"])
    assertEquals(null, binding.effective(frame))
    assertFalse(binding.publish(frame, order(1, 0)) { error("stale") })
    val replacement = binding.capture()
    beforeGrant = {
      beforeGrant = {}
      core.removed(record(0).key, listener)
    }
    assertFalse(binding.publish(replacement, order(1, 0)) { error("epoch changed during grant check") })
    assertEquals(listOf(1), ids())
  }

  @Test fun survivingOrderRemainsVisibleUntilTheNextDecisionWithoutKeepingOldContent() {
    core.attach(listener, listOf(record(1), record(2), record(3)))
    val first = binding.capture()
    assertTrue(binding.publish(first, order(2, 1, 0)) { true })
    assertEquals(listOf(1, 2, 3), ids())
    core.posted(record(1), listener)
    assertEquals(listOf(1, 2, 3), ids())
    core.attach(listener, listOf(record(1), record(2), record(3)))
    assertEquals(listOf(1, 2, 3), ids())
    core.posted(record(4), listener)
    assertEquals(listOf(4, 1, 2, 3), ids())
    core.removed(record(2).key, listener)
    assertEquals(listOf(4, 1, 3), ids())
    assertFalse(binding.publish(first, order(0, 1, 2)) { error("stale") })
    val current = binding.capture()
    assertEquals(order(0, 2, 1).toString(), binding.effective(current).toString())
    assertTrue(binding.publish(current, order(1, 2, 0)) { true })
    assertEquals(listOf(3, 1, 4), ids())
    core.detach(listener)
    assertTrue(ids().isEmpty())
  }

  @Test fun disconnectReconnectAndRevocationForgetEveryOrderAndRecord() {
    assertEquals("NOTIF_DISCONNECTED", assertThrows(IllegalStateException::class.java) { binding.capture() }.message)
    attach()
    val frame = binding.capture()
    assertTrue(binding.publish(frame, order(1, 0)) { true })
    core.detach(listener)
    assertEquals(null, binding.effective(frame))
    core.posted(record(2), listener)
    assertTrue(ids().isEmpty())
    core.attach(port(), listOf(record(1), record(0)))
    core.removed(record(1).key, listener)
    assertEquals(listOf(0, 1), ids())
    assertFalse(binding.publish(frame, order(1, 0)) { error("stale listener") })
    val current = binding.capture()
    granted = false
    assertEquals(null, binding.effective(current))
    assertFalse(binding.publish(current, order(1, 0)) { error("revoked") })
    assertEquals("NOTIF_PERMISSION", assertThrows(IllegalStateException::class.java) { binding.capture() }.message)
    granted = true
    assertTrue(ids().isEmpty())
    assertFalse(core.connected)
    assertEquals(0, effects)
  }

  @Test fun emptyFramesAndUnconditionalReset() {
    core.attach(listener, emptyList())
    val empty = binding.capture()
    assertTrue(binding.publish(empty, binding.validate(empty, order())) { true })
    attach()
    val frame = binding.capture()
    assertTrue(binding.publish(frame, order(1, 0)) { true })
    binding.reset()
    val version = core.version
    binding.reset()
    assertEquals(version, core.version)
    assertEquals(listOf(0, 1), ids())
    assertFalse(binding.publish(frame, order(1, 0)) { error("discarded") })
  }

  @Test fun rankingCannotDisplaceVisibleRowsPastTheShadeLimit() {
    val records = (1..25).map { record(it) } + record(26).copy(groupSummary = true) + record(27).copy(title = "", text = "")
    core.attach(listener, records)
    val frame = binding.capture()
    val order = order(*records.indices.reversed().toList().toIntArray())
    val base = ids()
    val verified = binding.validate(frame, order)
    assertTrue(binding.publish(frame, verified) { true })
    assertEquals(ids(), base.indices.map { base[verified.getJSONArray("order").getInt(it)] })
    assertEquals(verified.toString(), binding.effective(frame).toString())
    val visible = ids().filter { it <= 25 }.take(20)
    assertEquals((6..25).toList(), visible)
    assertEquals((1..27).toList(), ids().sorted())
    assertEquals(0, effects)
  }

  @Test fun identityOrderPreservesHiddenRowsAndDoesNotEmitAChange() {
    val records = (1..25).map { record(it) } + record(26).copy(groupSummary = true) + record(27).copy(title = "", text = "")
    core.attach(listener, records)
    val frame = binding.capture()
    val version = core.version
    val before = ids()
    assertTrue(binding.publish(frame, order(*records.indices.toList().toIntArray())) { true })
    assertEquals(before, ids())
    assertEquals(version, core.version)
  }
}
