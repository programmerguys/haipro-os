package org.agentos.agent.bridge.hotbundle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReloadParticipantsTest {
  private class Recorder(val name: String, val log: MutableList<String>, val throwOn: String? = null) : ReloadParticipant {
    override fun beforeReload() { log += "$name before"; if (throwOn == "before") throw IllegalStateException(name) }
    override fun afterReload() { log += "$name after"; if (throwOn == "after") throw IllegalStateException(name) }
  }

  @Test fun everyParticipantHearsEachPhaseInRegistrationOrder() {
    val log = ArrayList<String>()
    val participants = ReloadParticipants()
    participants.add(Recorder("a", log))
    participants.add(Recorder("b", log))
    repeat(2) { participants.beforeReload(); participants.afterReload() }
    assertEquals(listOf("a before", "b before", "a after", "b after", "a before", "b before", "a after", "b after"), log)
  }

  @Test fun aThrowingParticipantIsLoggedAndTheOthersStillRun() {
    val log = ArrayList<String>()
    val errors = ArrayList<String>()
    val participants = ReloadParticipants { message, _ -> errors += message }
    participants.add(Recorder("a", log, throwOn = "before"))
    participants.add(Recorder("b", log, throwOn = "after"))
    participants.beforeReload()
    participants.afterReload()
    assertEquals(listOf("a before", "b before", "a after", "b after"), log)
    assertEquals(listOf("reload participant failed in beforeReload", "reload participant failed in afterReload"), errors)
  }

  @Test fun addingTwiceRegistersOnceAndRemovedParticipantsHearNothing() {
    val log = ArrayList<String>()
    val participants = ReloadParticipants()
    val a = Recorder("a", log)
    participants.add(a)
    participants.add(a)
    assertEquals(1, participants.size)
    participants.remove(a)
    participants.beforeReload()
    participants.afterReload()
    assertEquals(emptyList<String>(), log)
  }

  @Test fun ownersOutsideTheModuleJoinThroughTheRelay() {
    val log = ArrayList<String>()
    val errors = ArrayList<String>()
    ReactReloads.log = { message, _ -> errors += message }
    val home = Recorder("home", log, throwOn = "before")
    ReactReloads.join(home)
    ReactReloads.join(home)
    assertEquals(1, ReactReloads.size)
    val runtime = ReloadParticipants()
    runtime.add(ReactReloads.relay)
    runtime.beforeReload(); runtime.afterReload()
    assertEquals(listOf("home before", "home after"), log)
    assertEquals("a throwing owner is logged, never stops the reload", listOf("reload participant failed in beforeReload"), errors)
    ReactReloads.leave(home)
    runtime.beforeReload()
    assertEquals(2, log.size)
    assertEquals(0, ReactReloads.size)
    ReactReloads.log = { _, _ -> }
    val source = File("src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleRuntime.kt").readText()
    assertTrue(source.contains("reloadParticipants.add(ReactReloads.relay)"))
  }

  /**
   * A surface in a window the host does not own goes blank when `ReactHost.reload` restarts it in place (the removed
   * -1 page did). Guard the wiring that prevents it: the runtime stops the participants in the same main-thread turn
   * as the reload call, rebuilds them once the reload Task settled (before a fallback reload can start), and
   * registers the relay for owners outside this module (the live desktop). The -1 page's broker is gone.
   */
  @Test fun everyRuntimeReloadIsWrappedByTheParticipants() {
    val runtime = File("src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleRuntime.kt").readText()
    val start = runtime.substring(runtime.indexOf("private fun startReload("))
    val body = start.substring(0, start.indexOf("\n  }\n"))
    val before = body.indexOf("reloadParticipants.beforeReload()")
    val reload = body.indexOf("host.reload(reason)")
    val after = body.indexOf("main.post { reloadParticipants.afterReload() }")
    val done = body.indexOf("when {")
    assertTrue("beforeReload must precede host.reload", before in 0 until reload)
    assertTrue("afterReload must be posted before done() can start a fallback reload", after in reload until done)
    assertTrue(runtime.contains("reloadParticipants.add(ReactReloads.relay)"))
    assertFalse(runtime.contains("MinusOneReloads"))
    assertFalse(File("src/main/java/org/agentos/agent/bridge/surface").exists())
  }
}
