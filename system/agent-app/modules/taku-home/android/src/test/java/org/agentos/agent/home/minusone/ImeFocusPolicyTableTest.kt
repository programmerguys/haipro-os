// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.minusone

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.PolicyHost
import com.haipro.live.policy.PolicySlot
import java.io.File
import java.io.FileNotFoundException
import java.util.Random
import org.agentos.agent.home.minusone.ImeFocusProxy.State
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ImeFocusProxy on the policy kernel (Live-OS A2, spec §5.3): hot tables, the #142 table, the host invariants and
 * the host's self-heal. The 24 behaviour tests of the built-in table stay in ImeFocusProxyTest, unchanged.
 */
class ImeFocusPolicyTableTest {
  private val id = ImeFocusPort.ID
  private val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "spec/live-policy").isDirectory }
  private val pre143 = File(repo, "spec/live-policy/fixtures/home.minusone.ime-focus.pre143.json").readBytes()
  private val log = ArrayList<String>()
  private val port = object : ImeFocusProxy.Port {
    override fun grantEmbeddedFocus() { log += "grant" }
    override fun revokeEmbeddedFocus() { log += "revoke" }
    override fun hideIme() { log += "hide" }
    override fun reportImeShown(shown: Boolean) { log += "report=$shown" }
  }

  /** PolicyHost.Io in memory, with a manual clock and scheduler. */
  private class MemIo : PolicyHost.Io {
    val files = HashMap<String, ByteArray>()
    val logs = ArrayList<String>()
    var nanos = 1_000_000_000L
    private val tasks = ArrayList<Pair<Long, Runnable>>()
    override fun readBounded(name: String, max: Int): ByteArray {
      val b = files[name] ?: throw FileNotFoundException(name)
      return if (b.size > max + 1) b.copyOf(max + 1) else b
    }
    override fun writeAtomic(name: String, bytes: ByteArray) { files[name] = bytes.copyOf() }
    override fun delete(name: String) { files.remove(name) }
    override fun nowNanos() = nanos
    override fun log(line: String) { logs += line }
    override fun schedule(delayMs: Long, task: Runnable) { tasks += (nanos + delayMs * 1_000_000L) to task }
    fun advance(ms: Long) { nanos += ms * 1_000_000L; runDue() }
    fun runDue() {
      while (true) {
        val due = tasks.filter { it.first <= nanos }.minByOrNull { it.first } ?: return
        tasks.remove(due)
        due.second.run()
      }
    }
  }

  private val io = MemIo()
  private val host = PolicyHost("agent", io)
  private val slot: PolicySlot = host.register(ImeFocusPort.SPEC, ImeFocusPort.BUILTIN)

  private fun hostProxy() = ImeFocusProxy(port, slot, { code -> host.reportFault(id, code); io.runDue() }, { io.nanos })

  private fun deliver(bytes: ByteArray) {
    io.files["$id.json"] = bytes
    host.onFileEvent("$id.json")
    io.runDue()
  }

  private fun status() = JSONObject(String(io.files[".status/$id.json"]!!))

  private fun pinned(table: ByteArray) =
    JSONObject(String(table)).put("bus", JSONObject().put("trial", JSONObject().put("mode", "pin"))).toString().toByteArray()

  /** The built-in table with every rule for [event] whose `if.arg` is [arg] removed. */
  private fun builtinWithout(event: String, arg: Int): ByteArray {
    val t = JSONObject(String(ImeFocusPort.BUILTIN))
    val rules = t.getJSONObject("fsm").getJSONArray("rules")
    val kept = JSONArray()
    for (i in 0 until rules.length()) {
      val r = rules.getJSONObject(i)
      val cond = r.optJSONObject("if")
      if (r.getString("on") == event && cond != null && cond.optInt("arg", -1) == arg) continue
      kept.put(r)
    }
    t.getJSONObject("fsm").put("rules", kept)
    return t.toString().toByteArray()
  }

  /** One tap on the -1 page's field as the device sees it, `focusLossMs` after the grant comes the handoff. */
  private fun tap(proxy: ImeFocusProxy, focusLossMs: Long = 30) {
    proxy.onHostWindowFocus(true)
    proxy.onRemoteImeRequest(true)
    io.advance(focusLossMs)
    proxy.onHostWindowFocus(false)
    if (proxy.state == State.REQUESTED) {
      io.advance(80)
      proxy.onImeInsets(true)
    }
  }

  // ---- defaults ---------------------------------------------------------------------------------------------------

  @Test fun withoutAHostEachProxyGetsItsOwnBuiltInSlot() {
    val a = LivePolicyProbe.defaultSlot()
    val b = LivePolicyProbe.defaultSlot()
    assertNotSame("no shared default slot between callers (or tests)", a, b)
    assertEquals(PolicySlot.SOURCE_BUILTIN, a.source())
    assertEquals(Builtins.digest(id), a.current().digest)
    val first = ImeFocusProxy(port)
    val second = ImeFocusProxy(port)
    first.onShellVisible(true)
    first.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, first.state)
    assertEquals(State.IDLE, second.state)
    second.onRemoteImeRequest(true)
    assertEquals("second never saw shellVisible", State.IDLE, second.state)
  }

  @Test fun theBuiltInTableIsTheSpecTable() {
    assertEquals(Builtins.digest(id), slot.current().digest)
    assertEquals(PolicySlot.SOURCE_BUILTIN, slot.source())
  }

  // ---- #142 ---------------------------------------------------------------------------------------------------------

  @Test fun thePre143TableReproducesTheHandoffFlash() {
    val proxy = ImeFocusProxy(port, PolicySlot.fixed(ImeFocusPort.SPEC, pre143))
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onHostWindowFocus(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("grant", "revoke", "hide", "report=false"), log)
  }

  @Test fun theBuiltInTableKeepsTheKeyboardThroughTheSameSequence() {
    val proxy = ImeFocusProxy(port)
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onHostWindowFocus(false)
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  // ---- hot swap -----------------------------------------------------------------------------------------------------

  @Test fun aTableSwappedMidSessionTakesEffectAtTheNextEventAndKeepsTheState() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, proxy.state)
    deliver(pre143)
    assertEquals("applied", status().getJSONObject("lastOffer").getString("result"))
    assertEquals("the machine has not run since", Builtins.digest(id), proxy.tableDigest)
    proxy.onHostWindowFocus(false) // now the old rule: the handoff is read as leaving
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("grant", "revoke", "hide", "report=false"), log)
    log.clear()

    deliver(ImeFocusPort.BUILTIN) // fixed again, no restart
    proxy.onHostWindowFocus(true)
    proxy.onRemoteImeRequest(true)
    proxy.onHostWindowFocus(false)
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  @Test fun aMalformedTableIsRejectedAndBehaviourIsUnchanged() {
    val proxy = hostProxy()
    deliver("{\"schema\":\"haipro.policy/1\",".toByteArray())
    val offer = status().getJSONObject("lastOffer")
    assertEquals("rejected", offer.getString("result"))
    assertEquals("POLICY_JSON_INVALID", offer.getString("code"))
    deliver(String(pre143).replace("\"hostWindowFocus\"", "\"hostWindowFocusX\"").toByteArray())
    assertEquals("POLICY_EVENT_UNKNOWN", status().getJSONObject("lastOffer").getString("code"))
    assertEquals(Builtins.digest(id), slot.current().digest)
    proxy.onShellVisible(true)
    tap(proxy)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  // ---- INV-2 and self-heal ------------------------------------------------------------------------------------------

  @Test fun twoFlapsRevertTheOldTableAndTheThirdTapWorks() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(pre143)
    tap(proxy)
    assertEquals("first flash", listOf("grant", "revoke", "hide", "report=false"), log)
    assertEquals(0, proxy.invariants.faults)
    assertEquals(PolicySlot.SOURCE_INBOX, slot.source())
    log.clear()
    io.advance(1500)
    val t0 = io.nanos
    tap(proxy)
    assertEquals("second flash", listOf("grant", "revoke", "hide", "report=false"), log)
    assertEquals(1, proxy.invariants.faults)
    assertEquals("reverted within the same dispatch", Builtins.digest(id), slot.current().digest)
    assertTrue(io.nanos - t0 <= 50_000_000L)
    val offer = status().getJSONObject("lastOffer")
    assertEquals("reverted", offer.getString("result"))
    assertEquals(ImeFocusPort.IME_FLAP, offer.getString("code"))
    assertTrue(host.quarantined().contains(offer.getString("digest")))
    log.clear()
    io.advance(1500)
    tap(proxy)
    assertEquals("third tap keeps the keyboard", listOf("grant", "report=true"), log)
    assertEquals(State.SHOWN, proxy.state)
    // The quarantined table is refused if it comes again.
    deliver(pre143)
    assertEquals("POLICY_QUARANTINED", status().getJSONObject("lastOffer").getString("code"))
  }

  @Test fun aPinnedTableIsNeverRevertedOnlyCounted() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(pinned(pre143))
    repeat(5) {
      log.clear()
      tap(proxy)
      assertEquals(listOf("grant", "revoke", "hide", "report=false"), log)
      io.advance(1000)
    }
    assertEquals(2, proxy.invariants.faults) // flaps 1+2, then 3+4; the fifth waits for a partner
    assertEquals(PolicySlot.SOURCE_INBOX, slot.source())
    assertTrue(slot.current().pinned())
    assertTrue(host.quarantined().isEmpty())
    assertEquals(2, status().getLong("faults"))
  }

  @Test fun flapsFurtherApartThanTheSpanDoNotCount() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(pre143)
    tap(proxy)
    io.advance(ImeFocusInvariants.FLAP_SPAN_MS + 1)
    tap(proxy)
    assertEquals(0, proxy.invariants.faults)
    assertEquals(PolicySlot.SOURCE_INBOX, slot.source())
  }

  @Test fun aSlowRevokeIsNotAFlap() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(pre143)
    tap(proxy, focusLossMs = ImeFocusInvariants.FLAP_WINDOW_MS + 1)
    io.advance(1000)
    tap(proxy, focusLossMs = ImeFocusInvariants.FLAP_WINDOW_MS + 1)
    assertEquals(0, proxy.invariants.faults)
  }

  @Test fun fastUserTapsNeverTripTheBuiltInTable() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    // Field, then Home's own UI 40 ms later (focus back to Home), then the field again, then blur: all quick.
    repeat(10) {
      proxy.onRemoteImeRequest(true)
      io.advance(25)
      proxy.onHostWindowFocus(false)
      io.advance(15)
      proxy.onHostWindowFocus(true)
      io.advance(10)
      proxy.onRemoteImeRequest(true)
      io.advance(20)
      proxy.onRemoteImeRequest(false)
      io.advance(10)
      proxy.onShellVisible(false)
      proxy.onShellVisible(true)
    }
    // And random event soup at tap speed.
    val rnd = Random(142)
    repeat(20_000) {
      val v = rnd.nextBoolean()
      when (rnd.nextInt(8)) {
        0 -> proxy.onRemoteImeRequest(v)
        1 -> proxy.onImeInsets(v)
        2 -> proxy.onHostWindowFocus(v)
        3 -> proxy.onHostAttached(v)
        4 -> proxy.onHostDetached()
        5 -> proxy.onHostActive(v)
        6 -> proxy.onShellVisible(v)
        else -> proxy.onSurfaceLost()
      }
      io.advance(rnd.nextInt(40).toLong())
    }
    assertEquals(0, proxy.invariants.faults)
    assertEquals(Builtins.digest(id), slot.current().digest)
    assertEquals(0L, status().getLong("faults"))
  }

  // ---- INV-1 ----------------------------------------------------------------------------------------------------------

  @Test fun leavingForcesTheReleaseATableForgotAndRevertsIt() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(builtinWithout("shellVisible", 0))
    tap(proxy)
    assertEquals(State.SHOWN, proxy.state)
    log.clear()
    proxy.onShellVisible(false)
    assertEquals("the host released it", listOf("revoke", "hide", "report=false"), log)
    assertFalse(proxy.invariants.granted)
    assertEquals("IME_STUCK_GRANT", status().getJSONObject("lastOffer").getString("code"))
    assertEquals("reverted", status().getJSONObject("lastOffer").getString("result"))
    assertEquals(Builtins.digest(id), slot.current().digest)
    // The keyboard going down settles the stale state under the reverted table.
    log.clear()
    proxy.onImeInsets(false)
    assertEquals(State.IDLE, proxy.state)
    proxy.onShellVisible(true)
    tap(proxy)
    assertEquals(State.SHOWN, proxy.state)
  }

  @Test fun underPinTheForcedReleaseRunsOncePerGrantAndNeverDoublesTheTables() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    deliver(pinned(builtinWithout("shellVisible", 0)))
    tap(proxy)
    log.clear()
    proxy.onShellVisible(false)
    proxy.onShellVisible(false)
    assertEquals("one forced release for one grant", listOf("revoke", "hide", "report=false"), log)
    assertEquals(1, proxy.invariants.faults)
    assertTrue(slot.current().pinned())

    // A pinned table that releases on its own when the page leaves: the host adds nothing.
    deliver(pinned(pre143))
    proxy.onShellVisible(true)
    proxy.onImeInsets(false) // settles the stale SHOWN
    log.clear()
    proxy.onHostWindowFocus(true)
    proxy.onRemoteImeRequest(true)
    proxy.onShellVisible(false)
    assertEquals(listOf("grant", "revoke", "hide", "report=false"), log)
    assertEquals(1, proxy.invariants.faults)
  }

  @Test fun surfaceLossForcedReleaseDoesNotTalkToTheDeadProvider() {
    val proxy = hostProxy()
    proxy.onShellVisible(true)
    val noSurfaceRule = JSONObject(String(ImeFocusPort.BUILTIN)).also { t ->
      val rules = t.getJSONObject("fsm").getJSONArray("rules")
      val kept = JSONArray()
      for (i in 0 until rules.length()) if (rules.getJSONObject(i).getString("on") != "surfaceLost") kept.put(rules.getJSONObject(i))
      t.getJSONObject("fsm").put("rules", kept)
    }.toString().toByteArray()
    deliver(noSurfaceRule)
    tap(proxy)
    log.clear()
    proxy.onSurfaceLost()
    assertEquals(listOf("revoke", "hide"), log)
  }

  @Test fun aCommittedTableSurvivesAndIsWrittenToLastGood() {
    val proxy = hostProxy()
    val renamed = JSONObject(String(ImeFocusPort.BUILTIN))
    renamed.getJSONObject("meta").put("note", "same rules, new digest")
    deliver(renamed.toString().toByteArray())
    proxy.onShellVisible(true) // first use starts the trial clock
    io.advance(3001)
    assertEquals("committed", status().getJSONObject("lastOffer").getString("result"))
    assertTrue(io.files.containsKey(".last_good/$id.json"))
  }
}

/** The default slot an ImeFocusProxy gets in a JVM test (no LivePolicy host installed). */
private object LivePolicyProbe {
  fun defaultSlot(): PolicySlot =
    org.agentos.agent.bridge.liveos.policy.LivePolicy.slot(ImeFocusPort.SPEC, ImeFocusPort.BUILTIN)
}
