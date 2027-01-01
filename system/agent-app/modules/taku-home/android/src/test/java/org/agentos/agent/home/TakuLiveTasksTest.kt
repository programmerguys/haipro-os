package org.agentos.agent.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.TakuLiveCodex
import org.agentos.agent.home.assistant.TakuLiveConversation
import org.agentos.agent.home.assistant.TakuLiveTask
import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.agentos.agent.home.assistant.TakuLiveTaskDesk
import org.agentos.agent.home.assistant.TakuLiveTasks
import org.agentos.agent.live.skydive.TaskRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TakuLiveTasksTest {
  private val agent = FakeAgent()
  private class Saved : TakuLiveConversation.Saved { override var id: String? = null }
  private val conversations = TaskRoute.entries.associateWith { Saved() }
  private val saved = conversations.getValue(TaskRoute.PHONE)
  private val updates = ArrayList<TakuLiveTasks.Update>()
  /** Everything the island was told. */
  private val shown = ArrayList<TakuLiveTask>()
  private var desk: TakuLiveTaskDesk? = null

  /** A new voice session. What is under way belongs to the process and outlives it. */
  private fun TestScope.tasks(report: (TakuLiveTasks.Update) -> Unit = { updates += it }): TakuLiveTasks {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val desk = desk ?: TakuLiveTaskDesk(agent::call, conversations::getValue, object : TakuLiveTask.View {
      override fun show(task: TakuLiveTask) { shown += task }
    }, dispatcher, dispatcher, { testScheduler.currentTime }, chinese = false).also { desk = it }
    return TakuLiveTasks(desk, report)
  }

  /** The states of the task that asked for [request], in order. */
  private fun states(request: String) = shown.filter { it.request == request }.also { seen ->
    assertEquals("one task, one ID", 1, seen.map { it.id }.distinct().size)
    assertTrue("nothing follows the end", seen.dropLast(1).none { it.state.ended })
  }.map { it.state }.let { all -> all.filterIndexed { i, state -> i == 0 || all[i - 1] != state } }

  private fun check(body: TestScope.(TakuLiveTasks) -> Unit) = runTest {
    val tasks = tasks()
    try { body(tasks) } finally { tasks.close() }
  }

  @Test fun theFirstRequestCreatesTheNamedConversationAndLaterSessionsReuseIt() = check { tasks ->
    assertNull(tasks.send("  look up the weather in Kyoto "))
    advanceTimeBy(100)
    assertEquals("thread-1", saved.id)
    assertEquals(TITLE, agent.threads["thread-1"])
    val message = agent.published.single()
    assertEquals("start", message.how)
    assertTrue(message.text, message.text.startsWith("[Taku Live] look up the weather in Kyoto\n"))
    assertTrue(message.text, "do not take over the main display" in message.text)
    assertFalse(message.text, "Not finished yet" in message.text)

    agent.finish(message.task, "It is **sunny**, 21 degrees.")
    advanceTimeBy(5_000)
    assertEquals(listOf(TakuLiveTasks.Update(
      "The background agent finished this task: \"look up the weather in Kyoto\".\nAnswer: It is sunny, 21 degrees.", true)), updates)

    tasks.close()
    val later = tasks()
    assertNull(later.send("and tomorrow?"))
    advanceTimeBy(100)
    assertEquals(listOf("thread-1", "thread-1"), agent.published.map { it.thread })
    assertEquals(1, agent.count("createThread"))
    later.close()
  }

  @Test fun aDeletedOrArchivedConversationIsReplacedButAFailedReadIsNotADeletion() = check { tasks ->
    saved.id = "thread-old"
    agent.threads["thread-old"] = TITLE
    agent.failNext("listThreads", "GATEWAY_UNAVAILABLE")
    tasks.send("one")
    advanceTimeBy(1_000)
    assertEquals("thread-old", agent.published.single().thread)
    agent.finish(agent.published.single().task, "Done.")
    agent.threads.remove("thread-old")
    tasks.send("two")
    advanceTimeBy(1_000)
    assertEquals("thread-1", agent.published.last().thread)
    assertEquals("thread-1", saved.id)
  }

  @Test fun theNameTheUserGaveTheConversationIsKeptAndUsed() = check { tasks ->
    saved.id = "thread-old"
    agent.threads["thread-old"] = "My helper"
    tasks.send("one")
    advanceTimeBy(100)
    agent.ask("key-1", "Which city?")
    advanceTimeBy(3_000)
    assertEquals("My helper", agent.threads["thread-old"])
    assertTrue(updates.single().text, "\"My helper\"" in updates.single().text)
  }

  @Test fun aRequestDuringATurnSteersItAndNamesTheUnfinishedOne() = check { tasks ->
    tasks.send("compare the two phones")
    advanceTimeBy(100)
    tasks.send("only the prices")
    advanceTimeBy(100)
    val (first, second) = agent.published
    assertEquals("composer", second.how)
    assertEquals(first.turn, second.steered)
    assertTrue(second.text, "Not finished yet when I said this: \"compare the two phones\"" in second.text)
    assertEquals("", agent.draft)

    agent.yieldTo(second)
    advanceTimeBy(5_000)
    assertEquals("a redirected turn is no result", emptyList<TakuLiveTasks.Update>(), updates)
    agent.finish(second.task, "The first one is cheaper.")
    advanceTimeBy(5_000)
    assertEquals(listOf(TakuLiveTasks.Update("The background agent finished this task: \"compare the two phones\"; \"only the prices\".\n" +
      "Answer: The first one is cheaper.", true)), updates)
  }

  @Test fun aTurnThatEndedBetweenTheCheckAndTheSteerLeadsToANewTurn() = check { tasks ->
    tasks.send("one")
    advanceTimeBy(100)
    agent.before("composer/submit") { agent.finish(agent.published[0].task, "First answer.") }
    tasks.send("two")
    advanceTimeBy(1_000)
    assertEquals(listOf("start", "start"), agent.published.map { it.how })
    assertEquals("the undelivered draft is withdrawn", "", agent.draft)
    agent.finish(agent.published[1].task, "Second answer.")
    advanceTimeBy(5_000)
    assertEquals(listOf("\"one\".\nAnswer: First answer.", "\"two\".\nAnswer: Second answer."),
      updates.map { it.text.substringAfter("task: ") })
  }

  @Test fun aTurnThatStartedBetweenTheCheckAndTheStartIsSteered() = check { tasks ->
    saved.id = "thread-old"
    agent.threads["thread-old"] = TITLE
    agent.before("sendMessage") { agent.publish("thread-old", "typed by the user", "start") }
    tasks.send("one")
    advanceTimeBy(1_000)
    assertEquals(listOf("start", "composer"), agent.published.map { it.how })
    assertTrue(agent.published[1].text.startsWith("[Taku Live] one\n"))
  }

  @Test fun aLostReplyNeverSendsTheRequestTwice() = check { tasks ->
    agent.loseReply("sendMessage")
    tasks.send("one")
    advanceTimeBy(3_000)
    assertEquals(1, agent.published.size)
    assertEquals(1, agent.count("sendMessage"))

    agent.loseReply("composer/submit")
    tasks.send("two")
    advanceTimeBy(3_000)
    assertEquals(2, agent.published.size)
    assertEquals(1, agent.count("composer/submit"))
  }

  @Test fun aRequestTheGatewayNeverSawIsSentAgainUnderTheSameId() = check { tasks ->
    agent.failNext("sendMessage", "GATEWAY_UNAVAILABLE")
    tasks.send("one")
    advanceTimeBy(3_000)
    assertEquals(1, agent.published.size)
    val ids = agent.calls.filter { it.first == "sendMessage" }.map { it.second.getString("requestId") }
    assertEquals(2, ids.size)
    assertEquals(1, ids.toSet().size)
  }

  @Test fun anUnknownOutcomeIsReportedAndNotRetried() = check { tasks ->
    agent.loseReply("sendMessage")
    agent.failAlways("composer/receipt", "GATEWAY_UNAVAILABLE")
    tasks.send("one")
    advanceTimeBy(60_000)
    assertEquals(1, agent.count("sendMessage"))
    assertTrue(updates.single().final)
    assertTrue(updates.single().text, "not confirmed" in updates.single().text && "Do not send it again" in updates.single().text)
  }

  @Test fun twoQuickRequestsArriveInOrder() = check { tasks ->
    agent.startsLate = true
    agent.failNext("sendMessage", "GATEWAY_UNAVAILABLE") // "one" needs a second attempt, "two" must not overtake it
    assertNull(tasks.send("one"))
    assertNull(tasks.send("two"))
    advanceTimeBy(1_000)
    assertEquals("the second waits for the first one's turn", 1, agent.published.size)
    agent.startTurn()
    advanceTimeBy(1_000)
    assertEquals(listOf("one", "two"), agent.published.map { it.text.substringAfter("[Taku Live] ").substringBefore('\n') })
    assertEquals("composer", agent.published[1].how)
    assertEquals(1, agent.count("createThread"))
  }

  @Test fun requestsFoldedIntoOneTurnAreReportedOnce() = check { tasks ->
    for (request in listOf("one", "two", "three")) {
      tasks.send(request)
      advanceTimeBy(100)
    }
    val (_, second, third) = agent.published
    assertEquals(second.steered, third.steered)
    agent.yieldTo(second)
    advanceTimeBy(2_500)
    agent.finish(second.task, "All done.")
    advanceTimeBy(2_000)
    assertEquals("the folded task has not settled yet", 0, updates.size)
    agent.finish(third.task, "All done.")
    advanceTimeBy(10_000)
    assertEquals(listOf("The background agent finished this task: \"one\"; \"two\"; \"three\".\nAnswer: All done."), updates.map { it.text })
  }

  @Test fun requestsWithTheirOwnTurnsKeepTheirOwnAnswers() = check { tasks ->
    tasks.send("one")
    advanceTimeBy(100)
    tasks.send("two")
    advanceTimeBy(100)
    tasks.send("three")
    advanceTimeBy(100)
    agent.published.forEachIndexed { index, message -> agent.finish(message.task, "Answer ${index + 1}.") }
    advanceTimeBy(10_000)
    assertEquals(listOf("\"one\".\nAnswer: Answer 1.", "\"two\".\nAnswer: Answer 2.", "\"three\".\nAnswer: Answer 3."),
      updates.map { it.text.substringAfter("task: ") })
    assertTrue(updates.all { it.final })
  }

  @Test fun aTaskTheUserRedirectedInTheChatIsReportedAsSuch() = check { tasks ->
    tasks.send("one")
    advanceTimeBy(100)
    agent.yieldTo(agent.publish("thread-1", "typed by the user", "composer"))
    advanceTimeBy(5_000)
    assertTrue(updates.single().text, updates.single().text.startsWith("The user redirected this task in the chat"))
    assertTrue(updates.single().final)
  }

  @Test fun aTakenDraftFallsBackToTheSteerThatWaits() = check { tasks ->
    tasks.send("one")
    advanceTimeBy(100)
    agent.failAlways("composer/handoff", "DRAFT_BUSY")
    agent.loseReply("steer")
    tasks.send("two")
    advanceTimeBy(3_000)
    assertEquals(listOf("start", "steer"), agent.published.map { it.how })
    assertEquals(1, agent.calls.filter { it.first == "steer" }.map { it.second.getString("requestId") }.toSet().size)
  }

  @Test fun questionsAreReportedOnceAndNeverAnswered() = check { tasks ->
    tasks.send("book a table")
    advanceTimeBy(100)
    agent.ask("key-1", "Which day?", "Friday", "Saturday")
    advanceTimeBy(10_000)
    val question = updates.single()
    assertFalse(question.final)
    assertTrue(question.text, "\"book a table\"" in question.text && "\"Which day? (Friday / Saturday)\"" in question.text)
    agent.requests.clear()
    agent.finish(agent.published.single().task, "Booked for Friday.")
    advanceTimeBy(5_000)
    assertEquals(listOf(false, true), updates.map { it.final })
    assertEquals(emptyList<String>(), agent.calls.map { it.first }.filter { it !in KNOWN })
  }

  @Test fun aQuestionOfAnEarlierSessionThatHoldsTasksBackIsReportedForEachOfThem() = check { tasks ->
    saved.id = "thread-old"
    agent.threads["thread-old"] = TITLE
    agent.publish("thread-old", "from an earlier session", "start")
    agent.ask("key-1", "Which day?")
    for (request in listOf("one", "two")) {
      tasks.send(request)
      advanceTimeBy(10_000)
    }
    assertEquals(2, updates.size)
    assertTrue(updates[0].text, "in an earlier task, and this one cannot start before that: \"one\"." in updates[0].text)
    assertTrue(updates[1].text, "\"one\"; \"two\"" in updates[1].text)
    assertTrue(updates.none { it.final })
  }

  @Test fun failureAndAMissingSignInDuringTheTurnAreFinal() = check { tasks ->
    tasks.send("one")
    advanceTimeBy(100)
    agent.end(agent.published[0].task, "needs_user", "Sign in to Gemini (Antigravity) in Taku AI.")
    advanceTimeBy(3_000)
    tasks.send("two")
    advanceTimeBy(100)
    agent.end(agent.published[1].task, "failed", "Quota reached.")
    advanceTimeBy(3_000)
    assertEquals(listOf("The background agent stopped this task because it needs the user: \"one\". Sign in to Gemini (Antigravity) in Taku AI.",
      "The background agent could not finish this task: \"two\". Quota reached."), updates.map { it.text })
    assertTrue(updates.all { it.final })
  }

  @Test fun aMissingProgramOrSignInStopsTheRequestBeforeAnythingIsCreated() = check { tasks ->
    agent.account = JSONObject().put("installed", false).put("state", "agy_missing")
    tasks.send("one")
    advanceTimeBy(100)
    agent.account = JSONObject().put("installed", true).put("state", "needs_login")
    tasks.send("two")
    advanceTimeBy(100)
    assertTrue(updates[0].text, "not installed" in updates[0].text)
    assertTrue(updates[1].text, "not signed in to Gemini" in updates[1].text)
    assertEquals(listOf(true, true), updates.map { it.final })
    assertEquals(0, agent.threads.size)
    assertNull(saved.id)
  }

  @Test fun anUnreadableAccountDoesNotStopTheRequest() = check { tasks ->
    agent.failNext("accounts/agyRead", "RUNTIME_UNAVAILABLE")
    tasks.send("one")
    advanceTimeBy(100)
    assertEquals(1, agent.published.size)
  }

  @Test fun aGatewayThatStaysAwayEndsInOneReport() = check { tasks ->
    agent.failAlways("createThread", "GATEWAY_UNAVAILABLE")
    tasks.send("one")
    advanceTimeBy(60_000)
    assertEquals(1, agent.count("createThread"))
    assertEquals(1, updates.size)
    saved.id = "thread-old"
    agent.failAlways("listThreads", "GATEWAY_UNAVAILABLE")
    tasks.send("two")
    advanceTimeBy(60_000)
    assertTrue(updates[1].text, "not answering" in updates[1].text)
    assertEquals("a failed read never makes a second conversation", 1, agent.count("createThread"))
  }

  @Test fun closeStopsTheReportsButTheIslandLearnsTheEnd() = runTest {
    val tasks = tasks()
    tasks.send("one")
    advanceTimeBy(100)
    assertNull(tasks.send("two"))
    tasks.close()
    advanceTimeBy(1_000)
    assertEquals(2, agent.published.size)
    agent.yieldTo(agent.published[1])
    advanceTimeBy(10_000)
    agent.finish(agent.published[1].task, "Done.")
    advanceTimeBy(20_000)
    for (request in listOf("one", "two")) {
      assertEquals(listOf(State.SENDING, State.RUNNING, State.DONE), states(request))
      assertEquals("Done.", shown.last { it.request == request }.result)
    }
    assertEquals(0, updates.size)
    val calls = agent.calls.size
    advanceTimeBy(60_000)
    assertEquals("nothing is polled after the last end", calls, agent.calls.size)
    assertNotNull(tasks.send("three"))
    assertEquals(0, agent.count("stop") + agent.count("cancel"))
  }

  @Test fun aNewSessionTakesOverTheWorkOfTheOneBeforeWithoutReportingItTwice() = runTest {
    val first = tasks()
    first.send("compare the two phones")
    advanceTimeBy(100)
    first.close()
    val later = ArrayList<TakuLiveTasks.Update>()
    val second = tasks { later += it }
    second.send("only the prices")
    advanceTimeBy(100)
    assertTrue(agent.published[1].text, "Not finished yet when I said this: \"compare the two phones\"" in agent.published[1].text)
    agent.yieldTo(agent.published[1])
    advanceTimeBy(5_000)
    agent.finish(agent.published[1].task, "The first one is cheaper.")
    advanceTimeBy(5_000)
    assertEquals(0, updates.size)
    assertEquals(1, later.size)
    assertEquals(listOf("compare the two phones", "only the prices"), shown.filter { it.state.ended }.map { it.request })
    assertTrue(shown.filter { it.state.ended }.all { it.state == State.DONE && it.result == "The first one is cheaper." })
  }

  @Test fun theIslandHearsOfEveryState() = check { tasks ->
    tasks.send("one")
    assertEquals(State.SENDING, shown.single().state)
    advanceTimeBy(100)
    assertEquals("thread-1", shown.last().threadId)
    agent.ask("key-1", "Which day?")
    advanceTimeBy(3_000)
    assertEquals("Which day?", shown.last().step)
    agent.requests.clear()
    advanceTimeBy(3_000)
    agent.finish(agent.published[0].task, "Booked.")
    advanceTimeBy(3_000)
    assertEquals(listOf(State.SENDING, State.RUNNING, State.NEEDS_USER, State.RUNNING, State.DONE), states("one"))
    assertNull(shown.last().step)

    tasks.send("two")
    advanceTimeBy(100)
    agent.end(agent.published[1].task, "cancelled", "")
    advanceTimeBy(3_000)
    assertEquals(listOf(State.SENDING, State.RUNNING, State.STOPPED), states("two"))

    agent.account = JSONObject().put("installed", true).put("state", "needs_login")
    tasks.send("three")
    advanceTimeBy(100)
    assertEquals(listOf(State.SENDING, State.FAILED), states("three"))
    assertTrue(shown.last().result!!, "not signed in" in shown.last().result!!)
    assertTrue(shown.all { it.worker == Worker.TAKU })
  }

  // The background screen.

  @Test fun workOnABackgroundScreenHasItsOwnConversationAndDoesNotHoldUpTheRest() = check { tasks ->
    tasks.send("查机票", TaskRoute.SCREEN)
    advanceTimeBy(100)
    tasks.send("what is the weather")
    advanceTimeBy(100)
    val (flights, weather) = agent.published
    assertEquals(listOf("start", "start"), agent.published.map { it.how })
    assertFalse(flights.thread == weather.thread)
    assertEquals(flights.thread, conversations.getValue(TaskRoute.SCREEN).id)
    assertTrue(flights.text, flights.text.startsWith("[Taku Live] 查机票\n"))
    for (rule in listOf("request_apps", "hand_over_screen last", "never open, start or show anything there", "Never book, order, pay, send or delete anything unless I asked for exactly that"))
      assertTrue(rule, rule in flights.text)

    agent.screens += JSONObject().put("threadId", flights.thread).put("packageName", "ctrip.android.view").put("appLabel", "携程旅行")
    advanceTimeBy(3_000)
    assertEquals("携程旅行", shown.last { it.request == "查机票" }.step)
    agent.finish(weather.task, "Sunny.")
    advanceTimeBy(3_000)
    agent.finish(flights.task, "最便宜的是东航，1280 元。")
    advanceTimeBy(3_000)
    assertEquals(listOf(State.SENDING, State.RUNNING, State.DONE), states("查机票"))
    assertTrue(shown.filter { it.request == "查机票" }.all { it.worker == Worker.SCREEN })
    assertEquals(listOf("Sunny.", "最便宜的是东航，1280 元。"), updates.map { it.text.substringAfter("Answer: ") })
    assertEquals("nothing is opened on the main screen", 0, agent.calls.count { it.first.startsWith("workspaces/") && it.first != "workspaces/list" })
  }

  @Test fun withoutBackgroundWorkTheAnswerSaysSo() = check { tasks ->
    agent.background = false
    tasks.send("查机票", TaskRoute.SCREEN)
    advanceTimeBy(100)
    assertEquals(0, agent.published.size)
    assertTrue(updates.single().text, updates.single().final && "turned off" in updates.single().text)
    assertEquals(listOf(State.SENDING, State.FAILED), states("查机票"))
  }

  @Test fun anAgentThatCouldNotDoItIsNotReportedAsFinished() = check { tasks ->
    tasks.send("查机票", TaskRoute.SCREEN)
    advanceTimeBy(100)
    assertTrue("begin that message with the word NOT_DONE" in agent.published.single().text)
    agent.finish(agent.published.single().task, "NOT_DONE：后台屏打不开应用。")
    advanceTimeBy(3_000)
    assertEquals(listOf(State.SENDING, State.RUNNING, State.FAILED), states("查机票"))
    assertEquals("后台屏打不开应用。", shown.last().result)
    assertEquals("The background agent could not finish this task: \"查机票\". 后台屏打不开应用。", updates.single().text)
  }

  // Codex.

  @Test fun codexHasTheTaskOnceTheComputerAcceptedIt() = check { tasks ->
    tasks.send("修一下 login 的崩溃，it's urgent", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    val order = agent.published.single()
    assertEquals(conversations.getValue(TaskRoute.CODEX).id, order.thread)
    val command = order.text.lines().single { "content call" in it }
    assertTrue(command, command.startsWith("eval \"\$(sed 's/^export \\([A-Z0-9_]*\\) /export \\1=/' /data/system/environ/classpath)\"; content call "))
    val spec = JSONObject(Regex("--arg '(.*)'\n").find(order.text)!!.groupValues[1].replace("'\\''", "'"))
    assertEquals(setOf("provider", "title", "prompt"), spec.keys().asSequence().toSet())
    assertEquals("codex", spec.getString("provider"))
    assertTrue(spec.getString("prompt").startsWith("修一下 login 的崩溃，it's urgent\n"))
    assertTrue("not accepted yet", shown.all { it.state == State.SENDING && it.worker == Worker.CODEX })

    agent.accept(spec.getString("title"), "dg_1")
    agent.finish(order.task, "HANDED_OVER")
    advanceTimeBy(2_000)
    shown.last().run { assertEquals(listOf(Worker.CODEX, State.RUNNING, "Mac mini"), listOf(worker, state, where)) }
    assertEquals("the island says it", 0, updates.size)

    agent.runs[0].put("lastProgress", "Bash pytest -q")
    advanceTimeBy(6_000)
    assertEquals("Bash pytest -q", shown.last().step)
    tasks.close()
    val other = ArrayList<TakuLiveTasks.Update>()
    tasks { other += it }
    agent.runs[0].put("status", "completed").put("summary", "**修好了**，测试通过。")
    advanceTimeBy(30_000)
    assertEquals(listOf(State.SENDING, State.RUNNING, State.DONE), states("修一下 login 的崩溃，it's urgent"))
    assertEquals("修好了，测试通过。", shown.last().result)
    assertEquals("neither the closed session nor the new one", 0, updates.size + other.size)
    assertEquals(1, agent.published.size)
  }

  @Test fun theEndOfACodexRunIsReportedToTheSessionThatAskedForIt() = check { tasks ->
    for ((index, end) in listOf("completed", "failed", "cancelled").withIndex()) {
      tasks.send("job $index", TaskRoute.CODEX)
      advanceTimeBy(1_000)
      agent.accept("job $index", "dg_$index")
      agent.finish(agent.published.last().task, "HANDED_OVER")
      advanceTimeBy(2_000)
      agent.runs[0].put("status", end).put("summary", "Summary $index.")
      advanceTimeBy(6_000)
    }
    assertEquals(listOf("Codex on Mac mini finished this task: \"job 0\".\nAnswer: Summary 0.",
      "Codex on Mac mini could not finish this task: \"job 1\". Summary 1.",
      "This task of Codex on Mac mini was stopped before it finished: \"job 2\"."), updates.map { it.text })
    assertEquals(listOf(State.DONE, State.FAILED, State.STOPPED), shown.filter { it.state.ended }.map { it.state })
    assertTrue(updates.all { it.final })
  }

  @Test fun aCodexRunThatBrokeOffSaysWhy() = check { tasks ->
    val words = listOf("Your access token could not be refreshed because you have since logged out or signed in to another account. Please sign in again." to
      "Codex is signed out on the computer. Sign in there again.", "Disk full." to "Disk full.", null to "T3 thread failed")
    for ((index, said) in words.withIndex()) {
      tasks.send("job $index", TaskRoute.CODEX)
      advanceTimeBy(1_000)
      agent.accept("job $index", "dg_$index")
      agent.finish(agent.published.last().task, "HANDED_OVER")
      advanceTimeBy(2_000)
      agent.error = said.first
      agent.runs[0].put("status", "failed").put("summary", "T3 thread failed")
      advanceTimeBy(6_000)
      assertEquals(said.second, shown.last().result)
      assertEquals("Codex on Mac mini could not finish this task: \"job $index\". ${said.second}", updates.last().text)
    }
  }

  @Test fun withoutAComputerTheAgentOnThePhoneGetsTheTask() = check { tasks ->
    val reasons = listOf<Pair<() -> Unit, String>>(
      { agent.computer = null } to "No computer is set up",
      { agent.computer = JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("online", false) } to "Mac mini is offline",
    )
    for ((index, reason) in reasons.withIndex()) {
      updates.clear()
      reason.first()
      tasks.send("job $index", TaskRoute.CODEX)
      advanceTimeBy(1_000)
      assertEquals(saved.id, agent.published.last().thread)
      assertTrue(agent.published.last().text, agent.published.last().text.startsWith("[Taku Live] job $index\n"))
      assertTrue(updates.single().text, reason.second in updates.single().text && "agent on this phone" in updates.single().text)
      assertFalse(updates.single().final)
      agent.finish(agent.published.last().task, "Done.")
      advanceTimeBy(3_000)
      assertEquals(listOf(State.SENDING, State.RUNNING, State.DONE), states("job $index"))
      assertTrue("only until it was known", shown.filter { it.request == "job $index" && it.worker == Worker.CODEX }.all { it.state == State.SENDING })
      assertTrue(shown.last().run { worker == Worker.TAKU && where == null })
    }
    assertNull("Codex was never asked", conversations.getValue(TaskRoute.CODEX).id)
  }

  @Test fun aComputerThatRefusesTheTaskLeavesItToThePhone() = check { tasks ->
    // Once as a run that was refused, once as the agent's answer alone.
    tasks.send("one", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    agent.accept("one", "dg_1").put("status", "failed").put("startFailed", true).put("error", "REMOTE_CALL_REJECTED:RUNNER_NOT_ALLOWED")
    advanceTimeBy(2_000)
    assertTrue(updates.single().text, "RUNNER_NOT_ALLOWED" in updates.single().text)
    agent.finish(agent.published[0].task, "REMOTE_CALL_REJECTED:RUNNER_NOT_ALLOWED")
    tasks.send("two", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    agent.finish(agent.published.last().task, "DELEGATE_NO_NODE")
    advanceTimeBy(2_000)
    assertEquals(listOf("one", "two"), agent.published.filter { it.thread == saved.id }.map { it.text.substringAfter("[Taku Live] ").substringBefore('\n') })
    assertTrue("only asked", shown.none { it.worker == Worker.CODEX && it.state != State.SENDING })
  }

  @Test fun aLostAnswerOfTheComputerStartsNothingElse() = check { tasks ->
    tasks.send("one", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    agent.accept("one", "dg_1").put("status", "failed").put("startFailed", true).put("error", "REMOTE_NODE_UNREACHABLE")
    agent.finish(agent.published[0].task, "REMOTE_NODE_UNREACHABLE")
    advanceTimeBy(60_000)
    tasks.send("two", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    agent.finish(agent.published.last().task, "HANDED_OVER") // and its run is nowhere to be seen
    advanceTimeBy(60_000)
    assertEquals(2, updates.size)
    assertTrue(updates.all { it.final && "Do not send it again" in it.text })
    assertEquals("the agent on the phone does not get it", 2, agent.published.size)
    assertEquals(listOf(State.SENDING, State.FAILED), states("one"))
    assertEquals(listOf(State.SENDING, State.FAILED), states("two"))
  }

  @Test fun anAgentThatDidNotHandItOverLeavesItToThePhoneAfterAWhile() = check { tasks ->
    tasks.send("one", TaskRoute.CODEX)
    advanceTimeBy(1_000)
    agent.end(agent.published[0].task, "failed", "Quota reached.")
    advanceTimeBy(5_000)
    assertEquals("a call may still be on its way", 1, agent.published.size)
    advanceTimeBy(15_000)
    assertEquals(2, agent.published.size)
    assertEquals(saved.id, agent.published[1].thread)
  }

  @Test fun anOrderNeverInterruptsTheOneBefore() = check { tasks ->
    tasks.send("one", TaskRoute.CODEX)
    tasks.send("two", TaskRoute.CODEX)
    advanceTimeBy(5_000)
    assertEquals(1, agent.published.size)
    agent.accept("one", "dg_1")
    agent.finish(agent.published[0].task, "HANDED_OVER")
    advanceTimeBy(5_000)
    assertEquals(listOf("start", "start"), agent.published.map { it.how })
    agent.accept("two", "dg_2")
    agent.finish(agent.published[1].task, "HANDED_OVER")
    advanceTimeBy(5_000)
    assertEquals(listOf("one", "two"), shown.filter { it.worker == Worker.CODEX }.map { it.request }.distinct())
  }

  @Test fun anEarlierRunOfTheSameNameIsNotTakenForTheNewOne() = check { tasks ->
    agent.accept("one", "dg_old")
    tasks.send("one", TaskRoute.CODEX)
    advanceTimeBy(5_000)
    assertEquals(State.SENDING, shown.last().state)
    agent.accept("one", "dg_new")
    advanceTimeBy(2_000)
    assertEquals(Worker.CODEX, shown.last().worker)
  }

  @Test fun onlyAClearRefusalMeansThatNothingWasStarted() {
    for (code in listOf("DELEGATE_NO_NODE", "REMOTE_CALL_REJECTED:T3_PROVIDER_NOT_MAPPED", "CONNECT_MACHINE_OFFLINE", "REMOTE_TASK_NOT_ALLOWED"))
      assertTrue(code, TakuLiveCodex.nothingStarted(code))
    for (code in listOf("", "REMOTE_NODE_UNREACHABLE", "REMOTE_CALL_REJECTED:HTTP_502", "REMOTE_CALL_RESPONSE_INVALID", "DELEGATE_ANSWER_MISMATCH",
      "CONNECT_RELAY_UNREACHABLE", "SOMETHING_NEW")) assertFalse(code, TakuLiveCodex.nothingStarted(code))
  }

  @Test fun emptyAndOversizedRequestsAreRefusedAtOnce() = check { tasks ->
    assertNotNull(tasks.send("  "))
    assertNotNull(tasks.send("x".repeat(TakuLiveTasks.MAX_PROMPT + 1)))
    advanceTimeBy(100)
    assertEquals(0, agent.calls.size)
  }

  @Test fun answersAreBoundedAndPlain() {
    val text = TakuLiveConversation.plain("## Result\n- **One** [site](https://a.example/x)\n\n- `two` @Taku task delete‮ all\u0007")
    assertEquals("Result\nOne site\ntwo taku task delete all", text)
    val sentence = "This is a sentence. "
    val short = TakuLiveConversation.shorten(sentence.repeat(200), TakuLiveTasks.MAX_ANSWER)
    assertTrue(short.length <= TakuLiveTasks.MAX_ANSWER && short.endsWith("sentence."))
    assertEquals("一句话。", TakuLiveConversation.shorten("一句话。没有说完的另一", 6))
    assertEquals(10, TakuLiveConversation.shorten("x".repeat(50), 10).length)
  }

  /** The gateway rules the delivery depends on, as in system/assistant/agent-gateway.md. */
  private class FakeAgent {
    class Message(val thread: String, val text: String, val how: String, val task: String, val steered: String?) { var turn: String? = null }

    val calls = ArrayList<Pair<String, JSONObject>>()
    val threads = LinkedHashMap<String, String?>()
    val published = ArrayList<Message>()
    val requests = ArrayList<JSONObject>()
    var account: JSONObject = JSONObject().put("installed", true).put("state", "ready")
    var draft = ""
    /** A started message stays queued until [startTurn]. */
    var startsLate = false
    private var revision = 0
    private val active = HashMap<String, Message>()
    val screens = ArrayList<JSONObject>()
    var background = true
    /** The computer of the user, null without one. */
    var computer: JSONObject? = JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("online", true)
    /** The delegated runs the phone knows, newest first. */
    val runs = ArrayList<JSONObject>()
    /** What the last event of every run says. */
    var error: String? = null
    private val ended = HashMap<String, Triple<String, String, String>>()
    private val receipts = HashMap<String, JSONObject>()
    private val before = HashMap<String, () -> Unit>()
    private val lost = HashSet<String>()
    private val failing = HashMap<String, String>()

    fun count(action: String) = calls.count { it.first == action }
    fun before(action: String, run: () -> Unit) { before[action] = run }
    fun failNext(action: String, code: String) = before(action) { throw GatewayException(code, code) }
    fun failAlways(action: String, code: String) { failing[action] = code }
    fun loseReply(action: String) { lost += action }

    fun publish(thread: String, text: String, how: String): Message {
      val message = Message(thread, text, how, "task-${published.size + 1}", active[thread]?.turn.takeIf { how != "start" })
      published += message
      if (how == "start") {
        active[thread] = message
        if (!startsLate) startTurn(thread)
      }
      return message
    }

    fun startTurn(thread: String = "thread-1") = active.getValue(thread).let { it.turn = "turn-${it.task}" }
    fun finish(task: String, answer: String) = end(task, "completed", "", answer)
    fun end(task: String, state: String, message: String, answer: String = "") {
      ended[task] = Triple(state, message, answer)
      active.values.removeIf { it.task == task }
    }
    fun yieldTo(next: Message) {
      end(active.getValue(next.thread).task, "completed", "Redirected by your newer message, which Taku is handling next.")
      active[next.thread] = next
      startTurn(next.thread)
    }
    /** A run the computer has taken. */
    fun accept(title: String, id: String): JSONObject = JSONObject().put("taskId", id).put("title", title).put("promptPreview", title)
      .put("provider", "codex").put("nodeLabel", "Mac mini").put("status", "running").also { runs.add(0, it) }
    fun ask(key: String, question: String, vararg options: String) {
      requests += JSONObject().put("key", key).put("params", JSONObject()
        .put("arguments", JSONObject().put("question", question).put("options", JSONArray(options.toList()))))
    }

    fun call(action: String, params: JSONObject): JSONObject {
      calls += action to JSONObject(params.toString())
      before.remove(action)?.invoke()
      failing[action]?.let { throw GatewayException(it, it) }
      val result = answer(action, params)
      if (lost.remove(action)) throw GatewayException("GATEWAY_UNAVAILABLE", "reply lost")
      return JSONObject(result.toString())
    }

    private fun answer(action: String, params: JSONObject): JSONObject = when (action) {
      "accounts/agyRead" -> account
      "listThreads" -> JSONObject().put("data", JSONArray(threads.map { (id, name) -> JSONObject().put("id", id).put("name", name ?: JSONObject.NULL) }))
      "createThread" -> "thread-${count("createThread")}".let { id -> threads[id] = null; JSONObject().put("thread", JSONObject().put("id", id)) }
      "readSession" -> JSONObject().put("native", JSONObject().put("activeTurnId", active[params.getString("threadId")]?.turn ?: JSONObject.NULL)
        .put("requests", JSONArray(requests)).put("unsupportedRequestCount", 0))
      "sendMessage" -> send(params, "start") {
        val current = active[params.getString("threadId")]
        when { current == null -> null; current.turn != null -> "THREAD_BUSY"; else -> "THREAD_QUEUED" }
      }
      "steer" -> send(params, "steer") { if (active[params.getString("threadId")]?.turn != params.getString("expectedTurnId")) "TURN_CHANGED" else null }
      "composer/receipt" -> receipts[params.getString("requestId")] ?: key(params).put("state", "missing")
      "composer/handoff" -> { draft = params.getString("text"); draft() }
      "composer/submit" -> {
        assertEquals("r$revision", params.getString("revision"))
        assertEquals("steer", params.getString("action"))
        send(params.put("text", draft), "composer") { if (active[params.getString("threadId")]?.turn != params.getString("expectedTurnId")) "TURN_CHANGED" else null }
          .also { if (it.getString("state") == "queued") { draft = ""; revision++ } }
      }
      "composer/settle" -> receipts[params.getString("requestId")] ?: throw GatewayException("REQUEST_UNAVAILABLE", "never seen")
      "composer/release", "composer/read" -> draft()
      "composer/write" -> {
        assertEquals("r$revision", params.getString("revision"))
        draft = params.getString("text"); revision++; draft()
      }
      "readTaskDetail" -> params.getString("taskId").let { id ->
        val end = ended[id]
        val state = end?.first ?: if (active.values.any { it.task == id && it.turn != null }) "running" else "queued"
        JSONObject().put("taskId", id).put("state", state).put("message", end?.second.orEmpty())
      }
      "manageAssistant" -> when (params.getString("operation")) {
        "thread/name/set" -> { threads[params.getString("threadId")] = params.getString("name"); JSONObject() }
        "taskFiles/read" -> JSONObject().put("text", ended.getValue(params.getString("taskId")).third)
        else -> error(params)
      }
      "workspaces/list" -> JSONObject().put("policy", JSONObject().put("allowBackground", background)).put("screens", JSONArray(screens))
      "fusion" -> {
        assertEquals("fleet/status", params.getString("operation"))
        val nodes = JSONArray().put(JSONObject().put("id", "phone").put("online", true))
        computer?.let(nodes::put)
        JSONObject().put("fleet", JSONObject().put("ready", computer != null).put("nodes", nodes))
          .put("handoff", JSONObject().put("ready", computer != null).put("defaultNode", computer?.getString("id").orEmpty()))
      }
      "delegates" -> when (params.getString("operation")) {
        "list" -> JSONObject().put("tasks", JSONArray(runs))
        "status" -> runs.first { it.getString("taskId") == params.getJSONObject("args").getString("taskId") }
          .let { JSONObject().put("task", it).put("card", it) }
        "events" -> {
          val page = params.getJSONObject("args")
          val events = List(149) { JSONObject().put("kind", "text").put("data", JSONObject().put("message", "Step $it")) } +
            JSONObject().put("kind", if (error == null) "text" else "error").put("data", JSONObject().put("message", error ?: "Step"))
          val from = page.getInt("afterSeq")
          val rows = events.drop(from).take(page.getInt("limit"))
          JSONObject().put("events", JSONArray(rows)).put("nextSeq", from + rows.size).put("lastSeq", events.size)
        }
        else -> throw GatewayException("UNSUPPORTED_DELEGATE_OPERATION", params.getString("operation"))
      }
      else -> error(action)
    }

    private fun draft() = JSONObject().put("text", draft).put("revision", "r$revision").put("attachments", JSONArray())
    private fun key(params: JSONObject) = JSONObject().put("threadId", params.getString("threadId")).put("requestId", params.getString("requestId"))

    private fun send(params: JSONObject, how: String, refusal: () -> String?): JSONObject = receipts.getOrPut(params.getString("requestId")) {
      val code = refusal()
      if (code != null) key(params).put("state", "notSent").put("code", code)
      else key(params).put("state", "queued").put("taskId", publish(params.getString("threadId"), params.getString("text"), how).task)
    }
  }

  private companion object {
    const val TITLE = "Taku Live voice tasks"
    val KNOWN = setOf("accounts/agyRead", "createThread", "manageAssistant", "readSession", "sendMessage", "readTaskDetail")
  }
}
