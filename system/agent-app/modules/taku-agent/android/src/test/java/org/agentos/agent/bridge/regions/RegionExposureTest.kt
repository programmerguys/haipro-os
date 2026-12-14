package org.agentos.agent.bridge.regions

import org.junit.Assert.*
import org.junit.Test

class RegionExposureTest {
  private val registry = RegionExposure<Any>()
  private val root = Any()
  private val home = Any()
  private val token = Token(1)
  private data class Token(val n: Int)
  private fun state(active: Boolean = true, live: Boolean = true, covered: Boolean = false,
    progress: Float = 1f, settled: Boolean = true, pkg: Token? = token) =
    registry.present(home, pkg, active, live, covered, progress, settled)

  @Test fun initiallyHiddenResumedThenCoveredByChatAndReopened() {
    registry.root(root, Token(1))
    assertFalse(state(active = false))
    assertNull(registry.host(root))
    assertTrue(state())
    assertSame(home, registry.host(root))
    assertFalse(state())
    assertTrue(state(active = false))
    assertNull(registry.host(root))
    assertTrue(state())
    assertSame(home, registry.host(root))
  }

  @Test fun visibleHomeDoesNotImplyEmbeddedVisibility() {
    registry.root(root, token)
    for (p in listOf(0f, 0.4f, 0.99f, Float.NaN)) {
      state(progress = p)
      assertNull(registry.host(root))
    }
    state(settled = false)
    assertNull(registry.host(root))
    state(live = false)
    assertNull(registry.host(root))
    state(covered = true)
    assertNull(registry.host(root))
    state()
    assertSame(home, registry.host(root))
    state(pkg = null)
    assertNull(registry.host(root))
  }

  @Test fun replacingWindowCannotBorrowAnotherReceipt() {
    registry.root(root, token)
    val other = Any()
    val otherHome = Any()
    val next = Token(2)
    registry.root(other, next)
    state()
    assertNull(registry.host(other))
    state(pkg = next)
    assertNull(registry.host(root))
    assertSame(home, registry.host(other))
    registry.present(otherHome, next, true, true, false, 1f, true)
    assertNull(registry.host(other))
    state(pkg = null)
    assertSame(otherHome, registry.host(other))
    registry.root(other, null)
    assertNull(registry.host(other))
  }

  @Test fun chatNeedsEveryForegroundCondition() {
    repeat(16) {
      val visible = RegionExposure.chat(it and 1 != 0, it and 2 != 0, it and 4 != 0, it and 8 != 0)
      assertEquals(it == 15, visible)
    }
  }
}
