// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantThreadOrderTest {
  @get:Rule val tmp = TemporaryFolder()
  private val peer = Any()
  private val owner = AssistantThreadOrder()
  private val bus = LiveDataBus { 1000L }
  private val data = DataResolution(bus)
  private val claims = ProgramClaims()
  private val domain = ProjectionGroup(listOf(data,owner))
  private val entered = CountDownLatch(1)
  private val release = CountDownLatch(1)
  private lateinit var program: SystemProgram
  private fun facts(count: Int) = JSONObject().put("items", JSONArray((0 until count).map { i ->
    JSONObject().put("id",i).put("createdAt",100L).put("updatedAt",200L+i)
      .put("active",false).put("unread",i == 0).put("main",i == 1)
  }))

  @Before fun start() {
    assertNull(bus.set("x","42"))
    bus.offerBroker("""{"schema":"haipro.live-data/1","boot":"b","seq":1,"topics":{"x":{"value":8,"at":990}}}""")
    program = SystemProgram(domain,File(tmp.root,domain.name), { code,input ->
      val count = JSONObject(input).getJSONObject(owner.name).getJSONArray("items").length()
      if (count == 5) { entered.countDown(); check(release.await(4,TimeUnit.SECONDS)) }
      val ids = (0 until count).toList()
      val first = code == "first"
      val result = if (first) ids.reversed() else if (count > 3) listOf(-1) else ids
      JSONObject().put(owner.name,JSONObject().put("order",JSONArray(result)))
        .put(data.name,JSONObject().put("choices",JSONObject().put("x",if (first) "broker" else "app"))).toString()
    }, { true }, { true }, claims = claims)
  }
  @After fun stop() { release.countDown(); program.retire() }
  private fun read() = program.call("read",JSONObject())
  private fun edit(source: String, from: JSONObject=read(), method: String="apply") =
    program.call(method,JSONObject().put("source",source).put("activation",from.getString("activation"))
      .put("base", from.getString("revision")))
  private fun value() = bus.snapshot().getJSONObject("topics").getJSONObject("x").getInt("value")

  @Test fun concurrentLateInvocationAndPriorRevocationCannotReplaceNewerInputs() {
    val sequence = OwnerSequence()
    sequence.accept(2,false)
    assertThrows(IllegalArgumentException::class.java) { sequence.accept(1,false) }
    assertThrows(IllegalArgumentException::class.java) { sequence.accept(1,true) }
    sequence.accept(2,true)
    assertThrows(IllegalArgumentException::class.java) { sequence.accept(2,false) }
    sequence.accept(7,true)
    assertThrows(IllegalArgumentException::class.java) { sequence.accept(7,false) }
    sequence.accept(8,false)
  }

  @Test fun staleClientCannotReadSiblingOrKeepLinkedDecisionsAfterDeath() {
    assertFalse(read().getBoolean("available"))
    val epoch = owner.receive(peer,facts(3))
    val initial = edit("first")
    val reply = program.readForOwner(owner.name,epoch)
    assertEquals(3,reply.length())
    assertEquals(initial.getString("activation"),reply.getString("activation"))
    assertEquals("[2,1,0]",reply.getJSONObject("output").getJSONArray("order").toString())
    assertEquals(8,value())
    owner.disconnect(peer)
    assertFalse(read().getBoolean("verified"))
    assertEquals(42,value())
    assertThrows(IllegalStateException::class.java) { program.readForOwner(owner.name,epoch) }
    val newPeer = Any()
    val next = owner.receive(newPeer,facts(2))
    owner.disconnect(peer)
    val recovered = program.readForOwner(owner.name,next)
    assertEquals(initial.getString("revision"),recovered.getString("revision"))
    assertEquals("[1,0]",recovered.getJSONObject("output").getJSONArray("order").toString())
    assertEquals(8,value())
    assertThrows(IllegalStateException::class.java) { program.readForOwner(owner.name,epoch) }
    assertThrows(IllegalStateException::class.java) { program.readForOwner("unknown",next) }
  }

  @Test fun cancelledReadCannotDeliverAgainstAnotherList() {
    owner.receive(peer,facts(3))
    edit("first")
    val older = owner.receive(peer,facts(5))
    assertTrue(entered.await(3,TimeUnit.SECONDS))
    assertThrows(TimeoutException::class.java) { program.readForOwner(owner.name,older,5) }
    val newer = owner.receive(peer,facts(4))
    release.countDown()
    assertTrue(read().getBoolean("verified"))
    assertEquals("[3,2,1,0]",program.readForOwner(owner.name,newer).getJSONObject("output").getJSONArray("order").toString())
    assertThrows(IllegalStateException::class.java) { program.readForOwner(owner.name,older) }
  }

  @Test fun failedOrderInvalidatesBothDecisionsAndRejectsOldActivation() {
    owner.receive(peer,facts(3))
    val a = edit("first")
    edit("other")
    assertEquals(42,value())
    val next = owner.receive(peer,facts(4))
    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
    var state: JSONObject
    do {
      state = read()
      if (state.getInt("rollbacks") == 1 && state.getBoolean("verified")) break
      Thread.sleep(10)
    } while (System.nanoTime()<until)
    assertEquals(a.getString("revision"),program.readForOwner(owner.name,next).getString("revision"))
    assertEquals(8,value())
    assertEquals("STALE_ACTIVATION",assertThrows(IllegalArgumentException::class.java) {
      edit("",a,"undo")
    }.message)
    assertFalse(edit("",state,"undo").getBoolean("active"))
    assertNull(claims.writerFor(owner.name))
    assertEquals(42,value())
  }

  @Test fun strictAnonymousRowsAndPermutations() {
    val identity = owner.receive(peer,facts(3))
    for (bad in listOf(facts(0),facts(129),facts(1).put("title","private"),
        facts(2).apply { getJSONArray("items").getJSONObject(1).put("text","private") },
        facts(2).apply { getJSONArray("items").getJSONObject(1).put("id",0) },
        facts(2).apply { getJSONArray("items").getJSONObject(1).put("updatedAt",-1) })) {
      assertThrows(IllegalArgumentException::class.java) { owner.receive(peer,bad) }
    }
    val frame = owner.capture()
    assertEquals(identity,frame.epoch)
    assertFalse(frame.facts.toString().contains("private"))
    for (bad in listOf("[1,2,2]","[1,2]","[1,2,3]","[0,1,2.0]","[0,1,\"2\"]"))
      assertThrows(IllegalArgumentException::class.java) { owner.validate(frame, JSONObject().put("order",JSONArray(bad))) }
  }
}
