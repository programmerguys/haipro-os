// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import java.lang.reflect.Proxy
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionSurfaces.Cause
import org.agentos.agent.home.fusion.core.FusionSurfaces.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Red line R1 (contract §2.8): the surface × cause matrix, every one of the 56 pairs (15 legal). */
class FusionSurfacesTest {
  private val legal = mapOf(
    Surface.Hint to setOf(Cause.UserActionResult, Cause.TaskFailureOutsideChat),
    Surface.NeedsCard to setOf(Cause.TaskNeeds),
    Surface.ReplyCard to setOf(Cause.UserTouch, Cause.UserKey, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.AskBar to setOf(Cause.UserKey, Cause.UserTouch, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.DraftCard to setOf(Cause.UserActionResult),
    Surface.SelectionBar to setOf(Cause.UserSelectionMenu),
    Surface.ShareCard to setOf(Cause.UserShare),
    Surface.Wheel to setOf(Cause.UserTouch),
  )

  @Test fun theMatrixIsExactlyTheContractTable() {
    assertEquals(8, Surface.values().size)
    assertEquals(7, Cause.values().size)
    var allowed = 0
    for (surface in Surface.values()) for (cause in Cause.values()) {
      val expected = legal.getValue(surface).contains(cause)
      assertEquals("$surface × $cause", expected, FusionSurfaces.allowed(surface, cause))
      if (expected) allowed++
    }
    assertEquals(15, allowed)
  }

  @Test fun showRunsLegalPairsAndThrowsForEveryOtherPair() {
    for (surface in Surface.values()) for (cause in Cause.values()) {
      var ran = false
      if (legal.getValue(surface).contains(cause)) {
        assertEquals(7, FusionSurfaces.show(surface, cause) { ran = true; 7 })
        assertTrue(ran)
      } else {
        try {
          FusionSurfaces.show(surface, cause) { ran = true }
          fail("$surface × $cause must throw")
        } catch (expected: IllegalStateException) {
          assertTrue(expected.message!!.startsWith("FUSION_SURFACE_CAUSE"))
        }
        assertEquals("$surface × $cause ran its block", false, ran)
      }
    }
  }

  /** An instance without running its constructor (android.jar's constructors are stubs in JVM tests). */
  private fun <T> blank(type: Class<T>): T {
    val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = field.get(null)
    return type.cast(unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
  }

  private class RecordingContext : ContextWrapper(null) {
    val started = mutableListOf<Intent>()
    override fun startActivity(intent: Intent, options: Bundle?) { started += intent }
  }

  private fun recordingWindowManager(added: MutableList<View>): WindowManager =
    Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
      if (method.name == "addView") added += args[0] as View
      null
    } as WindowManager

  @Test fun theEntryPointsAddAWindowOrStartAnActivityOnlyForALegalPair() {
    val added = mutableListOf<View>()
    val wm = recordingWindowManager(added)
    val view = blank(View::class.java)
    val params = blank(WindowManager.LayoutParams::class.java)
    val context = blank(RecordingContext::class.java).also { it.javaClass.getDeclaredField("started").apply { isAccessible = true }.set(it, mutableListOf<Intent>()) }
    val intent = blank(Intent::class.java)

    FusionSurfaces.addOverlayView(wm, view, params, Surface.ReplyCard, Cause.UserKey)
    assertEquals(listOf(view), added)
    FusionSurfaces.startFusionActivity(context, intent, Surface.AskBar, Cause.UserSelectionMenu)
    assertEquals(listOf(intent), context.started)

    for ((surface, cause) in listOf(Surface.NeedsCard to Cause.UserKey, Surface.Wheel to Cause.TaskNeeds)) {
      try {
        FusionSurfaces.addOverlayView(wm, view, params, surface, cause)
        fail("$surface × $cause must throw")
      } catch (expected: IllegalStateException) {
        assertTrue(expected.message!!.startsWith("FUSION_SURFACE_CAUSE"))
      }
      try {
        FusionSurfaces.startFusionActivity(context, intent, surface, cause)
        fail("$surface × $cause must throw")
      } catch (expected: IllegalStateException) {
        assertTrue(expected.message!!.startsWith("FUSION_SURFACE_CAUSE"))
      }
    }
    assertEquals("nothing added for an illegal pair", 1, added.size)
    assertEquals("nothing started for an illegal pair", 1, context.started.size)

    // The notch line is not a surface: the admission table decides it, so it takes no cause.
    FusionSurfaces.addLineView(wm, view, params)
    assertEquals(2, added.size)
  }

  @Test fun nothingAppearsOnItsOwnForADoneTask() {
    // R3: no cause stands for "a task finished"; a finished task can never open a card by itself.
    assertTrue(Cause.values().none { it.name.contains("Done") || it.name.contains("Complete") })
  }
}
