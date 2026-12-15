package org.agentos.agent.home

import org.agentos.agent.home.apps.HomePagerOrder
import org.agentos.agent.home.ui.PAGE_HOME
import org.junit.Assert.*
import org.junit.Test

class HomePagerOrderTest {
  @Test fun thereIsNoMinusOnePageHomePageZeroIsTheLeftmostPage() {
    assertEquals(0, PAGE_HOME)
    val order = HomePagerOrder(3)
    assertEquals(0, order.homeAt(0))
    assertNull("nothing left of home page 0", order.homeAt(-1))
    for (home in 0..2) assertEquals(home, order.homeAt(order.homePage(home)))
    assertEquals(1, order.homePage(1))
    assertNull(order.homeAt(3))
    assertEquals(3, order.pageCount)
  }

  @Test fun aTemporaryDropPageFollowsTheLastAppPage() {
    val order = HomePagerOrder(2, extraDropPage = true)
    assertEquals(2, order.homeAt(2))
    assertNull(order.homeAt(3))
    assertEquals(3, order.pageCount)
  }

  @Test fun scrollingModeHasOneHomePage() {
    val order = HomePagerOrder(1)
    assertEquals(0, order.homeAt(0))
    assertNull(order.homeAt(1))
    assertEquals(1, order.pageCount)
  }
}
