package org.agentos.agent.bridge.devwifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevWifiLowLatencyControllerTest {
  /** Mirrors WifiManager.WifiLock with setReferenceCounted(false): release() of an unheld lock throws. */
  private class FakeLock(
    var acquireError: RuntimeException? = null,
    var throwOnUnheldRelease: Boolean = true,
  ) : DevWifiLowLatencyController.LowLatencyLock {
    var acquires = 0
    var releases = 0
    override var isHeld = false
    override fun acquire() {
      acquireError?.let { throw it }
      acquires++
      isHeld = true
    }
    override fun release() {
      if (!isHeld && throwOnUnheldRelease) throw RuntimeException("WifiLock under-locked")
      releases++
      isHeld = false
    }
  }

  private val logs = ArrayList<String>()
  private var factoryCalls = 0
  private val activityA = Any()
  private val activityB = Any()

  private fun controller(enabled: Boolean = true, lock: () -> DevWifiLowLatencyController.LowLatencyLock?) =
    DevWifiLowLatencyController(enabled, { factoryCalls++; lock() }) { message, _ -> logs += message }

  @Test fun resumeAcquiresAndPauseReleases() {
    val lock = FakeLock()
    val c = controller { lock }
    c.onResumed(activityA)
    assertTrue(c.held)
    c.onPaused(activityA)
    assertFalse(c.held)
    assertEquals(1, lock.acquires)
    assertEquals(1, lock.releases)
  }

  @Test fun repeatedResumeAndPauseAreIdempotent() {
    val lock = FakeLock()
    val c = controller { lock }
    repeat(3) { c.onResumed(activityA) }
    assertEquals(1, lock.acquires)
    repeat(3) { c.onPaused(activityA) }
    c.onDestroyed(activityA)
    assertEquals(1, lock.releases)
    assertFalse(c.held)
    // The platform lock is created once and reused across foreground sessions.
    c.onResumed(activityA)
    assertEquals(2, lock.acquires)
    assertEquals(1, factoryCalls)
  }

  @Test fun handOffBetweenActivitiesReleasesOnlyWhenTheLastOneLeaves() {
    val lock = FakeLock()
    val c = controller { lock }
    c.onResumed(activityA)
    c.onResumed(activityB) // e.g. a translucent entry Activity on top
    c.onPaused(activityA)
    assertTrue(c.held)
    c.onDestroyed(activityB)
    assertFalse(c.held)
    assertEquals(1, lock.acquires)
    assertEquals(1, lock.releases)
  }

  @Test fun destroyWithoutPauseStillReleases() {
    val lock = FakeLock()
    val c = controller { lock }
    c.onResumed(activityA)
    c.onDestroyed(activityA)
    assertFalse(c.held)
  }

  @Test fun pauseBeforeAnyResumeTouchesNothing() {
    val c = controller { FakeLock() }
    c.onPaused(activityA)
    c.onDestroyed(activityA)
    c.releaseAll()
    assertEquals(0, factoryCalls)
  }

  @Test fun releaseBuildNeverCreatesOrHoldsALock() {
    val c = controller(enabled = false) { FakeLock() }
    c.onResumed(activityA)
    c.onResumed(activityB)
    c.onPaused(activityA)
    c.onDestroyed(activityB)
    c.releaseAll()
    assertEquals(0, factoryCalls)
    assertFalse(c.held)
    assertFalse(c.active)
    assertTrue(logs.isEmpty())
  }

  @Test fun onlyDebuggableBuildsOnApi29AndUpEnable() {
    assertFalse(DevWifiLowLatencyController.shouldEnable(debuggable = false, sdkInt = 36))
    assertFalse(DevWifiLowLatencyController.shouldEnable(debuggable = true, sdkInt = 28))
    assertTrue(DevWifiLowLatencyController.shouldEnable(debuggable = true, sdkInt = 29))
    assertTrue(DevWifiLowLatencyController.shouldEnable(debuggable = true, sdkInt = 37))
    // The A/B opt-out file turns a debug build off, and never turns a release build on.
    assertFalse(DevWifiLowLatencyController.shouldEnable(debuggable = true, sdkInt = 37, optedOut = true))
    assertFalse(DevWifiLowLatencyController.shouldEnable(debuggable = false, sdkInt = 37, optedOut = false))
  }

  @Test fun nullWifiManagerDisablesQuietlyWithoutRetrying() {
    val c = controller { null }
    c.onResumed(activityA)
    c.onPaused(activityA)
    c.onResumed(activityA)
    assertEquals(1, factoryCalls)
    assertFalse(c.held)
    assertFalse(c.active)
    assertEquals(listOf("WifiManager unavailable"), logs)
  }

  @Test fun lockCreationFailureDisables() {
    val c = controller { throw IllegalStateException("no wifi service") }
    c.onResumed(activityA)
    c.onResumed(activityB)
    assertEquals(1, factoryCalls)
    assertFalse(c.active)
  }

  @Test fun missingWakeLockPermissionDegradesWithoutCrashing() {
    val lock = FakeLock(acquireError = SecurityException("Neither user nor current process has android.permission.WAKE_LOCK"))
    val c = controller { lock }
    c.onResumed(activityA)
    c.onPaused(activityA)
    c.onResumed(activityB)
    assertFalse(c.held)
    assertFalse(c.active)
    assertEquals(0, lock.acquires)
    assertEquals(1, logs.size)
    assertTrue(logs.single().contains("WAKE_LOCK"))
  }

  @Test fun acquireRuntimeFailureDisables() {
    val lock = FakeLock(acquireError = IllegalStateException("driver"))
    val c = controller { lock }
    c.onResumed(activityA)
    assertFalse(c.active)
    assertFalse(c.held)
  }

  @Test fun releaseFailureIsLoggedNotThrown() {
    val lock = object : DevWifiLowLatencyController.LowLatencyLock {
      override var isHeld = false
      override fun acquire() { isHeld = true }
      override fun release() = throw RuntimeException("WifiLock under-locked")
    }
    val c = controller { lock }
    c.onResumed(activityA)
    c.onPaused(activityA)
    assertEquals(listOf("low-latency Wi-Fi lock release failed"), logs)
  }

  @Test fun lockReleasedBehindOurBackIsReacquiredOnNextResume() {
    val lock = FakeLock()
    val c = controller { lock }
    c.onResumed(activityA)
    lock.isHeld = false // e.g. the system dropped it
    c.onPaused(activityA) // must not call release() on an unheld lock
    assertEquals(0, lock.releases)
    c.onResumed(activityA)
    assertEquals(2, lock.acquires)
    assertTrue(logs.isEmpty())
  }

  @Test fun releaseAllDropsEveryOwner() {
    val lock = FakeLock()
    val c = controller { lock }
    c.onResumed(activityA)
    c.onResumed(activityB)
    c.releaseAll()
    assertFalse(c.held)
    c.onPaused(activityA)
    assertEquals(1, lock.releases)
  }
}
