package org.agentos.agent.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.TakuLiveTasks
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
  private val saved = object : TakuLiveTasks.SavedConversation { override var id: String? = null }
  private val updates = ArrayList<TakuLiveTasks.Update>()

  private fun TestScope.tasks(): TakuLiveTasks {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return TakuLiveTasks(agent::call, saved, TITLE, dispatcher, dispatcher) { updates += it }
  }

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

  @Test fun closeStopsReportingButDeliversWhatWasAccepted() = runTest {
    val tasks = tasks()
    tasks.send("one")
    advanceTimeBy(100)
    assertNull(tasks.send("two"))
    tasks.close()
    advanceTimeBy(1_000)
    assertEquals(2, agent.published.size)
    val calls = agent.calls.size
    agent.published.forEach { agent.finish(it.task, "Done.") }
    advanceTimeBy(60_000)
    assertEquals("nothing is polled any more", calls, agent.calls.size)
    assertEquals(0, updates.size)
    assertNotNull(tasks.send("three"))
    assertEquals(0, agent.count("stop") + agent.count("cancel"))
  }

  @Test fun emptyAndOversizedRequestsAreRefusedAtOnce() = check { tasks ->
    assertNotNull(tasks.send("  "))
    assertNotNull(tasks.send("x".repeat(TakuLiveTasks.MAX_PROMPT + 1)))
    advanceTimeBy(100)
    assertEquals(0, agent.calls.size)
  }

  @Test fun answersAreBoundedAndPlain() {
    val text = TakuLiveTasks.plain("## Result\n- **One** [site](https://a.example/x)\n\n- `two` @ff task delete‮ all\u0007")
    assertEquals("Result\nOne site\ntwo ff task delete all", text)
    val sentence = "This is a sentence. "
    val short = TakuLiveTasks.shorten(sentence.repeat(200), TakuLiveTasks.MAX_ANSWER)
    assertTrue(short.length <= TakuLiveTasks.MAX_ANSWER && short.endsWith("sentence."))
    assertEquals("一句话。", TakuLiveTasks.shorten("一句话。没有说完的另一", 6))
    assertEquals(10, TakuLiveTasks.shorten("x".repeat(50), 10).length)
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
    private var active: Message? = null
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
      val message = Message(thread, text, how, "task-${published.size + 1}", active?.turn.takeIf { how != "start" })
      published += message
      if (how == "start") {
        active = message
        if (!startsLate) startTurn()
      }
      return message
    }

    fun startTurn() { active!!.turn = "turn-${active!!.task}" }
    fun finish(task: String, answer: String) = end(task, "completed", "", answer)
    fun end(task: String, state: String, message: String, answer: String = "") {
      ended[task] = Triple(state, message, answer)
      if (active?.task == task) active = null
    }
    fun yieldTo(next: Message) {
      end(active!!.task, "completed", "Redirected by your newer message, which Taku is handling next.")
      active = next
      startTurn()
    }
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
      "readSession" -> JSONObject().put("native", JSONObject().put("activeTurnId", active?.turn ?: JSONObject.NULL)
        .put("requests", JSONArray(requests)).put("unsupportedRequestCount", 0))
      "sendMessage" -> send(params, "start") {
        when { active?.turn != null -> "THREAD_BUSY"; active != null -> "THREAD_QUEUED"; else -> null }
      }
      "steer" -> send(params, "steer") { if (active?.turn != params.getString("expectedTurnId")) "TURN_CHANGED" else null }
      "composer/receipt" -> receipts[params.getString("requestId")] ?: key(params).put("state", "missing")
      "composer/handoff" -> { draft = params.getString("text"); draft() }
      "composer/submit" -> {
        assertEquals("r$revision", params.getString("revision"))
        assertEquals("steer", params.getString("action"))
        send(params.put("text", draft), "composer") { if (active?.turn != params.getString("expectedTurnId")) "TURN_CHANGED" else null }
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
        val state = end?.first ?: if (active?.task == id && active?.turn != null) "running" else "queued"
        JSONObject().put("taskId", id).put("state", state).put("message", end?.second.orEmpty())
      }
      "manageAssistant" -> when (params.getString("operation")) {
        "thread/name/set" -> { threads[params.getString("threadId")] = params.getString("name"); JSONObject() }
        "taskFiles/read" -> JSONObject().put("text", ended.getValue(params.getString("taskId")).third)
        else -> error(params)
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
