package org.agentos.agent.home.island

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.TakuLiveTask
import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.agentos.agent.home.island.TakuLiveTaskFace.Sign
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveTaskFaceTest {
  private fun task(worker: Worker, state: State) = TakuLiveTask("1", worker, "request", state, 0)
  private fun title(worker: Worker, state: State, accepted: Boolean = true, settled: Boolean = false) =
    TakuLiveTaskFace.title(task(worker, state), accepted, settled)

  @Test fun nothingSaysSentBeforeTheWorkerHasTakenIt() {
    assertEquals(R.string.taku_task_sending, title(Worker.CODEX, State.SENDING, accepted = false))
    assertEquals(R.string.taku_task_sent, title(Worker.CODEX, State.RUNNING))
    assertEquals(R.string.taku_task_working, title(Worker.CODEX, State.RUNNING, settled = true))
    assertEquals(R.string.taku_task_unsent, title(Worker.CODEX, State.FAILED, accepted = false))
    assertEquals(R.string.taku_task_failed, title(Worker.CODEX, State.FAILED))
  }

  @Test fun theBackgroundScreenHasItsOwnWords() {
    assertEquals(R.string.taku_task_screen_working, title(Worker.SCREEN, State.RUNNING))
    assertEquals(R.string.taku_task_pill_screen, TakuLiveTaskFace.pill(task(Worker.SCREEN, State.RUNNING), true))
    assertNull("the dots say it", TakuLiveTaskFace.pill(task(Worker.CODEX, State.RUNNING), true))
  }

  @Test fun anAnswerInMarkdownBecomesASentence() {
    assertEquals("已完成 天气卡片改好了，见 首页", TakuLiveTaskFace.plain("## 已完成\n\n- **天气卡片**改好了，见 [首页](https://example.com/a)。"))
    assertEquals("Done. All 3 tests pass", TakuLiveTaskFace.plain("Done. All `3` tests pass."))
    assertEquals("still going...", TakuLiveTaskFace.plain("still going..."))
    assertEquals(160, TakuLiveTaskFace.plain("好".repeat(400)).length)
  }

  private val wide: (String) -> Float = { it.length.toFloat() }

  @Test fun aLongRequestEndsAtAPause() {
    assertEquals("短的", TakuLiveTaskLines.one("短的", 10f, wide))
    assertEquals("把首页的天气改成三天…", TakuLiveTaskLines.one("把首页的天气改成三天，做好后更新到桌面", 14f, wide))
    assertEquals("a pause too early gives away the room", "好，把首页的天气改成三天预报再更新到桌面", TakuLiveTaskLines.one("好，把首页的天气改成三天预报再更新到桌面", 14f, wide))
  }

  @Test fun anAnswerBreaksAtAPauseAndNotInATime() {
    assertEquals("天气卡片已改成三天预报，\n已更新到桌面", TakuLiveTaskLines.two("天气卡片已改成三天预报，已更新到桌面", 14f, wide))
    assertEquals("最早的是 6:55 的春秋，\n要帮你留位吗？", TakuLiveTaskLines.two("最早的是 6:55 的春秋，要帮你留位吗？", 16f, wide))
    assertEquals("a text without a pause is left to the layout", "0123456789:0123456789", TakuLiveTaskLines.two("0123456789:0123456789", 14f, wide))
  }

  @Test fun theTokenIsWhatSystemUiTakes() {
    assertEquals("live-task:a1", TakuLiveTaskPayload.token("a 1"))
    assertTrue(TakuLiveTaskPayload.token("x".repeat(999)).length <= 256)
  }

  /** SystemUI's own validator, compiled from its source. It takes a payload as a whole or not at all. */
  @Test fun systemUiTakesEveryState() {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "system/island/src").isDirectory }
    val out = Files.createTempDirectory("island").toFile()
    val sources = File(root, "system/island/tests/host-shims/android/util").listFiles()!!.filter { it.extension == "java" } +
      File(root, "system/island/src/com/android/systemui/taku/island/IslandPayload.java")
    val json = JSONObject::class.java.protectionDomain.codeSource.location
    val compiler = ProcessBuilder(listOf(System.getProperty("java.home") + "/bin/javac", "-cp", File(json.toURI()).path, "-d", out.path) + sources.map { it.path })
      .redirectErrorStream(true).start()
    val said = compiler.inputStream.bufferedReader().readText()
    assertEquals(said, 0, compiler.waitFor())
    URLClassLoader(arrayOf(out.toURI().toURL(), json), ClassLoader.getSystemClassLoader().parent).use { loader ->
      val publisher = loader.loadClass("com.android.systemui.taku.island.IslandPayload\$Publisher")
      val parse = loader.loadClass("com.android.systemui.taku.island.IslandPayload").getMethod("parse", String::class.java, publisher)
      fun error(payload: JSONObject, packageName: String): Any? {
        val by = publisher.getConstructor(String::class.java, Boolean::class.javaPrimitiveType).newInstance(packageName, true)
        val result = parse.invoke(null, payload.toString(), by)
        return result.javaClass.getField("error").get(result)
      }
      for (worker in Worker.entries) for (sign in Sign.entries) for (text in listOf("短", "A very long answer 很长的回答。".repeat(30))) {
        val pill = if (sign == Sign.WORKING && worker != Worker.SCREEN) "" else "Didn't finish"
        val face = TakuLiveTaskFace(worker, sign, text.take(60), "Mac mini", TakuLiveTaskFace.plain(text), pill)
        for ((name, dots) in listOf("org.agentos.agent" to true, "org.agentos.agent.home.test" to false))
          assertNull("$worker $sign for $name", error(TakuLiveTaskPayload.of("id-1", face, "$name/org.agentos.agent.home.island.TakuLiveTaskCardService", dots), name))
      }
    }
    out.deleteRecursively()
  }
}
