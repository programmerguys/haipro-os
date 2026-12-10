// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-2: the invocation's target, its one-shot rule, the label's copy, and red lines R1 / R12. */
class AskTargetsTest {
  private val words = RefLabels.Words(
    windowContent = { "窗口内容 · $it 字" }, windowScreenshot = "窗口截图", currentScreen = "当前屏幕", writable = "可写回",
    fieldAtCursor = "输入框 · 光标处", selectionChars = { "$it 个字符" }, shareCount = { "$it 项" },
  )

  private fun facts(blocked: Boolean = false, chars: Int = 118, editable: FusionInvocation.EditableNode? = null) =
    FusionInvocation.AssistFacts("微信", "com.tencent.mm", "周末局", chars, blocked, editable)

  private fun read(complete: Boolean = true, f: FusionInvocation.AssistFacts = facts()) = AssistFactsReader.Read(f, complete, 40)

  @Test fun theSideKeyTargetIsTheScreenAndItsLabelMatchesFrameA2() {
    val t = AskTargets()
    t.begin("inv-1")
    t.facts("inv-1", read(), null)
    val current = t.state.value!!
    assertEquals(FusionTarget.Screen("微信", "周末局", 118, true), current.target)
    assertEquals(RefLabels.Label(RefLabels.Icon.Window, "微信 · 周末局", null, "窗口内容 · 118 字"), RefLabels.label(current, words))
    assertEquals(current.target!!.toJson().toString(), t.extra("inv-1", 0)!!.toString())
  }

  @Test fun anIncompleteOrBlockedPageSaysWindowScreenshot() {
    val t = AskTargets()
    t.begin("inv-1")
    t.facts("inv-1", read(complete = false), null)
    assertEquals("窗口截图", RefLabels.label(t.state.value, words)!!.sub)
    assertEquals("an unfinished count is never sent as a number", 0, (t.state.value!!.target as FusionTarget.Screen).chars)
    t.begin("inv-2")
    t.facts("inv-2", read(f = facts(blocked = true)), null)
    assertEquals("窗口截图", RefLabels.label(t.state.value, words)!!.sub)
    assertFalse((t.state.value!!.target as FusionTarget.Screen).hasShot)
    t.begin("inv-3")
    assertEquals("before the page is read", RefLabels.Label(RefLabels.Icon.Window, "当前屏幕", null, "窗口截图"), RefLabels.label(t.state.value, words))
  }

  @Test fun fm3sFieldReplacesTheScreen() {
    val t = AskTargets()
    t.begin("inv-1")
    val field = FusionTarget.Field("飞书", "com.ss.android.lark", "Ricky", "Ricky", writable = true)
    t.facts("inv-1", read(), { field })
    assertEquals(field, t.state.value!!.target)
    assertEquals(RefLabels.Label(RefLabels.Icon.Pencil, "飞书 · Ricky", "可写回", "输入框 · 光标处"), RefLabels.label(t.state.value, words))
    t.begin("inv-2")
    t.facts("inv-2", read(), { throw IllegalStateException("resolver broke") })
    assertTrue("a resolver that throws leaves the screen", t.state.value!!.target is FusionTarget.Screen)
  }

  @Test fun detachIsForThisMessageAndExtraIsOneShot() {
    val t = AskTargets()
    t.begin("inv-1")
    t.facts("inv-1", read(), null)
    assertNull("another invocation (or none) never gets this target", t.extra("inv-0", 0))
    assertNull(t.extra(null, 0))
    t.detach()
    assertNull("after ×: no target for the gateway", t.extra("inv-1", 0))
    assertNull("after ×: no label", RefLabels.label(t.state.value, words))
    t.begin("inv-1")
    assertNull("the same invocation again keeps the ×", t.extra("inv-1", 0))
    t.end()
    assertNull(t.state.value)
  }

  @Test fun aLateReadOfAnOlderInvocationIsDropped() {
    val t = AskTargets()
    t.begin("inv-1")
    t.begin("inv-2")
    t.facts("inv-1", read(), null)
    assertNull(t.state.value!!.target)
  }

  @Test fun extraWaitsForThePageButNotForever() {
    val t = AskTargets()
    t.begin("inv-1")
    val pool = Executors.newSingleThreadExecutor()
    val answer = pool.submit<String?> { t.extra("inv-1", 2_000)?.toString() }
    Thread.sleep(50)
    t.facts("inv-1", read(), null)
    assertNotNull("released as soon as the page is read", answer.get(1, TimeUnit.SECONDS))
    t.begin("inv-2")
    val started = System.nanoTime()
    assertNull(t.extra("inv-2", 120))
    assertTrue("gave up after the wait", (System.nanoTime() - started) / 1_000_000 in 100..1_000)
    pool.shutdown()
  }

  @Test fun entryPartTargetsDrawTheirOwnLines() {
    val t = AskTargets()
    t.overlay(FusionTarget.Selection("浏览器", "x".repeat(78), readOnly = true), FusionSurfaces.Cause.UserSelectionMenu)
    assertEquals(RefLabels.Label(RefLabels.Icon.At, "浏览器", null, "78 个字符"), RefLabels.label(t.state.value, words))
    assertNull("an intent target never rides on a system invocation's receive", t.extra("inv-1", 0))
    t.overlay(FusionTarget.Share("link", "一篇文章", "", 1), FusionSurfaces.Cause.UserShare)
    assertEquals("1 项", RefLabels.label(t.state.value, words)!!.sub)
  }

  @Test fun titleLineClipsEachHalf() {
    assertEquals("微信 · 周末局", RefLabels.titleLine(" 微信 ", "周末局", "当前屏幕"))
    assertEquals("微信", RefLabels.titleLine("微信", "微信", "当前屏幕"))
    assertEquals("当前屏幕", RefLabels.titleLine("", "", "当前屏幕"))
    val long = "长".repeat(40)
    assertEquals("长".repeat(24) + " · " + "长".repeat(24), RefLabels.titleLine(long, long + "x", "当前屏幕"))
  }

  @Test fun theAccessoryKeepsTheChipsPromise() {
    val t = AskTargets()
    t.begin("inv-1")
    val c = t.state.value
    assertFalse("no screenshot kept yet", AskAccessory.shows(c, quickDispatch = true, attachedInvocation = null))
    assertFalse("another invocation's screenshot", AskAccessory.shows(c, true, "inv-0"))
    assertFalse("not quick dispatch", AskAccessory.shows(c, false, "inv-1"))
    assertTrue(AskAccessory.shows(c, true, "inv-1"))
    t.detach()
    assertFalse(AskAccessory.shows(t.state.value, true, "inv-1"))
    t.overlay(FusionTarget.Selection("浏览器", "abc", true), FusionSurfaces.Cause.UserSelectionMenu)
    assertTrue("an entry part's target shows at once", AskAccessory.shows(t.state.value, false, null))
  }

  @Test fun fusionHostFindsThePartByItsContractName() {
    assertTrue("ask.AskPart" in org.agentos.agent.home.fusion.core.FusionHost.PARTS)
    val type = Class.forName("org.agentos.agent.home.fusion.ask.AskPart", false, javaClass.classLoader)
    assertTrue(org.agentos.agent.home.fusion.core.FusionHost.Part::class.java.isAssignableFrom(type))
    assertNotNull("a Kotlin object: FusionHost takes its INSTANCE", type.getField("INSTANCE"))
  }

  /** R1: the ask bar opens only for causes the matrix allows; a hint only as a user action's result. */
  @Test fun redLineR1() {
    val allowedBar = FusionSurfaces.Cause.values().filter { FusionSurfaces.allowed(FusionSurfaces.Surface.AskBar, it) }.toSet()
    assertEquals(setOf(FusionSurfaces.Cause.UserKey, FusionSurfaces.Cause.UserTouch, FusionSurfaces.Cause.UserSelectionMenu,
      FusionSurfaces.Cause.UserShare), allowedBar)
    assertTrue(FusionSurfaces.allowed(FusionSurfaces.Surface.Hint, FusionSurfaces.Cause.UserActionResult))
    // The ask sources open no window and no Activity of their own (redline_scan covers addView / startActivity too).
    for (file in askSources()) {
      val code = file.readText()
      for (banned in listOf("addView(", "startActivity", "addOverlayView", "startFusionActivity", "TYPE_APPLICATION_OVERLAY"))
        assertFalse("${file.name} uses $banned", code.contains(banned))
    }
  }

  /** R12: nothing here takes the user out of the app they are in (no Activity, no new task, no island expand). */
  @Test fun redLineR12() {
    for (file in askSources()) {
      val code = file.readText()
      for (banned in listOf("FLAG_ACTIVITY_NEW_TASK", "ACTION_MAIN", "openConversation(", ".expand(", "Vibrator", "performHapticFeedback"))
        assertFalse("${file.name} uses $banned", code.contains(banned))
    }
  }

  private fun askSources(): List<File> {
    val dir = File("src/main/java/org/agentos/agent/home/fusion/ask")
    val files = dir.listFiles { f -> f.name.endsWith(".kt") }?.toList().orEmpty()
    assertTrue("found the ask sources from ${File(".").absolutePath}", files.size >= 6)
    return files
  }
}
