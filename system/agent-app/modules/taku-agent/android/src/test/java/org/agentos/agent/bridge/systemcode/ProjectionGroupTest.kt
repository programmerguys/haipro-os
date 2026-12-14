// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.agentos.agent.bridge.hotbundle.HotBundleManifest
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.agentos.agent.bridge.liveshell.notif.ListenerPort
import org.agentos.agent.bridge.liveshell.notif.NotifRecord
import org.agentos.agent.bridge.liveshell.notif.NotificationAccess
import org.agentos.agent.bridge.liveshell.notif.NotificationBridgeCore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real service locks, signed slots and persisted authority, independent of Android UI and JNI. */
class ProjectionGroupTest {
  @get:Rule val temp = TemporaryFolder()
  private var now = 100L
  private var authorized = true
  private val bus = LiveDataBus { now }
  private val core = NotificationBridgeCore(object : NotificationAccess {
    override fun permissionGranted() = authorized
  })
  private val port = object : ListenerPort {
    override fun open(key: String) = error("no action")
    override fun dismiss(key: String) = error("no action")
    override fun reply(key: String, text: String) = error("no action")
  }
  private val order = NotificationOrder(core)
  private val data = DataResolution(bus)
  private val group = ProjectionGroup(listOf(order, data))
  private val active = mutableListOf<SystemProgram>()
  private val registry = ProgramClaims()
  private val entered = CountDownLatch(1)
  private val finish = CountDownLatch(1)
  private val names = setOf(order.name,data.name)
  private fun record(time: Long) = NotifRecord(time.toString(), "test", null, null, null, null, time,
    null, null, null, false, false, true, false, false)
  @Before fun init() {
    core.attach(port, listOf(record(1), record(2)))
    assertTrue(bus.offerBroker("""{"schema":"haipro.live-data/1","seq":1,"topics":{"x":{"value":"other","at":90}}}"""))
    assertNull(bus.set("x", "\"mine\""))
  }
  @After fun close() { finish.countDown(); active.forEach { it.retire() } }

  private fun evaluate(source: String, input: String): String {
    val facts = JSONObject(input)
    if (source == "delayed") {
      entered.countDown()
      check(finish.await(4, TimeUnit.SECONDS))
    }
    val size = facts.getJSONObject(order.name).getJSONArray("items").length()
    val indices = (0 until size).toList()
    val invalid = source == "broken" || source == "trial" && size > 2
    val secondary = source == "trial"
    return JSONObject().put(order.name, JSONObject().put("order", JSONArray(if (secondary) indices else indices.reversed())))
      .put(data.name, JSONObject().put("choices", JSONObject().put("x",
        if (invalid) "missing" else if (secondary) "app" else "broker"))).toString()
  }

  private fun host(binding: SystemBinding = group, claims: ProgramClaims = registry): SystemProgram =
    SystemProgram(binding, File(temp.root,binding.name), ::evaluate, { true }, { true }, claims=claims)
      .also { active += it }

  private fun SystemProgram.read() = call("read",JSONObject())
  private fun SystemProgram.edit(version: JSONObject, code: String = "", method: String = "apply") =
    call(method, JSONObject().put("base", version.getString("revision"))
      .put("activation", version.getString("activation")).put("source", code))
  private fun visible(): String {
    val first = (core.listActive()["notifications"] as List<*>).first() as Map<*, *>
    return bus.snapshot().getJSONObject("topics").getJSONObject("x").getString("value") + "/" + first["key"]
  }

  @Test fun callbacksObserveWholeDecisionAndUndoWithoutTouchingTheFacts() {
    val pair = host()
    val events = CopyOnWriteArrayList<String>()
    val record: () -> Unit = { events.add(visible()); Unit }
    bus.onResolutionChanged = record
    core.addListener(record)
    val prior = pair.read()
    assertEquals("mine/2", visible())
    pair.edit(prior, "switch", "probe")
    assertTrue(events.isEmpty())
    val applied = pair.edit(prior, "switch")
    assertTrue(applied.getBoolean("verified"))
    assertEquals(listOf("other/1","other/1"),events)
    assertEquals("OWNER_IN_USE", assertThrows(IllegalStateException::class.java) { host(data).read() }.message)
    assertEquals("OWNER_IN_USE", assertThrows(IllegalStateException::class.java) { host(order).read() }.message)
    val undone = pair.edit(applied,method="undo")
    assertFalse(undone.getBoolean("active"))
    assertEquals(listOf("other/1","other/1","mine/2","mine/2"),events)
    assertTrue(registry.linked().isEmpty())
    assertFalse(host(data).read().getBoolean("active"))
    assertFalse(host(order).read().getBoolean("active"))
  }

  @Test fun failedPreflightPreservesThePairAndOldActivationCannotUndoRecovery() {
    val pair = host()
    val a = pair.edit(pair.read(),"switch")
    val b = pair.edit(a,"trial")
    assertThrows(IllegalArgumentException::class.java) { pair.edit(b,"broken") }
    assertEquals("mine/2", visible())
    core.posted(record(3))
    val timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
    var recovered: JSONObject
    do {
      recovered = pair.read()
      if (recovered.getInt("rollbacks") == 1 && recovered.getBoolean("verified")) break
      Thread.sleep(10)
    } while (System.nanoTime() < timeout)
    assertEquals(a.getString("revision"),recovered.getString("revision"))
    assertNotEquals(a.getString("activation"),recovered.getString("activation"))
    assertEquals("other/1",visible())
    assertEquals("STALE_ACTIVATION",assertThrows(IllegalArgumentException::class.java) {
      pair.edit(a,method="undo")
    }.message)
    assertFalse(pair.edit(recovered,method="undo").getBoolean("active"))
    assertEquals("mine/3",visible())
  }

  @Test fun restoreReservesWholeSetBeforeEitherServiceCanWrite() {
    val p = host()
    val a = p.edit(p.read(),"switch")
    p.retire()
    val (claims, stored) = ProgramClaims.recover(temp.root,names)
    assertEquals(listOf(group.name),stored)
    assertEquals("OWNER_IN_USE",assertThrows(IllegalStateException::class.java) { host(data,claims).read() }.message)
    val q = host(ProjectionGroup(listOf(data,order)),claims)
    val active = q.read()
    assertEquals("other/1",visible())
    assertEquals(a.getString("revision"),active.getString("revision"))
    assertNotEquals(a.getString("activation"),active.getString("activation"))
    assertTrue(active.getBoolean("verified"))
    q.edit(active,method="reset")
    assertTrue(ProgramClaims.recover(temp.root,names).second.isEmpty())
  }

  @Test fun writerDoesNotHoldEitherConsumerLockAndStaleInputCannotLeakOneHalf() {
    val pair = host()
    val original = pair.read()
    val job = FutureTask { runCatching { pair.edit(original,"delayed") }.exceptionOrNull()?.message }
    thread { job.run() }
    assertTrue(entered.await(3,TimeUnit.SECONDS))
    try {
      assertEquals("OWNER_IN_USE",assertThrows(IllegalStateException::class.java) { host(data).read() }.message)
      assertNull(bus.set("x","\"updated\""))
      assertEquals("updated/2",visible())
    } finally { finish.countDown() }
    assertEquals("INPUT_CHANGED",job.get(3,TimeUnit.SECONDS))
    assertEquals("updated/2", visible())
    assertFalse(host(data).read().getBoolean("active"))
  }

  @Test fun noCallbackOrInstallationOnFinalRejection() {
    val frame = group.capture()
    val output = group.validate(frame,JSONObject(evaluate("switch",frame.facts.toString())))
    var calls = 0
    bus.onResolutionChanged = { calls++ }
    core.addListener { calls++ }
    assertFalse(group.publish(frame,output) { false })
    assertEquals(0,calls)
    assertEquals("mine/2",visible())
    assertThrows(IllegalArgumentException::class.java) { group.validate(frame, JSONObject()) }
    assertThrows(IllegalArgumentException::class.java) { ProjectionGroup(listOf(data,data)) }
    assertTrue(group.publish(frame,output) { true })
    assertEquals("other/1",visible())
  }

  @Test fun anInactiveUnavailableGroupDoesNotHoldItsAvailableSibling() {
    authorized = false
    val empty = host().call("verify", JSONObject())
    assertFalse(empty.getBoolean("active"))
    assertFalse(empty.getBoolean("available"))
    assertTrue(registry.linked().isEmpty())
    assertTrue(host(data).read().getBoolean("available"))
  }

  @Test fun damagedLinkedLedgerBlocksOnlyItsWriteSet() {
    val p = host()
    p.edit(p.read(),"switch")
    p.retire()
    val slotDir = File(temp.root,group.name + "/slots")
    val key = File(slotDir,"region.ed25519")
    assertTrue(key.delete())
    val (recovered,live) = ProgramClaims.recover(temp.root, names + SkillHint.TARGET)
    assertTrue(live.isEmpty())
    assertEquals(names, recovered.unavailable().toSet())
    assertEquals("OWNER_RECOVERY_REQUIRED",assertThrows(IllegalStateException::class.java) {
      recovered.reserve(data.name)
    }.message)
    recovered.reserve(SkillHint.TARGET)
    assertTrue(recovered.holds(SkillHint.TARGET))
    assertFalse(key.exists())
  }

  @Test fun corruptedProgramRescuesThePreviousSignedGroupBeforeClaimsBecomeAvailable() {
    val p = host()
    val a = p.edit(p.read(),"switch")
    p.edit(a,"trial")
    p.retire()
    val slots = File(temp.root,group.name + "/slots")
    val state = JSONObject(File(slots,HotBundleSlotManager.STATE_FILE).readText())
    val damaged = File(File(slots, "slot_" + state.getString("active")), HotBundleManifest.BUNDLE_FILE)
    assertTrue(damaged.isFile)
    assertTrue(damaged.delete())
    val (claims,live) = ProgramClaims.recover(temp.root,names)
    assertEquals(listOf(group.name),live)
    assertTrue(claims.unavailable().isEmpty())
    assertTrue(claims.holds(group.name))
    val restored = host(ProjectionGroup(listOf(data,order)),claims).read()
    assertEquals(a.getString("revision"),restored.getString("revision"))
    assertTrue(restored.getBoolean("verified"))
    assertEquals("other/1",visible())
  }
}
