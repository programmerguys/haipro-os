package org.agentos.agent.home.livehome

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** The hot cut's still frame (LiveCutCover) against fake views, bitmaps and timers. */
class LiveCutCoverTest {
  private class Shot(val id: Int)

  private class FakeOps : LiveCutCover.Ops<Shot> {
    var nextId = 0
    /** Null makes capture fail (not laid out, hidden, or the draw threw). */
    var capturable = true
    val onScreen = mutableListOf<Shot>()
    val released = mutableListOf<Shot>()
    val fades = mutableMapOf<Shot, () -> Unit>()
    val timers = mutableListOf<Pair<Long, () -> Unit>>()
    var log = mutableListOf<String>()

    override fun capture(): Shot? = if (capturable) Shot(++nextId).also { log += "capture:${it.id}" } else null
    override fun show(shot: Shot) { onScreen += shot; log += "show:${shot.id}" }
    override fun reveal(shot: Shot, done: () -> Unit) { fades[shot] = done; log += "reveal:${shot.id}" }
    override fun release(shot: Shot) {
      assertFalse("released once: ${shot.id}", shot in released)
      released += shot; onScreen -= shot; fades -= shot; log += "release:${shot.id}"
    }
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
      val entry = delayMs to task
      timers += entry
      return { timers.remove(entry) }
    }
    fun fire(delayMs: Long) {
      val due = timers.filter { it.first == delayMs }
      timers.removeAll(due)
      due.forEach { it.second() }
    }
    fun endFade(shot: Shot) = fades[shot]!!.invoke()
  }

  private val ops = FakeOps()
  private var uncovered = 0
  private val cover = LiveCutCover(ops) { uncovered++ }

  @Test fun aCutKeepsTheLastFrameOnTopUntilTheFirstFrameThenFadesAndFreesIt() {
    cover.beforeReload()
    val shot = cover.cover!!
    assertEquals(listOf(shot), ops.onScreen)
    assertTrue(cover.pending)
    assertEquals(listOf(LiveCutCover.TIMEOUT_MS), ops.timers.map { it.first })

    cover.onFirstFrame()
    assertNull(cover.cover)
    assertSame(shot, cover.fading)
    assertEquals(1, uncovered)
    assertEquals("timeout cancelled, guard armed", listOf(LiveCutCover.GUARD_MS), ops.timers.map { it.first })
    assertEquals(listOf(shot), ops.onScreen)

    ops.endFade(shot)
    assertEquals(listOf(shot), ops.released)
    assertTrue(ops.onScreen.isEmpty())
    assertNull(cover.fading)
    assertTrue("guard cancelled", ops.timers.isEmpty())
  }

  @Test fun theFadeIsTheBriefsNativeCrossFade() {
    assertEquals(250L, LiveCutCover.FADE_MS)
    assertEquals(2_500L, LiveCutCover.TIMEOUT_MS)
    val host = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeHost.kt").readText()
    assertTrue(host.contains("animate().alpha(0f).setDuration(LiveCutCover.FADE_MS).setInterpolator(DecelerateInterpolator()).withEndAction(done)"))
  }

  @Test fun noFirstFrameWithinTheTimeoutStillTakesThePictureAway() {
    cover.beforeReload()
    val shot = cover.cover!!
    ops.fire(LiveCutCover.TIMEOUT_MS)
    assertFalse(cover.pending)
    assertEquals(1, uncovered)
    assertSame(shot, cover.fading)
    // The fade's end never comes (the view left the window mid-animation): the guard frees it.
    ops.fire(LiveCutCover.GUARD_MS)
    assertEquals(listOf(shot), ops.released)
    assertNull(cover.fading)
    assertTrue(ops.timers.isEmpty())
    // A late first frame changes nothing.
    cover.onFirstFrame()
    assertEquals(1, uncovered)
  }

  @Test fun aSecondCutBeforeTheFirstDrewKeepsTheRealFrameAndRestartsTheTimeout() {
    cover.beforeReload()
    val first = cover.cover!!
    cover.beforeReload()
    assertSame("the view under the picture is blank: never captured again", first, cover.cover)
    assertEquals(1, ops.nextId)
    assertEquals("one timeout, restarted", listOf(LiveCutCover.TIMEOUT_MS), ops.timers.map { it.first })
    cover.onFirstFrame()
    ops.endFade(first)
    assertEquals(listOf(first), ops.released)
    assertEquals(1, uncovered)
  }

  @Test fun aCutDuringTheFadeReplacesThePictureNewOnTopFirstAndFreesTheOld() {
    cover.beforeReload()
    val first = cover.cover!!
    cover.onFirstFrame()
    ops.log.clear()
    cover.beforeReload()
    val second = cover.cover!!
    assertNotSame(first, second)
    assertEquals("new still shown before the fading one goes: nothing blank between",
      listOf("capture:2", "show:2", "release:1"), ops.log)
    assertNull(cover.fading)
    assertEquals(listOf(LiveCutCover.TIMEOUT_MS), ops.timers.map { it.first })
    // The cancelled fade reporting its end late must not free the new picture.
    cover.onFirstFrame()
    ops.endFade(second)
    assertEquals(listOf(first, second), ops.released)
    assertTrue(ops.onScreen.isEmpty())
  }

  @Test fun manyQuickCutsLeakNothing() {
    repeat(20) { i ->
      cover.beforeReload()
      if (i % 3 == 0) cover.beforeReload()
      cover.onFirstFrame()
      if (i % 2 == 0) ops.endFade(cover.fading!!)
    }
    cover.clear()
    assertEquals(ops.nextId, ops.released.size)
    assertTrue(ops.onScreen.isEmpty())
    assertTrue(ops.timers.isEmpty())
    assertNull(cover.cover); assertNull(cover.fading)
  }

  @Test fun clearFreesEverythingAndEndsAPendingCut() {
    cover.beforeReload()
    val shot = cover.cover!!
    cover.clear()
    assertEquals(listOf(shot), ops.released)
    assertFalse(cover.pending)
    assertEquals(1, uncovered)
    assertTrue(ops.timers.isEmpty())
    cover.clear()
    assertEquals("idempotent", 1, uncovered)
    // Clearing mid-fade frees the fading picture and its guard too.
    cover.beforeReload(); cover.onFirstFrame()
    val fading = cover.fading!!
    cover.clear()
    assertTrue(fading in ops.released)
    assertTrue(ops.timers.isEmpty())
  }

  @Test fun noPictureStillWaitsSoTheChromeSettles() {
    ops.capturable = false
    cover.beforeReload()
    assertNull(cover.cover)
    assertTrue(cover.pending)
    ops.fire(LiveCutCover.TIMEOUT_MS)
    assertEquals(1, uncovered)
    assertTrue(ops.released.isEmpty())
    // A failed capture during a fade leaves that fade running to its end.
    ops.capturable = true
    cover.beforeReload(); cover.onFirstFrame()
    val fading = cover.fading!!
    ops.capturable = false
    cover.beforeReload()
    assertSame(fading, cover.fading)
    ops.endFade(fading)
    assertEquals(listOf(fading), ops.released)
  }

  @Test fun theHostCoversOnlyAVisibleLaidOutFrameAndTearsDownOnEveryExit() {
    val host = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeHost.kt").readText()
    assertTrue(host.contains("if (!ready || !holder.isAttachedToWindow || !holder.isShown || content.width <= 0 || content.height <= 0) return null"))
    // The reload hook: registered with the host, removed on dispose; marks the chrome stale before capturing.
    assertTrue(host.contains("ReactReloads.join(reloads)"))
    val dispose = host.substring(host.indexOf("fun dispose()"), host.indexOf("private fun fail("))
    assertTrue(dispose.contains("ReactReloads.leave(reloads)"))
    assertTrue(dispose.contains("cover.clear()"))
    val before = host.substring(host.indexOf("override fun beforeReload()"), host.indexOf("override fun afterReload()"))
    assertTrue(before.indexOf("LiveChrome.markStale()") in 0 until before.indexOf("cover.beforeReload()"))
    val fallBack = host.substring(host.indexOf("private fun fallBack()"), host.indexOf("private fun stopSurface()"))
    assertTrue("watchdog, native failure, JS and golden fallbacks clear the still", fallBack.contains("cover.clear()"))
    val ready = host.substring(host.indexOf("LiveHomeRuntime.Signal.Ready ->"), host.indexOf("is LiveHomeRuntime.Signal.Fallback"))
    assertTrue(ready.contains("cover.onFirstFrame()"))
    // Leaving the window takes the still with it; the still never takes touches or focus.
    assertTrue(host.contains("LiveHomeFrame(activity) { cover.clear() }"))
    assertTrue(host.contains("override fun onDetachedFromWindow() {\n    onDetached()"))
    for (pin in listOf("isClickable = false", "isFocusable = false", "isFocusableInTouchMode = false",
      "override fun dispatchTouchEvent(event: MotionEvent?): Boolean = false")) assertTrue(pin, host.contains(pin))
    // Released off the view before recycling, and the capture never throws out.
    val release = host.substring(host.indexOf("override fun release(shot: Shot)"), host.indexOf("override fun schedule("))
    assertTrue(release.indexOf("setImageDrawable(null)") < release.indexOf("shot.bitmap.recycle()"))
    assertTrue(host.contains("Bitmap.createBitmap(picture, width, height, Bitmap.Config.ARGB_8888)"))
    assertTrue(host.contains("} catch (e: OutOfMemoryError) {"))
  }

  @Test fun theReloadRelayLetsHomeJoinWithoutTheHotBundleRuntime() {
    val runtime = File("../../taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleRuntime.kt").readText()
    assertTrue(runtime.contains("reloadParticipants.add(ReactReloads.relay)"))
    // Same main-thread turn as the reload call.
    assertTrue(runtime.contains("reloadParticipants.beforeReload()\n      val task = try { host.reload(reason) }"))
  }
}
