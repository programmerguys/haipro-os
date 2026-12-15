package org.agentos.agent.home.minusone

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The embedded -1 page owns the screen's bottom edge: no 150 dp strip reserved for Home's AI entry,
 * the entry fading out exactly as the page fades in, and the keyboard / navigation bar sent as
 * overlaps of the surface's own bottom so the chat counts each of them once.
 */
class MinusOneBottomEdgeTest {
  private val homeScreen = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
  private val entry = File("src/main/java/org/agentos/agent/home/ui/AssistantEntry.kt").readText()
  private val shell = File("src/main/java/org/agentos/agent/home/minusone/MinusOneSurfaceShell.kt").readText()

  @Test fun theSurfaceRunsToTheBottomEdge() {
    assertTrue(homeScreen.contains("page == PAGE_MINUS_ONE && minusOne != null -> MinusOneSurfaceShell(minusOne, pager, PAGE_MINUS_ONE, backdrop, topInset)"))
    assertTrue(shell.contains("fun MinusOneSurfaceShell(host: MinusOneShellHost, pager: PagerState, feedPage: Int, backdrop: Backdrop?, topInset: Dp)"))
    assertFalse("the SurfaceView must not stop short of the AI entry strip", shell.contains("padding(bottom = bottomInset)"))
    assertTrue(Regex("""AndroidView\(\s*factory = \{ host\.surfaceView[^\n]*\n(?:\s*//[^\n]*\n)*\s*modifier = Modifier\.fillMaxSize\(\)\.graphicsLayer \{""").containsMatchIn(shell))
  }

  @Test fun desktopPagesKeepTheirAiEntryStrip() {
    assertTrue(homeScreen.contains("val bottomInset = 150.dp + navInset"))
    assertTrue(homeScreen.contains("page == PAGE_MINUS_ONE -> AskTakuPage(backdrop, topInset, bottomInset)"))
  }

  @Test fun theAiEntryFadesWithTheMinusOnePageAndLetsGoOfTouches() {
    assertTrue(homeScreen.contains("val entryProgress = { if (minusOne == null) 0f else MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, PAGE_MINUS_ONE) }"))
    // A full-screen live desktop multiplies in its own fade (LiveChrome); the -1 factor is unchanged.
    assertTrue(homeScreen.contains("visibility = { MinusOneMotion.entryAlpha(entryProgress()) * (1f - chromeProgress()) }, interactive = entryInteractive && chromeInteractive)"))
    // Editing Home keeps its own page dots, untouched.
    assertTrue(homeScreen.contains("if (controller.editingHome) {\n            PageDots(pager.pageCount, pager.currentPage,"))
    assertTrue(entry.contains(".then(if (!interactive) Modifier else Modifier.pointerInput(gestures) {"))
    assertTrue(entry.contains("if (visibility() <= 0f) return@Canvas"))
    assertTrue(entry.contains("PageDots(pageCount, page, Modifier.align(Alignment.BottomCenter).padding(bottom = navInset + TakuSpacing.sm).graphicsLayer { alpha = visibility() })"))
    assertTrue(entry.contains("LaunchedEffect(interactive) { if (!interactive) controller.abortVoiceHold() }"))
  }

  @Test fun entryIsTheComplementOfThePageFade() {
    assertEquals(1f, MinusOneMotion.entryAlpha(0f), 0f)
    assertEquals(0f, MinusOneMotion.entryAlpha(1f), 0f)
    assertEquals(1f, MinusOneMotion.entryAlpha(Float.NaN), 0f)
    var previous = 2f
    for (i in -20..120) {
      val p = i / 100f
      val a = MinusOneMotion.entryAlpha(p)
      assertEquals("entry + page = 1 at $p", 1f, a + MinusOneMotion.alpha(p), 1e-6f)
      assertTrue("entry alpha must not increase toward the -1 page at $p", a <= previous)
      previous = a
    }
  }

  @Test fun entryTakesTouchesOnlyWhileThePageIsMostlyAway() {
    // Every desktop page (progress 0) keeps the entry; the settled -1 page (progress 1) never does.
    assertTrue(MinusOneMotion.entryInteractive(MinusOneMotion.progress(1, 0f)))
    assertTrue(MinusOneMotion.entryInteractive(MinusOneMotion.progress(3, 0f)))
    assertFalse(MinusOneMotion.entryInteractive(MinusOneMotion.progress(0, 0f)))
    assertFalse(MinusOneMotion.entryInteractive(MinusOneMotion.progress(0, -0.2f)))
    assertTrue(MinusOneMotion.entryInteractive(MinusOneMotion.progress(0, 0.6f)))
    assertFalse(MinusOneMotion.entryInteractive(MinusOneMotion.progress(0, 0.4f)))
    assertTrue(MinusOneMotion.entryInteractive(Float.NaN))
  }

  @Test fun overlapsCountFromTheSurfacesOwnBottom() {
    // Edge to edge: the window's insets are the overlaps.
    assertEquals(1000, MinusOneInsets.overlap(1000, 2424, 2424))
    assertEquals(63, MinusOneInsets.overlap(63, 2424, 2424))
    // A surface lifted 457 px off the bottom (the old 150 dp + bar): the keyboard covers only the rest,
    // and the bar not at all. Sending the raw 1000 px is what floated the composer over the keyboard.
    assertEquals(543, MinusOneInsets.overlap(1000, 2424, 2424 - 457))
    assertEquals(0, MinusOneInsets.overlap(63, 2424, 2424 - 457))
    assertEquals(0, MinusOneInsets.overlap(0, 2424, 2424))
    assertEquals(0, MinusOneInsets.overlap(-5, 2424, 2424))
    assertEquals(0, MinusOneInsets.overlap(100, 0, 0))
    // A view reported past the window bottom is treated as ending at it.
    assertEquals(100, MinusOneInsets.overlap(100, 2424, 2500))
  }

  @Test fun theShellSendsBothOverlapsMeasuredFromTheWindow() {
    assertTrue(shell.contains("val insets = v.rootWindowInsets"))
    assertTrue(shell.contains("imeBottomPx = MinusOneInsets.overlap(imeBottom, windowHeight, bottom),"))
    assertTrue(shell.contains("navBottomPx = MinusOneInsets.overlap(navBottom, windowHeight, bottom),"))
  }

  @Test fun viewportCarriesTheNavigationBarAndRejectsNegativeInsets() {
    assertTrue(SurfaceViewport(1080, 2424, 420, imeBottomPx = 1000, navBottomPx = 63).valid)
    assertFalse(SurfaceViewport(1080, 2424, 420, navBottomPx = -1).valid)
    assertEquals(0, SurfaceViewport(1080, 2424, 420).navBottomPx)
  }
}
