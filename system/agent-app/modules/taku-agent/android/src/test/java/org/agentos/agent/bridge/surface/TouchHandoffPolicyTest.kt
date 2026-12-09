package org.agentos.agent.bridge.surface

import org.agentos.agent.bridge.surface.TouchHandoffPolicy.Decision
import org.junit.Assert.*
import org.junit.Test

class TouchHandoffPolicyTest {
  private val policy = TouchHandoffPolicy(slopPx = 16f)

  @Test fun smallMovesStayUndecided() {
    policy.down(100f, 100f)
    assertEquals(Decision.UNDECIDED, policy.move(110f, 108f))
    assertEquals(Decision.UNDECIDED, policy.move(116f, 100f)) // exactly the slop is not past it
  }

  @Test fun horizontalSwipeGoesToTheHostPager() {
    policy.down(100f, 100f)
    assertEquals(Decision.HOST, policy.move(140f, 110f))
    policy.down(500f, 100f)
    assertEquals(Decision.HOST, policy.move(460f, 95f))
  }

  @Test fun verticalScrollStaysEmbedded() {
    policy.down(100f, 100f)
    assertEquals(Decision.EMBEDDED, policy.move(110f, 160f))
  }

  @Test fun diagonalTieStaysEmbedded() {
    policy.down(0f, 0f)
    assertEquals(Decision.EMBEDDED, policy.move(30f, 30f))
  }

  @Test fun decisionIsStickyUntilTheNextDown() {
    policy.down(100f, 100f)
    policy.move(100f, 160f)
    assertEquals(Decision.EMBEDDED, policy.move(400f, 160f))
    policy.down(100f, 100f)
    assertEquals(Decision.HOST, policy.move(140f, 100f))
  }

  @Test fun endResetsAndIgnoresMovesWithoutDown() {
    policy.down(100f, 100f)
    policy.move(140f, 100f)
    policy.end()
    assertEquals(Decision.UNDECIDED, policy.decision)
    assertEquals(Decision.UNDECIDED, policy.move(400f, 100f))
  }

  @Test fun refusedTransferKeepsTheGestureEmbedded() {
    policy.down(100f, 100f)
    policy.move(140f, 100f)
    policy.transferRefused()
    assertEquals(Decision.EMBEDDED, policy.decision)
    policy.transferRefused()
    assertEquals(Decision.EMBEDDED, policy.decision)
  }
}
