package org.agentos.agent.home.apps

/**
 * Every app page together, home page 0 first and leftmost; while dragging, an empty drop destination follows the last
 * app page; restored desktop Panels board page(s) sit right after the app pages.
 */
data class HomePagerOrder(val homePages: Int, val extraDropPage: Boolean = false, val panels: Int = 0) {
  val homeCount: Int get() = homePages + if (extraDropPage) 1 else 0
  val pageCount: Int get() = homeCount + panels
  fun homeAt(page: Int): Int? = page.takeIf { it in 0 until homeCount }
  fun homePage(home: Int): Int = home
  fun panelAt(page: Int): Int? = (page - homeCount).takeIf { it in 0 until panels }
  fun panelPage(panel: Int): Int = homeCount + panel
}
