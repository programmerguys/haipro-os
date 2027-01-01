package org.agentos.agent.home.rig

import android.graphics.Point
import androidx.test.platform.app.InstrumentationRegistry
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.service.QuestionBubble
import org.agentos.agent.live.skydive.SkydiveQuestion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The question in the middle of a session: only a real finger may agree, and time alone never does unless the user said so before. */
internal class QuestionBubbleRigTest {
  @get:Rule val rig = TakuLiveRig()
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val answers = CopyOnWriteArrayList<String>()

  /** Where "pay" would be. The bubble stands above it. */
  private val target = Point(800, 2200)
  private val density get() = context.resources.displayMetrics.density
  private val buttons get() = target.y - (84 * density).toInt()
  private val yes get() = ScreenPoint(rig.display.screenWidth * 3 / 4, buttons)
  private val no get() = ScreenPoint(rig.display.screenWidth * 2 / 5, buttons)

  @After fun gone() = rig.main { QuestionBubble.hide() }

  private fun ask(millis: Long, auto: Boolean = false, detail: String = "这一步会向美团支付 ¥52.41，付款后不能自动撤回。") {
    answers.clear()
    val title = if (auto) "OpenAI 拦下了这一步，即将自动同意" else "OpenAI 拦下了这一步，要继续吗？"
    assertTrue(rig.main { QuestionBubble.show(context, SkydiveQuestion(title, detail, "同意", "不同意", ScreenPoint(0, 0), millis, auto), target) { answers += "$it" } })
    Thread.sleep(600)
  }

  @Test fun onlyTheUsersFingerAgrees() {
    ask(30_000)
    rig.shot("asks")
    rig.tap(yes)
    Thread.sleep(700)
    assertEquals("the assistant's own tap", emptyList<String>(), answers)
    rig.finger(yes)
    rig.until("the answer") { answers.isNotEmpty() }
    Thread.sleep(400)
    rig.shot("answered")
    assertEquals(listOf("true"), answers)
    ask(30_000)
    rig.finger(no)
    rig.until("the answer") { answers.isNotEmpty() }
    assertEquals(listOf("false"), answers)
  }

  @Test fun silenceIsNoConsent() {
    ask(2_000)
    Thread.sleep(2_500)
    assertEquals(listOf("null"), answers)
  }

  @Test fun consentInAdvanceCanBeStopped() {
    ask(3_000, auto = true)
    rig.shot("in-advance")
    Thread.sleep(3_200)
    assertEquals(listOf("true"), answers)
    ask(6_000, auto = true)
    rig.finger(no)
    Thread.sleep(6_000)
    assertEquals(listOf("false"), answers)
  }

  @Test fun aLongExplanationStaysReadable() {
    ask(30_000, detail = "The assistant is about to submit a payment of CNY 52.41 to a merchant. Payments are final and the user has not confirmed the amount, the delivery address or the items in this order since they were changed. ".repeat(2))
    rig.shot("long")
  }
}
