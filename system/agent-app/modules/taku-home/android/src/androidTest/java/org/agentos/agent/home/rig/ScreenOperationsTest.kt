package org.agentos.agent.home.rig

import io.github.colonelpanic8.freefall.control.ScreenPoint
import org.agentos.agent.home.rig.RigActivity.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

internal class ScreenOperationsTest {
  @get:Rule val rig = TakuLiveRig()

  private val pad get() = rig.activity.touch
  private val list get() = rig.activity.list

  /** One image pixel covers about two screen pixels, so a point may land that far away. */
  private fun assertNear(what: String, expected: Int, actual: Float) =
    assertTrue("$what: expected $expected, got $actual", abs(expected - actual) <= 3f)

  private fun gesture(): TouchPad.Gesture {
    rig.until("the gesture to arrive") { pad.gestures.isNotEmpty() }
    return rig.main { pad.gestures.last() }
  }

  @Test fun tapLandsOnThePoint() {
    val at = rig.center(pad)
    rig.tap(at)
    rig.until("a confirmed single tap") { pad.taps == 1 }
    val seen = gesture()
    assertNear("x", at.x, seen.downX)
    assertNear("y", at.y, seen.downY)
    assertEquals(1, seen.fingers)
    rig.shot("after")
    assertEquals(0, rig.main { pad.doubleTaps + pad.longPresses })
  }

  @Test fun tapFocusesATextField() {
    rig.show(Page.FIELDS)
    rig.tap(rig.center(rig.activity.number))
    rig.until("the number field to take the focus") { rig.activity.number.isFocused }
    rig.shot("after")
  }

  @Test fun tapFocusesAWebField() {
    rig.show(Page.WEB)
    rig.tap(rig.webCenter("area"))
    rig.until("the textarea to be clicked") { rig.activity.web.isFocused }
    val end = System.currentTimeMillis() + 3_000
    while (rig.web("document.activeElement.id") != "area" && System.currentTimeMillis() < end) Thread.sleep(50)
    assertEquals("area", rig.web("document.activeElement.id"))
    rig.shot("after")
  }

  @Test fun doubleTapIsOneDoubleTap() {
    rig.tap(rig.center(pad), count = 2)
    rig.until("a double tap") { pad.doubleTaps == 1 }
    rig.shot("after")
    assertEquals("Android must not also see single taps", 0, rig.main { pad.taps })
  }

  @Test fun longPressHoldsWithoutTapping() {
    rig.longPress(rig.center(pad))
    rig.until("a long press") { pad.longPresses == 1 }
    val seen = gesture()
    assertTrue("held for ${seen.millis} ms", seen.millis >= 900)
    rig.shot("after")
    assertEquals(0, rig.main { pad.taps })
  }

  @Test fun dragFollowsTheLineBetweenItsEnds() {
    val from = ScreenPoint(200, 700)
    val to = ScreenPoint(860, 1700)
    rig.drag(from, to)
    val seen = gesture()
    rig.shot("after")
    assertNear("start x", from.x, seen.downX)
    assertNear("start y", from.y, seen.downY)
    assertNear("end x", to.x, seen.upX)
    assertNear("end y", to.y, seen.upY)
    assertEquals(1, seen.fingers)
    assertTrue("moves ${seen.moves}", seen.moves >= 5)
  }

  @Test fun scrollMovesAListBothWays() {
    rig.show(Page.LIST)
    val at = rig.center(list)
    rig.scroll(at, -0.5)
    rig.until("the list to move down") { list.firstVisiblePosition > 5 }
    rig.shot("down")
    Thread.sleep(1_500)
    val low = rig.main { list.firstVisiblePosition }
    rig.scroll(at, 0.5)
    rig.until("the list to move back up from $low") { list.firstVisiblePosition < low }
    Thread.sleep(1_500)
    rig.shot("up")
    assertTrue("Scrolling must not tap a row", rig.main { rig.activity.rows.isEmpty() })
  }

  /** The model only reads what a frame shows, so a row that no frame showed is lost. */
  @Test fun theLongestScrollSkipsNoRow() {
    rig.show(Page.LIST)
    val before = rig.main { list.lastVisiblePosition }
    rig.scroll(rig.center(list), -0.65)
    Thread.sleep(3_000)
    val after = rig.main { list.firstVisiblePosition }
    rig.note("rows 0 to $before were visible, then $after and later")
    rig.shot("after")
    assertTrue("Rows ${before + 1} to ${after - 1} were never visible", after <= before + 1)
  }

  @Test fun tapAfterAScrollHitsTheRowNowUnderThePoint() {
    rig.show(Page.LIST)
    rig.scroll(rig.center(list), -0.4)
    Thread.sleep(1_500)
    val (row, at) = rig.main { list.firstVisiblePosition + 3 to list.getChildAt(3) }.let { (row, view) -> row to rig.center(view) }
    rig.tap(at)
    rig.until("row $row to be tapped") { rig.activity.rows == listOf(row) }
    rig.shot("after")
  }

  @Test fun pinchMovesTwoFingersApartOrTogether() {
    for (direction in listOf("in", "out")) {
      rig.main { pad.gestures.clear() }
      rig.zoom(direction, rig.center(pad), "large")
      val seen = gesture()
      assertEquals(2, seen.fingers)
      val (first, last) = checkNotNull(seen.spans)
      assertTrue("$direction: span $first to $last", if (direction == "in") last > first * 1.9 else last < first / 1.9)
    }
  }

  /** The model sees nothing happen when the content changes by less than this. */
  private fun noticeable(direction: String, zoom: Float) = if (direction == "in") zoom >= 1.2f else zoom <= 1 / 1.2f

  private fun assertEverySizeZooms(at: ScreenPoint, reset: (String) -> Unit, zoom: () -> Float) {
    val seen = mutableMapOf<String, Float>()
    for (direction in listOf("in", "out")) for (size in listOf("small", "medium", "large")) {
      reset(direction)
      rig.zoom(direction, at, size)
      Thread.sleep(600)
      seen["$direction $size"] = zoom()
      rig.shot("$direction-$size", settle = 0)
    }
    rig.note("$seen")
    assertTrue("$seen", seen.all { (name, value) -> noticeable(name.substringBefore(' '), value) })
  }

  @Test fun everyPinchSizeZoomsANativeView() =
    assertEverySizeZooms(rig.center(pad), reset = { rig.main { pad.zoom = 1f; pad.invalidate() } }, zoom = { rig.main { pad.zoom } })

  @Test fun everyPinchSizeZoomsAWebPage() {
    rig.show(Page.WEB)
    var before = 1f
    fun scale() = rig.web("visualViewport.scale").toFloat()
    assertEverySizeZooms(
      rig.webCenter("area"),
      // The page starts at its smallest scale, so zooming out needs room first.
      reset = { direction ->
        rig.main { while (rig.activity.web.zoomOut()) Unit; if (direction == "out") repeat(3) { rig.activity.web.zoomIn() } }
        Thread.sleep(600)
        before = scale()
      },
      zoom = { scale() / before },
    )
  }

  @Test fun backReachesTheApp() {
    rig.back()
    rig.until("Back") { rig.activity.backs == 1 }
    rig.shot("after")
    assertEquals(rig.activity.packageName, rig.front())
  }

  @Test fun homeLeavesTheAppAndTheSessionSeesTheLauncher() {
    rig.home()
    rig.until("the app to leave the foreground") { !rig.activity.resumed }
    rig.untilFront(HOME)
    rig.frame()
    rig.shot("after")
    assertTrue(rig.sharing)
  }

  @Test fun anAppOpensByItsChineseNameOnAnEnglishPhone() {
    rig.untilAppsAreKnown()
    // A permission dialog is a protected window, so an app that asks on its first start ends the session.
    for (app in listOf("com.android.contacts", "com.android.calendar")) {
      rig.shell("pm grant $app android.permission.POST_NOTIFICATIONS")
    }
    assertNull(rig.open("通讯录"))
    rig.untilFront("com.android.contacts")
    rig.frame()
    rig.shot("contacts", settle = 3_000)
    assertTrue(rig.sharing)
    assertNull(rig.open("the Calendar app"))
    rig.untilFront("com.android.calendar")
    rig.frame()
    rig.shot("calendar", settle = 3_000)
    assertFalse(rig.main { rig.activity.resumed })
  }

  @Test fun openingWhatIsMissingOrUnclearChangesNothing() {
    rig.untilAppsAreKnown()
    val answers = listOf("小红书", "a").associateWith(rig::open)
    Thread.sleep(1_000)
    rig.shot("after")
    assertTrue("$answers", answers.getValue("小红书").orEmpty().startsWith("No installed app"))
    assertTrue("$answers", answers.getValue("a").orEmpty().startsWith("Several apps fit"))
    assertEquals(rig.activity.packageName, rig.front())
    assertTrue("The session must survive a refusal", rig.sharing)
  }

  /** Android would answer with a system dialog, which is protected and ends the session. */
  @Test fun aPausedAppIsNotOpened() {
    rig.untilAppsAreKnown()
    rig.shell("pm suspend com.android.calendar")
    try {
      val answer = rig.open("Calendar").orEmpty()
      assertTrue(answer, answer.contains("paused"))
      Thread.sleep(1_000)
      assertEquals(rig.activity.packageName, rig.front())
      assertTrue(rig.sharing)
    } finally {
      rig.shell("pm unsuspend com.android.calendar")
    }
  }

  private companion object {
    const val HOME = "com.android.launcher3"
  }
}
