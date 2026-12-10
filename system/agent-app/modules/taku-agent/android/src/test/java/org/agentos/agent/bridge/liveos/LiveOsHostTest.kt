// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos

import android.app.Application
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Stand-ins for installers a later PR adds: a Kotlin object, a plain class, one that throws, a wrong type. */
object ObjectInstaller : LiveOsHost.Installer {
  var runs = 0
  override fun install(application: Application) { runs++; LiveOsHost.register("test.object") { """{"ok":true,"from":"object"}""" } }
}

class ClassInstaller : LiveOsHost.Installer {
  override fun install(application: Application) { LiveOsHost.register("test.class") { args -> """{"ok":true,"echo":$args}""" } }
}

class ThrowingInstaller : LiveOsHost.Installer {
  override fun install(application: Application) = throw IllegalStateException("boom")
}

class NotAnInstaller

class LiveOsHostTest {
  private val logged = ArrayList<String>()
  private val pkg = "org.agentos.agent.bridge.liveos"

  @Before fun setUp() {
    LiveOsHost.resetForTest()
    LiveOsHost.log = { message, _ -> logged += message }
    ObjectInstaller.runs = 0
  }

  @After fun tearDown() = LiveOsHost.resetForTest()

  private fun run(names: List<String>) = LiveOsHost.runInstallers(names) { it.install(FAKE_APP) }

  @Test fun theInstallerNamesAreTheContract() {
    assertEquals(
      listOf("org.agentos.agent.bridge.liveos.policy.PolicyInstaller", "org.agentos.agent.bridge.liveos.state.StateInstaller",
        "org.agentos.agent.bridge.fusion.FusionInstaller"),
      LiveOsHost.INSTALLERS,
    )
  }

  @Test fun withNoInstallerInTheApkNothingIsRegisteredAndNothingIsLogged() {
    // Installer classes missing from the APK are skipped silently. (Since PR B1 the real StateInstaller is in the
    // APK, so this uses names that are guaranteed absent; StateInstallerTest covers the real one.)
    assertEquals(emptyList<String>(), run(listOf("$pkg.policy.PolicyInstallerAbsent", "$pkg.state.StateInstallerAbsent")))
    assertEquals(listOf(LiveOsHost.STATUS_CALL), LiveOsHost.names())
    assertTrue(logged.toString(), logged.isEmpty())
  }

  @Test fun objectAndClassInstallersLoadByName() {
    val done = run(listOf("$pkg.ObjectInstaller", "$pkg.ClassInstaller", "$pkg.Missing"))
    assertEquals(listOf("$pkg.ObjectInstaller", "$pkg.ClassInstaller"), done)
    assertEquals(1, ObjectInstaller.runs)
    assertEquals("object", JSONObject(LiveOsHost.call("test.object", "{}")).getString("from"))
    assertEquals(7, JSONObject(LiveOsHost.call("test.class", """{"n":7}""")).getJSONObject("echo").getInt("n"))
  }

  @Test fun aThrowingOrWrongInstallerDoesNotStopTheOthers() {
    val done = run(listOf("$pkg.ThrowingInstaller", "$pkg.NotAnInstaller", "$pkg.ObjectInstaller"))
    assertEquals(listOf("$pkg.ObjectInstaller"), done)
    assertEquals(2, logged.size)
    assertTrue(logged[0].contains("ThrowingInstaller failed"))
    assertTrue(logged[1].contains("NotAnInstaller unavailable"))
  }

  @Test fun anUnknownCallAnswersACodeAndNeverThrows() {
    val answer = JSONObject(LiveOsHost.call("policy.status", "{}"))
    assertFalse(answer.getBoolean("ok"))
    assertEquals(LiveOsHost.UNKNOWN_CALL, answer.getString("code"))
  }

  @Test fun aFailingHandlerAnswersItsCodeOrAMaskedOne() {
    LiveOsHost.register("test.coded") { throw IllegalArgumentException("STATE_KEY_INVALID:draft") }
    LiveOsHost.register("test.raw") { throw IllegalStateException("/data/user/0/secret path leaked") }
    assertEquals("STATE_KEY_INVALID:draft", JSONObject(LiveOsHost.call("test.coded", "{}")).getString("code"))
    val raw = JSONObject(LiveOsHost.call("test.raw", "{}"))
    assertEquals(LiveOsHost.CALL_FAILED, raw.getString("code"))
    assertFalse(raw.toString().contains("secret"))
  }

  @Test fun namesAreDottedLowerCaseAndReRegisteringReplaces() {
    for (bad in listOf("", "State.put", "state..put", ".state", "state/put", "state put", "1state")) {
      val rejected = runCatching { LiveOsHost.register(bad) { "{}" } }.exceptionOrNull()
      assertTrue("accepted $bad", rejected is IllegalArgumentException)
    }
    LiveOsHost.register("state.put") { """{"v":1}""" }
    LiveOsHost.register("state.put") { """{"v":2}""" }
    assertEquals(2, JSONObject(LiveOsHost.call("state.put", "{}")).getInt("v"))
    assertTrue(logged.any { it.contains("state.put replaced") })
  }

  @Test fun statusReportsTheKernelInstallersAndCalls() {
    run(listOf("$pkg.ObjectInstaller"))
    val status = JSONObject(LiveOsHost.call(LiveOsHost.STATUS_CALL, ""))
    assertTrue(status.getBoolean("ok"))
    assertEquals(com.haipro.live.LiveKernel.NAME, status.getString("kernel"))
    assertEquals(listOf(LiveOsHost.STATUS_CALL, "test.object"),
      (0 until status.getJSONArray("calls").length()).map { status.getJSONArray("calls").getString(it) })
  }

  private companion object {
    /** The stand-in installers never touch it; android.jar's stub constructor cannot run in a JVM test, so skip it. */
    val FAKE_APP: Application by lazy {
      val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
      unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Application::class.java) as Application
    }
  }
}
