package org.agentos.agent.live.log

import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZonedDateTime

class SessionLogFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val start = ZonedDateTime.parse("2026-12-17T03:04:05+08:00")
    private val directory by lazy { File(folder.root, "taku-live-logs") }
    private val logs by lazy { SessionLogFiles(directory, dispatcher = Dispatchers.Unconfined) }

    private fun line(text: String) = buildJsonObject { put("user_text", text) }

    @Test fun eachLineIsInTheFileAtOnce() {
        val write = logs.begin(start, "0f8e-1") { emptyList() }
        write(line("一\n二"))
        write(line("三"))
        val file = File(directory, "20261217-030405-0f8e-1.jsonl")
        assertEquals(listOf("""{"user_text":"一\n二"}""", """{"user_text":"三"}"""), file.readLines())
    }

    @Test fun onlyTheNewestThirtyStayAndNothingElseIsTouched() {
        directory.mkdirs()
        val other = File(directory, "notes.txt").apply { writeText("mine") }
        for (n in 0 until 35) logs.begin(start.plusMinutes(n.toLong()), "s$n") { emptyList() }(line("x"))
        assertEquals(30, logs.names().size)
        assertEquals("20261217-033805-s34.jsonl", logs.names().first())
        assertEquals("20261217-030905-s5.jsonl", logs.names().last())
        assertTrue(other.exists())
    }

    @Test fun keysNeverReachTheFile() {
        val secrets = listOf("sk-ws-H.EXAMPLE.saved", "short1", "llm-workspace1")
        val write = logs.begin(start, "s") { secrets }
        val leaks =
            secrets +
                listOf(
                    "sk-0123456789abcdef0123",
                    "AIzaSyA-0123456789_0123456789abcdefgh",
                    "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abc",
                    "0123456789abcdef0123456789abcdef",
                )
        leaks.forEach { write(line("第一行\n$it 后面")) }
        write(line("Authorization: Bearer abc.def"))
        write(buildJsonObject { put("sk-0123456789abcdef0123", JsonObject(mapOf("session_id" to line("x")))) })
        write(line("会话 6f1d2c3b-aaaa-bbbb-cccc-0123456789ab"))
        val file = logs.file(logs.names().single())!!
        val text = file.readText()
        (leaks + "abc.def").forEach { assertFalse(it, it in text) }
        assertTrue("a session ID is no key", "6f1d2c3b-aaaa-bbbb-cccc-0123456789ab" in text)
        file.readLines().forEach { Json.parseToJsonElement(it).jsonObject }
    }

    @Test fun aFullDiskCostsTheLogAndNotTheSession() {
        File(folder.root, "taku-live-logs").writeText("a file where the directory should be")
        var problems = 0
        val write = SessionLogFiles(directory, dispatcher = Dispatchers.Unconfined) { problems++ }.begin(start, "s") { emptyList() }
        repeat(3) { write(line("x")) }
        assertEquals("told once", 1, problems)
    }

    @Test fun onlyLogsCanBeRead() {
        logs.begin(start, "s") { emptyList() }(line("x"))
        File(folder.root, "secret.jsonl").writeText("no")
        assertNotNull(logs.file("20261217-030405-s.jsonl"))
        for (name in listOf("", "latest", "../secret.jsonl", "20261217-030405-/../../secret.jsonl", "20261217-030405-x.jsonl")) assertNull(name, logs.file(name))
    }
}
