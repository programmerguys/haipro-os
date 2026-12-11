package org.agentos.agent.home.apps

/** The -1 page first, then every app page together. The drag destination is an app page. */
data class HomePagerOrder(val homePages: Int, val extraDropPage: Boolean = false) {
  val homeCount: Int get() = homePages + if (extraDropPage) 1 else 0
  val pageCount: Int get() = 1 + homeCount
  fun homeAt(page: Int): Int? = (page - 1).takeIf { it in 0 until homeCount }
  fun homePage(home: Int): Int = 1 + home
}
