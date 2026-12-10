// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.fusion.core.FusionPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One hold's controller with a hand-driven clock, timer and model. */
internal class WheelRig(
  var policy: FusionPolicy = FusionPolicy.builtin(),
  var where: WheelWhere = WheelWhere(WheelLayouts.SURFACE_APP),
  var facts: WheelFacts? = null,
) {
  var now = 1_000L
  var whereReads = 0
  val requests = ArrayList<JSONObject>()
  val answers = ArrayList<(JSONObject?) -> Unit>()
  val timers = ArrayList<Pair<Long, () -> Unit>>()
  val controller = WheelController(
    policy = { policy },
    where = { whereReads++; where },
    facts = { facts },
    recommend = { args, done -> requests += args; answers += done },
    clock = { now },
    later = { delay, block -> timers += (now + delay) to block },
  )

  fun gesture(id: String = "gesture-0001", source: String = "system", held: Boolean = true, menu: Boolean = false) =
    WheelGesture(id, source, held, menu)

  /** Moves the clock to [at] and fires every timer due by then. */
  fun advanceTo(at: Long) {
    now = at
    val due = timers.filter { it.first <= at }
    timers.removeAll(due)
    due.forEach { it.second() }
  }
}

/** FM-6A local DoD, red line R9: the model only ranks. Every way a recommendation can go wrong leaves the default wheel. */
class WheelRecommendTest {
  private val builtin = FusionPolicy.builtin()
  private val base = WheelLayouts.resolve(WheelWhere("app", "com.tencent.mm"), builtin)!!
  private val mail = WheelLayouts.resolve(WheelWhere("app", "com.google.android.gm"), builtin)!!
  private val page = WheelFacts("Chrome", "Quiet software", "Most assistants compete for attention.")
  private val defaultKeys = listOf("ask", "shot", "rec", "save", "tr")

  private fun assertDefaultWheel(hold: WheelHold?, fallback: String = "summary") {
    assertNotNull(hold)
    assertEquals(defaultKeys, hold!!.layout.keys.map { it.id })
    assertEquals(fallback, hold.slot.item)
    assertEquals(fallback, hold.slot.fallback)
  }

  @Test fun theRequestCarriesOnlyTheThreeFactsAndNeverMoreThan700CodePoints() {
    val long = WheelFacts(" 浏览器 ", "标题".repeat(300), "字".repeat(699) + "😀" + "后面的都不发")
    val request = WheelRecommend.request(base, long)!!
    assertEquals(setOf("layout", "candidates", "default", "waitMs", "app", "title", "text"), request.keys().asSequence().toSet())
    assertEquals(400L, request.getLong("waitMs"))
    assertEquals("base", request.getString("layout"))
    assertEquals("summary", request.getString("default"))
    assertEquals(listOf("summary", "reply", "explain"), (0 until request.getJSONArray("candidates").length()).map { request.getJSONArray("candidates").getString(it) })
    assertEquals("浏览器", request.getString("app"))
    assertEquals(200, request.getString("title").codePointCount(0, request.getString("title").length))
    val text = request.getString("text")
    assertEquals(700, text.codePointCount(0, text.length))
    assertTrue(text.endsWith("😀"))
  }

  @Test fun noRequestWithoutSomethingToRankOnOrWithRecommendationsOff() {
    assertNull(WheelRecommend.request(base, null))
    assertNull(WheelRecommend.request(base, WheelFacts()))
    assertNull(WheelRecommend.request(base, WheelFacts("  ", "\n", "")))
    assertNotNull(WheelRecommend.request(base, WheelFacts(windowTitle = "t")))
    assertNull(WheelRecommend.request(base.copy(recommendWaitMs = 0), page))
    assertNull(WheelRecommend.request(base.copy(keys = base.keys.filter { it != WheelKey.Rec }), page))
  }

  @Test fun anAnswerInTimeChangesOnlyWhatTheRecommendedKeyShows() {
    val waiting = WheelRecommend.waiting(base, 1_000)
    assertEquals(RecSlot("summary", "summary", RecSlot.Phase.Waiting, 1_400), waiting)
    assertEquals(RecSlot("summary", "reply", RecSlot.Phase.Recommended, 1_400), WheelRecommend.answered(waiting, "reply", 1_399))
    // Exactly at the deadline still counts; one millisecond later does not.
    assertEquals("reply", WheelRecommend.answered(waiting, "reply", 1_400).item)
    assertEquals(RecSlot("summary", "summary", RecSlot.Phase.TimedOut, 1_400), WheelRecommend.answered(waiting, "reply", 1_401))
  }

  @Test fun timeoutFailureLateAndUnknownAnswersAllKeepTheDefault() {
    val waiting = WheelRecommend.waiting(mail, 5_000)
    assertEquals("reply", waiting.item)
    // Timeout.
    assertEquals(RecSlot.Phase.Waiting, WheelRecommend.expired(waiting, 5_399).phase)
    val timedOut = WheelRecommend.expired(waiting, 5_400)
    assertEquals(RecSlot("reply", "reply", RecSlot.Phase.TimedOut, 5_400), timedOut)
    // Late: whatever arrives after the slot closed is dropped, even a valid item, even with an early clock.
    assertEquals(timedOut, WheelRecommend.answered(timedOut, "explain", 5_000))
    assertEquals(timedOut, WheelRecommend.failed(timedOut))
    // Failure.
    val failed = WheelRecommend.failed(waiting)
    assertEquals(RecSlot("reply", "reply", RecSlot.Phase.Failed, 5_400), failed)
    assertEquals(failed, WheelRecommend.answered(failed, "explain", 5_100))
    // An answer naming something that is not a candidate, or nothing.
    for (bad in listOf("schedule", "ask", "save", "Summary", "", " reply", null))
      assertEquals("answer $bad", RecSlot("reply", "reply", RecSlot.Phase.Failed, 5_400), WheelRecommend.answered(waiting, bad, 5_100))
    // A slot that never asked ignores everything.
    val idle = WheelRecommend.idle(mail)
    assertEquals(RecSlot("reply", "reply", RecSlot.Phase.Default, 0), idle)
    assertEquals(idle, WheelRecommend.answered(idle, "explain", 1))
    assertEquals(idle, WheelRecommend.expired(idle, Long.MAX_VALUE))
    assertEquals(idle, WheelRecommend.failed(idle))
  }

  @Test fun onlyAStringItemIsAnAnswer() {
    assertEquals("reply", WheelRecommend.itemOf(JSONObject().put("item", "reply")))
    assertNull(WheelRecommend.itemOf(null))
    assertNull(WheelRecommend.itemOf(JSONObject()))
    assertNull(WheelRecommend.itemOf(JSONObject().put("item", JSONObject.NULL)))
    assertNull(WheelRecommend.itemOf(JSONObject().put("item", 3)))
    assertNull(WheelRecommend.itemOf(JSONObject().put("item", "")))
    assertNull(WheelRecommend.itemOf(JSONObject().put("key", "reply")))
  }

  // ---- The same four cases through a hold: the five keys are the default table's, one for one (R9). ----

  @Test fun aHoldWithNothingToRankOnAsksNobody() {
    val rig = WheelRig()
    val hold = rig.controller.begin(rig.gesture())
    assertDefaultWheel(hold)
    assertEquals(RecSlot.Phase.Default, hold!!.slot.phase)
    assertTrue(rig.requests.isEmpty())
    assertTrue(rig.timers.isEmpty())
  }

  @Test fun aRecommendationInTimeShowsOnTheKeyAndMovesNothing() {
    val rig = WheelRig(facts = page)
    val before = rig.controller.begin(rig.gesture())!!
    assertEquals(RecSlot.Phase.Waiting, before.slot.phase)
    assertEquals(1, rig.requests.size)
    assertEquals("Chrome", rig.requests[0].getString("app"))
    rig.advanceTo(1_250)
    rig.answers[0](JSONObject().put("item", "explain"))
    val after = rig.controller.hold.value!!
    assertEquals(before.layout, after.layout)
    assertEquals(defaultKeys, after.layout.keys.map { it.id })
    assertEquals("explain", after.slot.item)
    assertEquals(RecSlot.Phase.Recommended, after.slot.phase)
    // The deadline passing afterwards changes nothing.
    rig.advanceTo(1_500)
    assertEquals(after, rig.controller.hold.value)
    // Showing a recommendation runs nothing.
    assertNull(rig.controller.lastReleased)
  }

  @Test fun aTimeoutKeepsTheDefaultAndDropsTheLateAnswer() {
    val rig = WheelRig(facts = page)
    rig.controller.begin(rig.gesture())
    rig.advanceTo(1_400)
    assertEquals(RecSlot.Phase.TimedOut, rig.controller.hold.value!!.slot.phase)
    assertDefaultWheel(rig.controller.hold.value)
    rig.advanceTo(1_450)
    rig.answers[0](JSONObject().put("item", "reply"))
    assertEquals(RecSlot.Phase.TimedOut, rig.controller.hold.value!!.slot.phase)
    assertDefaultWheel(rig.controller.hold.value)
  }

  @Test fun aLateAnswerWithoutATimerTickIsStillLate() {
    val rig = WheelRig(facts = page)
    rig.controller.begin(rig.gesture())
    rig.now = 1_401 // The clock moved; the timer has not fired yet.
    rig.answers[0](JSONObject().put("item", "reply"))
    assertEquals(RecSlot.Phase.TimedOut, rig.controller.hold.value!!.slot.phase)
    assertDefaultWheel(rig.controller.hold.value)
  }

  @Test fun aFailedRequestKeepsTheDefault() {
    val rig = WheelRig(facts = page)
    rig.controller.begin(rig.gesture())
    rig.advanceTo(1_100)
    rig.answers[0](null)
    assertEquals(RecSlot.Phase.Failed, rig.controller.hold.value!!.slot.phase)
    assertDefaultWheel(rig.controller.hold.value)
  }

  @Test fun anAnswerOutsideTheCandidatesKeepsTheDefault() {
    for (answer in listOf(JSONObject().put("item", "schedule"), JSONObject().put("item", "save"), JSONObject(), JSONObject().put("item", 7))) {
      val rig = WheelRig(facts = page)
      rig.controller.begin(rig.gesture())
      rig.advanceTo(1_100)
      rig.answers[0](answer)
      assertEquals(answer.toString(), RecSlot.Phase.Failed, rig.controller.hold.value!!.slot.phase)
      assertDefaultWheel(rig.controller.hold.value)
    }
  }

  @Test fun anAnswerForAnEarlierHoldNeverReachesTheNextOne() {
    val rig = WheelRig(facts = page)
    rig.controller.begin(rig.gesture("gesture-0001"))
    rig.controller.end("gesture-0001")
    val next = rig.controller.begin(rig.gesture("gesture-0002"))!!
    assertEquals(2, rig.requests.size)
    rig.advanceTo(1_100)
    rig.answers[0](JSONObject().put("item", "explain")) // The first hold's answer, in time for the second.
    assertEquals(next, rig.controller.hold.value)
    rig.answers[1](JSONObject().put("item", "reply"))
    assertEquals("reply", rig.controller.hold.value!!.slot.item)
  }

  @Test fun anAnswerAfterTheHoldEndedChangesNothing() {
    val rig = WheelRig(facts = page)
    rig.controller.begin(rig.gesture())
    rig.controller.end("gesture-0001")
    rig.answers[0](JSONObject().put("item", "reply"))
    rig.advanceTo(2_000)
    assertNull(rig.controller.hold.value)
    assertFalse(rig.timers.any { it.first <= rig.now })
  }
}
