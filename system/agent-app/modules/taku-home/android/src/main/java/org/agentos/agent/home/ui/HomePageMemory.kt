// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.ui

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import com.haipro.live.state.AgentCells
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.bridge.liveos.state.AgentStateStore

/**
 * Live-OS state cell `home/pager` (spec §3.4, spec/live-state/cells.json): Home comes back on the page it was on
 * after its process died or the APK was swapped, within the cell's 10-minute lifetime. -1 is the Feed, n is home
 * page n; panel pages are not remembered (their set changes with the panel directory).
 *
 * Restored once per process, on the first composition, and only onto the page the pager started on: a page the
 * user (or onboarding) already moved to wins. Written when the pager settles. All store access is off the main
 * thread; a store that is not open yet within [OPEN_WAIT_MS] skips the restore.
 */
private val restoredThisProcess = AtomicBoolean(false)
private const val OPEN_WAIT_MS = 300L
private const val PAGES_WAIT_MS = 1_000L
private const val FEED = -1

@Composable
internal fun RememberHomePage(controller: HomeController, pager: PagerState, enabled: Boolean) {
  LaunchedEffect(pager, enabled) {
    if (!enabled) return@LaunchedEffect
    if (restoredThisProcess.compareAndSet(false, true)) {
      val startPage = pager.currentPage
      val saved = withContext(Dispatchers.IO) {
        runCatching { AgentStateStore.cellsOrNull(OPEN_WAIT_MS)?.cell("home/pager", AgentCells.HOME_PAGER)?.get() }.getOrNull()
      }
      if (saved != null) {
        val target = if (saved == FEED) PAGE_FEED else controller.pagerPage(saved)
        // Home pages load asynchronously: wait (briefly) until the target page exists and still is that home page.
        val ready = withTimeoutOrNull(PAGES_WAIT_MS) {
          snapshotFlow { controller.pageCount > target && (saved == FEED || controller.homePageAt(target) == saved) }.first { it }
        } != null
        if (ready && pager.currentPage == startPage && !pager.isScrollInProgress && target != startPage) pager.scrollToPage(target)
      }
    }
    snapshotFlow { pager.currentPage to pager.isScrollInProgress }
      .filter { !it.second }
      .map { (page, _) -> if (page == PAGE_FEED) FEED else controller.homePageAt(page) }
      .distinctUntilChanged()
      .collect { page ->
        if (page == null) return@collect
        withContext(Dispatchers.IO) {
          runCatching { AgentStateStore.cellsOrNull()?.cell("home/pager", AgentCells.HOME_PAGER)?.set(page) }
        }
      }
  }
}
