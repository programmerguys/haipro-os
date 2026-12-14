package org.agentos.agent.home.minusone

import java.io.File
import java.nio.file.Files
import org.agentos.agent.home.livehome.LiveHomeSwitch
import org.junit.Assert.*
import org.junit.Test

/** Feed owns the page, while Home owns the AI entry strip in both rendering modes. */
class MinusOneBottomEdgeTest {
  private val homeScreen = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
  private val entry = File("src/main/java/org/agentos/agent/home/ui/AssistantEntry.kt").readText()
  private val shell = File("src/main/java/org/agentos/agent/home/minusone/MinusOneSurfaceShell.kt").readText()

  @Test fun theEmbeddedFeedRequiresASupportedSdkAndEitherExistingOptIn() {
    val dir = Files.createTempDirectory("minus-one-switch").toFile()
    try {
      val sdk = TakuSurfaceBrokerWire.MIN_SDK
      val desktop = LiveHomeSwitch(dir)
      fun enabled(deviceSdk: Int = sdk) = MinusOneSurfaceFlag.enabled(
        dir, deviceSdk, liveDesktop = desktop.decide().mode == LiveHomeSwitch.Mode.LIVE,
      )
      assertTrue(homeScreen.contains("val liveDesktop = liveHome?.live == true"))
      assertTrue(homeScreen.contains("remember(context, liveDesktop) { MinusOneSurfaceFlag.enabled("))
      assertFalse(enabled())
      val home = File(dir, LiveHomeSwitch.FLAG_FILE).apply { writeText("") }
      assertTrue(enabled())
      assertFalse(enabled(sdk - 1))
      LiveHomeSwitch(dir) { home.lastModified() + 1 }.trip("no first frame")
      assertFalse("desktop recovery must remain native", enabled())
      File(dir, MinusOneSurfaceFlag.FILE).writeText("")
      assertTrue("an independent Feed opt-in still works", enabled())
      assertTrue(home.delete())
      assertTrue(enabled())
      assertFalse(enabled(sdk - 1))
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test fun theNativeFeedCoversStartupAndFailureWithoutAChatPage() {
    assertTrue(homeScreen.contains("if (minusOne?.live != true || feedCovered) NativeFeedPage(topInset, bottomInset)"))
    assertFalse(homeScreen.contains("AskTakuPage("))
    assertTrue(shell.contains("if (showSurface(surfacePackage)) session.onSurface(sessionId)"))
    assertTrue(shell.contains("else session.onError(TakuSurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED)"))
  }

  @Test fun allPagesKeepOneNativeEntryAndTheWorkspaceBookmark() {
    assertTrue(homeScreen.contains("val bottomInset = 150.dp + navInset"))
    assertTrue(shell.contains(".padding(bottom = bottomInset)"))
    assertTrue(shell.contains(".absolutePadding(right = rightInset)"))
    assertTrue(homeScreen.contains("AssistantEntry(scene, controller, pager.pageCount, pager.currentPage, navInset, gestures)"))
    assertFalse(homeScreen.contains("entryProgress"))
    val editing = homeScreen.substringAfter("if (controller.editingHome) {", "").trimStart()
    assertTrue(editing.startsWith("PageDots(pager.pageCount, pager.currentPage,"))
  }

  @Test fun agentIsThePrimaryActionAndTypingAndVoiceRemainAvailable() {
    assertTrue(entry.contains("val lift = (navInset - 22.dp).coerceAtLeast(0.dp)"))
    assertTrue(entry.contains(".height(lerp(70.dp, 110.dp, e) + lift)"))
    // After a Feed touch, Home gets window focus between DOWN and UP. A focus-gain
    // restart of pointerInput would discard the very first attempt to open Agent.
    assertTrue(entry.contains(".pointerInput(gestures, focusLoss)"))
    assertTrue(entry.contains("if (!window.isWindowFocused) {"))
    assertTrue(entry.contains("released = !change.isConsumed && window.isWindowFocused"))
    assertTrue(entry.contains("if (second == null) controller.openAgent()"))
    val doubleTap = entry.substringAfter("if (second == null) controller.openAgent()").substringBefore(".semantics")
    assertTrue(doubleTap.contains("secondUp.consume()"))
    assertTrue(doubleTap.contains("controller.openTextInput()"))
    assertTrue(entry.contains("onClick(openLabel) { controller.openAgent(); true }"))
    assertTrue(entry.contains("CustomAccessibilityAction(typeLabel) { controller.openTextInput(); true }"))
    assertTrue(entry.contains("onLongClick(talkLabel)"))
    assertTrue(entry.contains("if (released) controller.releaseVoiceHold() else controller.abortVoiceHold()"))
  }

  @Test fun aCoveredSurfaceIsOffscreenDormantAndCannotTakeInput() {
    for (progress in listOf(0f, 0.45f, 1f, 2f, Float.NaN)) {
      val frame = MinusOneMotion.frame(progress, visible = false)
      assertEquals(0f, frame.alpha, 0f)
      assertEquals(-1f, MinusOneMotion.offsetFraction(progress, visible = false), 0f)
      assertTrue(frame.dormant)
    }
    assertTrue(shell.contains("MinusOneMotion.offsetFraction(progress, visible = host.live && !covered)"))
    assertTrue(shell.contains("session.onProgress(progress, visible = !covered)"))
    assertTrue(shell.contains("ime.onShellVisible(visible)"))
    assertTrue(shell.contains("surfaceView.isFocusable = visible"))
  }

  @Test fun backReturnsFromFeedOnlyAfterOverlayAndOnboardingHandlers() {
    val activity = File("src/main/java/org/agentos/agent/home/HomeActivity.kt").readText()
    val gate = activity.indexOf("if (onboarding.step != null)")
    val surface = activity.indexOf("OnboardingLayer(onboarding, controller.onboarding)", gate)
    val exit = activity.indexOf("return@setContent", surface)
    assertTrue(gate >= 0 && surface > gate && exit > surface)
    assertTrue(exit < activity.indexOf("SingleHome(controller,") && exit < activity.indexOf("rememberPagerState("))
    assertFalse(homeScreen.contains("OnboardingLayer("))
    assertTrue(homeScreen.contains("val feedCovered = dragging || controller.backTargetOpen"))
    assertTrue(homeScreen.contains("state.overlayVisible || state.island == IslandMode.Expanded || state.island == IslandMode.Full"))
    assertTrue(homeScreen.contains("overlayHosts > 0 || assistantCovered || workspaceSidebar.targetState"))
    val back = homeScreen.indexOf("BackHandler(enabled = pager.currentPage == PAGE_MINUS_ONE && !feedCovered && !WindowInsets.isImeVisible)")
    assertTrue(back in 0 until homeScreen.indexOf("AssistantLayer(scene, controller)"))
    assertTrue(homeScreen.substring(back).contains("pager.animateScrollToPage(PAGE_HOME)"))
  }

  @Test fun overlapsCountFromTheSurfacesOwnBottom() {
    // Edge to edge: the window's insets are the overlaps.
    assertEquals(1000, MinusOneInsets.overlap(1000, 2424, 2424))
    assertEquals(63, MinusOneInsets.overlap(63, 2424, 2424))
    // A surface lifted 457 px off the bottom (150 dp + bar): the keyboard covers only the rest,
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
