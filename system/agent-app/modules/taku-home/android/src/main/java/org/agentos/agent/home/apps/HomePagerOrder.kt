package org.agentos.agent.home.apps

/**
 * Every app page together, home page 0 first and leftmost: there is no -1 page in front of them (the conversation is
 * its own Activity, StandaloneAgent). While dragging, an empty drop destination follows the last app page.
 */
data class HomePagerOrder(val homePages: Int, val extraDropPage: Boolean = false) {
  val homeCount: Int get() = homePages + if (extraDropPage) 1 else 0
  val pageCount: Int get() = homeCount
  fun homeAt(page: Int): Int? = page.takeIf { it in 0 until homeCount }
  fun homePage(home: Int): Int = home
}
