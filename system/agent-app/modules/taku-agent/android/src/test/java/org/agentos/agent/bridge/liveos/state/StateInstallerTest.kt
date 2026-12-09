// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import com.haipro.live.state.AgentCells
import com.haipro.live.state.Envelope
import com.haipro.live.state.StateCells
import com.haipro.live.state.StateLog
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import org.agentos.agent.bridge.liveos.LiveOsHost
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The `state.*` calls as JS reaches them: through LiveOsHost.call, JSON in and out, never a throw. */
class StateInstallerTest {
  private val dir = Files.createTempDirectory("live-state").toFile()
  private val clock = AtomicLong(1_733_800_000_000L)
  private var status: String? = COMMITTED
  private val inline = Executor { it.run() }
  private val pending = ArrayList<Runnable>()
  private val deferred = Executor { pending += it }

  @Before fun setUp() {
    LiveOsHost.resetForTest()
    AgentStateStore.resetForTest()
  }

  @After fun tearDown() {
    LiveOsHost.resetForTest()
    AgentStateStore.resetForTest()
    dir.deleteRecursively()
  }

  private fun open(executor: Executor = inline): TrialWatch {
    val watch = TrialWatch({ status }, clock::get, executor, 77)
    AgentStateStore.open(dir, watch, clock::get)
    watch.refreshNow()
    StateInstaller.register(StateCalls { AgentStateStore.cells() })
    return watch
  }

  private fun call(name: String, args: String) = JSONObject(LiveOsHost.call(name, args))

  @Test fun theFiveCallsAreRegistered() {
    open()
    assertTrue(LiveOsHost.names().containsAll(StateInstaller.CALLS))
  }

  @Test fun putGetRemoveKeysDump() {
    open()
    val put = call("state.put", """{"key":"session/current","version":1,"json":"{\"id\":\"thr_1\"}"}""")
    assertTrue(put.toString(), put.getBoolean("ok"))
    assertEquals(1, put.getInt("version"))
    assertFalse(put.getBoolean("trial"))
    val got = call("state.get", """{"key":"session/current","maxVersion":1}""")
    assertTrue(got.getBoolean("found"))
    assertEquals("""{"id":"thr_1"}""", got.getString("json"))
    assertEquals(1, got.getInt("version"))
    assertEquals(clock.get(), got.getLong("writtenAt"))
    assertEquals("the fallback epoch until a plan is known", 77L, got.getLong("epoch"))
    call("state.put", """{"key":"panel/main","version":1,"json":"{\"open\":[\"sidebar\"]}"}""")
    assertEquals(listOf("panel/main"), call("state.keys", """{"prefix":"panel/"}""").getJSONArray("keys").let { a -> List(a.length()) { a.getString(it) } })
    val dump = call("state.dump", "{}")
    assertEquals(AgentCells.UNIT, dump.getString("unit"))
    assertEquals(2, dump.getJSONArray("cells").length())
    assertTrue(call("state.remove", """{"key":"panel/main","maxVersion":1}""").getBoolean("ok"))
    val gone = call("state.get", """{"key":"panel/main","maxVersion":1}""")
    assertFalse(gone.getBoolean("found"))
    assertEquals(StateCells.ABSENT, gone.getString("reason"))
    assertTrue(File(dir, AgentCells.FILE).isFile)
  }

  @Test fun trialWritesThePreviousVersionTheCallerSent() {
    open()
    status = TRIAL
    clock.addAndGet(1000) // the cached reading is stale: in trial until refreshed, and the refresh says TRIAL
    val put = call("state.put", """{"key":"nav/route","version":2,"json":"{\"v\":2}","prev":{"version":1,"json":"{\"v\":1}"}}""")
    assertEquals(1, put.getInt("version"))
    assertTrue(put.getBoolean("trial"))
    status = COMMITTED
    clock.addAndGet(1000)
    call("state.dump", "{}") // a stale cache answers trial and refreshes (inline executor)
    val committed = call("state.put", """{"key":"nav/route","version":2,"json":"{\"v\":2}","prev":{"version":1,"json":"{\"v\":1}"}}""")
    assertEquals(2, committed.getInt("version"))
  }

  @Test fun aStaleOrMissingTrialReadingIsTreatedAsTrial() {
    val watch = TrialWatch({ COMMITTED }, clock::get, deferred, 1)
    assertTrue("never refreshed", watch.inTrial())
    assertEquals(1, pending.size)
    pending.removeAt(0).run()
    assertFalse(watch.inTrial())
    clock.addAndGet(TrialWatch.REFRESH_MS + 1)
    assertTrue("stale", watch.inTrial())
    assertEquals("one refresh in flight", 1, pending.size)
    watch.inTrial()
    assertEquals(1, pending.size)
    val off = TrialWatch({ """{"enabled":false}""" }, clock::get, inline, 1)
    off.refreshNow()
    assertFalse("hot bundles off: no trial", off.inTrial())
    val broken = TrialWatch({ throw IllegalStateException("x") }, clock::get, inline, 1)
    broken.refreshNow()
    assertFalse(broken.inTrial())
  }

  @Test fun theEpochFollowsTheLaunchedPlan() {
    val watch = open()
    status = """{"enabled":true,"state":{"status":"COMMITTED"},"plan":{"launchAt":1733900000123}}"""
    watch.refreshNow()
    assertEquals(1_733_900_000, watch.epoch)
    call("state.put", """{"key":"session/current","version":1,"json":"{}"}""")
    assertEquals(1_733_900_000L, call("state.get", """{"key":"session/current","maxVersion":1}""").getLong("epoch"))
  }

  @Test fun aNewerVersionIsParkedNotDeleted() {
    open()
    call("state.put", """{"key":"panel/main","version":3,"json":"{\"v3\":true}"}""")
    val old = call("state.get", """{"key":"panel/main","maxVersion":1}""")
    assertFalse(old.getBoolean("found"))
    assertEquals(StateCells.UNKNOWN_VERSION, old.getString("reason"))
    assertEquals(3, old.getInt("parkedVersion"))
    val back = call("state.get", """{"key":"panel/main","maxVersion":3}""")
    assertEquals("""{"v3":true}""", back.getString("json"))
  }

  @Test fun failuresComeBackAsCodes() {
    open()
    assertEquals("STATE_BAD_ARGS", call("state.put", "not json").getString("code"))
    assertEquals("STATE_BAD_ARGS", call("state.put", """{"key":"a"}""").getString("code"))
    assertEquals("STATE_BAD_VERSION", call("state.get", """{"key":"a","maxVersion":-1}""").getString("code"))
    assertEquals("STATE_BAD_VERSION", call("state.get", """{"key":"a","maxVersion":1.5}""").getString("code"))
    assertEquals("STATE_BAD_ARGS", call("state.remove", """{"key":"a"}""").getString("code"))
    assertEquals("STATE_KEY_INVALID", call("state.get", """{"key":"quarantine/a","maxVersion":1}""").getString("code"))
    assertEquals("STATE_KEY_INVALID", call("state.get", """{"key":"${"k".repeat(201)}","maxVersion":1}""").getString("code"))
    val big = "x".repeat(600)
    assertEquals("STATE_VALUE_TOO_LARGE", call("state.put", """{"key":"session/current","version":1,"json":"$big"}""").getString("code"))
    // A key the table does not know (a newer JS cell) is accepted with the default bound.
    assertTrue(call("state.put", """{"key":"future/cell","version":1,"json":"$big"}""").getBoolean("ok"))
  }

  @Test fun beforeTheStoreOpensCallsAnswerNotReady() {
    StateInstaller.register(StateCalls { AgentStateStore.cells(timeoutMs = 1) })
    assertEquals(AgentStateStore.NOT_READY, call("state.get", """{"key":"a","maxVersion":1}""").getString("code"))
  }

  @Test fun valuesSurviveAReopenLikeAProcessDeath() {
    open()
    call("state.put", """{"key":"composer/thr_1/focus","version":1,"json":"{\"focused\":true,\"selStart\":2,\"selEnd\":5,\"imeVisible\":true}"}""")
    // No close, no flush: the next process maps the same file.
    val log = StateLog(File(dir, AgentCells.FILE), StateLog.INITIAL_CAPACITY)
    val e = Envelope.decode(log.get("composer/thr_1/focus")!!)!!
    assertEquals(1, e.version)
    assertTrue(String(e.payload).contains("\"selEnd\":5"))
  }

  @Test fun theInstallerNeedsAFilesDirectory() {
    // The JVM's stub Application has none: install throws, so LiveOsHost logs and skips it.
    var threw = false
    try { StateInstaller.install(FAKE_APP) } catch (_: Throwable) { threw = true }
    assertTrue(threw)
  }

  companion object {
    const val COMMITTED = """{"enabled":true,"state":{"status":"COMMITTED"}}"""
    const val TRIAL = """{"enabled":true,"state":{"status":"TRIAL"}}"""
    val FAKE_APP: android.app.Application by lazy {
      val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
      unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.app.Application::class.java) as android.app.Application
    }
  }
}
