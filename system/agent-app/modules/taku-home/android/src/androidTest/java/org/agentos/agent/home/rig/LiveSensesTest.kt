package org.agentos.agent.home.rig

import android.app.AlertDialog
import org.agentos.agent.home.rig.RigActivity.Page
import org.agentos.agent.live.control.FrameFence.Cause
import org.agentos.agent.live.control.ScreenPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** What a session notices without a model: the user's hand, a screen that has moved on, and what the app says about itself. */
internal class LiveSensesTest {
  @get:Rule val rig = TakuLiveRig()

  @Test fun onlyTheUsersOwnFingerCounts() {
    val pad = rig.activity.touch
    val middle = rig.center(pad)
    rig.tap(middle)
    rig.drag(ScreenPoint(middle.x, middle.y + 400), ScreenPoint(middle.x, middle.y - 400))
    rig.until("our own gestures") { pad.gestures.size == 2 }
    Thread.sleep(300)
    assertEquals("Our own gestures are not the user's", emptyList<Long>(), rig.touches.toList())
    rig.finger(middle)
    rig.until("the finger on the app") { pad.gestures.size == 3 }
    assertEquals(1, rig.touches.size)
    rig.finger(middle, holdMs = 300, to = ScreenPoint(middle.x, middle.y - 500))
    rig.until("the finger's swipe") { pad.gestures.size == 4 }
    assertEquals("One swipe is one touch", 2, rig.touches.size)
    rig.note("heard of a finger after ${rig.touches} ms")
  }

  @Test fun aTouchIsNoticedInAnotherAppAndOnItsDialogs() {
    rig.shell("am start -W -a android.settings.SETTINGS")
    rig.untilFront("com.android.settings")
    Thread.sleep(1_000)
    rig.frame()
    rig.finger(ScreenPoint(540, 1_300))
    rig.until("the finger") { rig.touches.size == 1 }
  }

  @Test fun anotherWindowMakesEveryPictureLate() {
    val middle = rig.center(rig.activity.touch)
    val seen = rig.picture()
    assertNull(rig.late(seen, middle))
    val dialog = rig.main { AlertDialog.Builder(rig.activity).setTitle("Wait").setMessage("Something came up").setPositiveButton("OK", null).show() }
    rig.until("the dialog to count") { rig.late(seen, middle) == Cause.WINDOW }
    val after = generateSequence { runCatching { rig.picture() }.getOrNull() ?: 0L }.take(8).first { it > seen }
    assertNull(rig.late(after, middle))
    rig.main { dialog.dismiss() }
  }

  @Test fun aScrollMakesTheListLateAndNothingElse() {
    rig.show(Page.LIST)
    Thread.sleep(600)
    rig.picture()
    val seen = rig.picture()
    val list = rig.center(rig.activity.list)
    assertNull(rig.late(seen, list))
    rig.main { rig.activity.list.smoothScrollBy(700, 250) }
    rig.until("the scroll to count") { rig.late(seen, list) == Cause.SCROLL }
    Thread.sleep(600)
    assertEquals(Cause.SCROLL, rig.late(seen, list))
    // The status bar is not part of the list.
    assertNull(rig.late(seen, ScreenPoint(540, 30)))
    rig.picture()
    assertNull(rig.late(rig.picture(), list))
  }

  @Test fun aRowThatWasTappedReadsDifferently() {
    rig.show(Page.LIST)
    Thread.sleep(600)
    rig.frame()
    val before = rig.outline()
    assertTrue(before.list(), before.rich)
    val row = before.elements.first { it.name == "Row 3" }
    rig.tap(row.point)
    rig.until("the row") { rig.activity.rows == listOf(3) }
    Thread.sleep(300)
    val after = rig.outline()
    assertEquals(listOf("“Row 3”变成“Row 3 tapped”"), after.changesSince(before).lines)
    assertFalse(after.still(row.point, before))
    assertTrue(after.still(before.elements.first { it.name == "Row 7" }.point, before))
  }

  @Test fun aPasswordIsNeverRead() {
    rig.show(Page.FIELDS)
    Thread.sleep(500)
    rig.tap(rig.center(rig.activity.password))
    rig.type("hunter2secret")
    rig.until("the password") { rig.activity.password.text.toString() == "hunter2secret" }
    rig.tap(rig.center(rig.activity.line))
    rig.type("visible words")
    rig.until("the line") { rig.activity.line.text.toString() == "visible words" }
    Thread.sleep(400)
    rig.frame()
    val all = rig.outline().elements.joinToString("\n")
    rig.note(rig.outline().list() + "\n\n" + all)
    assertTrue(all, "visible words" in all)
    assertTrue(all, "password" in all)
    assertFalse(all, "hunter2" in all || "secret" in all)
  }

  /** Not a check: how long real apps take to describe themselves, and what is left of it. */
  @Test fun whatAppsSayAboutThemselves() {
    val apps = listOf("android.settings.SETTINGS", "android.settings.SOUND_SETTINGS", "android.settings.DISPLAY_SETTINGS", "android.intent.action.SHOW_ALARMS", "android.settings.APPLICATION_SETTINGS")
    val seen = mutableListOf<String>()
    for (app in apps) {
      rig.shell("am start -W -a $app")
      Thread.sleep(1_800)
      val times = (1..5).map {
        rig.frame()
        // The same screen is not read twice. A window that blinks makes it new.
        val start = System.nanoTime()
        rig.outline()
        (System.nanoTime() - start) / 1_000
      }
      val outline = rig.outline()
      seen += "$app: $times us, ${outline.elements.size} elements, ${outline.controls.size} controls, rich ${outline.rich}\n${outline.list()}\n"
      rig.shot(app.substringAfterLast('.'))
    }
    rig.note(seen.joinToString("\n"))
  }
}
