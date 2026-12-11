package org.agentos.agent.home

import org.agentos.agent.home.apps.HomePagerOrder
import org.junit.Assert.*
import org.junit.Test

class HomePagerOrderTest {
  @Test fun theMinusOnePageComesFirstThenEveryAppPage() {
    val order = HomePagerOrder(3)
    assertNull(order.homeAt(0))
    for (home in 0..2) assertEquals(home, order.homeAt(order.homePage(home)))
    assertEquals(2, order.homePage(1))
    assertNull(order.homeAt(4))
    assertEquals(4, order.pageCount)
  }

  @Test fun aTemporaryDropPageFollowsTheLastAppPage() {
    val order = HomePagerOrder(2, extraDropPage = true)
    assertEquals(2, order.homeAt(3))
    assertNull(order.homeAt(4))
    assertEquals(4, order.pageCount)
  }

  @Test fun scrollingModeHasOneHomePage() {
    val order = HomePagerOrder(1)
    assertEquals(0, order.homeAt(1))
    assertNull(order.homeAt(2))
    assertEquals(2, order.pageCount)
  }
}
