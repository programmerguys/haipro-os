package org.agentos.agent.live.skydive

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.agentos.agent.live.auth.ChatGptTokenSource
import org.agentos.agent.live.auth.ChatGptTokens
import org.agentos.agent.live.auth.SubscriptionAccess
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveSignalingTest {
    @Test
    fun `listening starts with no invented user message and allows visible answers`() {
        val access = SubscriptionAccess { error("No network") }
        val signaling = SkydiveSignaling(access, "low", replies = SkydiveSignaling.Replies.OVERLAY)
        val session = signaling.payload("offer", "", SkydiveDisplay(640, 1152, 1080, 1920)).getValue("session").jsonObject
        assertFalse("input" in session)
        assertEquals(
            """["ink","annotations.clear"]""",
            session
                .obj("computer")
                ?.obj("drawing")
                ?.get("supported")
                .toString(),
        )
        assertTrue(session.str("context").orEmpty().contains("text1"))
    }

    @Test
    fun `in-app answers travel over ink without requiring an overlay`() {
        val access = SubscriptionAccess { error("No network") }
        val signaling = SkydiveSignaling(access, "low", replies = SkydiveSignaling.Replies.IN_APP)
        val session = signaling.payload("offer", "", SkydiveDisplay(640, 1152, 1080, 1920)).getValue("session").jsonObject
        assertTrue(
            session
                .obj("computer")
                ?.obj("drawing")
                ?.get("supported")
                .toString()
                .contains("\"ink\""),
        )
        assertTrue(session.str("context").orEmpty().contains(SkydivePrompts.LIVE_IN_APP))
        assertFalse(session.str("context").orEmpty().contains("@taku zoom in"))
    }

    @Test
    fun `the model is only told about abilities this phone really has`() {
        val signaling = SkydiveSignaling(SubscriptionAccess { error("No network") }, "low", replies = SkydiveSignaling.Replies.OVERLAY)

        fun context(abilities: SkydiveAbilities) =
            signaling
                .payload("offer", "", SkydiveDisplay(640, 1152, 1080, 1920), abilities)
                .getValue("session")
                .jsonObject
                .str("context")
                .orEmpty()

        val bare = context(SkydiveAbilities())
        assertFalse(bare.contains("@taku"))
        assertTrue(bare.contains(SkydivePrompts.LIVE_MUTE))
        assertTrue(bare.contains(SkydivePrompts.LIVE_OVERLAY))

        val mute = context(SkydiveAbilities(localActions = true))
        for (request in listOf("@taku open", "@taku look", "@taku task PROMPT", "@taku task screen:", "@taku task codex:", "@taku zoom in", "@taku zoom out")) assertTrue(request, mute.contains(request))
        assertFalse(mute.contains("@taku say"))
        assertTrue(mute.contains(SkydivePrompts.LIVE_MUTE))

        val full = context(SkydiveAbilities(localActions = true, speech = true))
        assertTrue(full.contains("@taku say"))
        assertTrue(full.contains(SkydivePrompts.LIVE_DRAWING))
        assertTrue(full.contains("be quiet by default"))
        // Speech has its own rules for when to answer.
        assertFalse(full.contains("Give a brief answer to every spoken or typed request"))
        assertFalse(full.contains(SkydivePrompts.LIVE_MUTE))
        assertFalse(full.contains("Reply on screen using computer.ink"))
        assertTrue(full.contains("computer.text"))
        assertTrue(full.contains("Typing works in every field, including passwords"))
        assertFalse(full.contains("credential entry screens"))
    }

    @Test
    fun `only the current goal and screen contract are signaled with fresh subscription credentials`() =
        runTest {
            var generation = 0
            val tokens = ChatGptTokenSource { ChatGptTokens("id", "access-${++generation}", "refresh", "account", null, null, 0) }
            val bodies = mutableListOf<String>()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        assertEquals("https://chatgpt.com/realtime/sd", request.url.toString())
                        assertEquals("Bearer access-${bodies.size + 1}", request.header("Authorization"))
                        assertEquals("account", request.header("chatgpt-account-id"))
                        assertTrue(request.header("User-Agent").orEmpty().contains("SkydiveEvents/1"))
                        bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                        val response =
                            Response
                                .Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .message("answer")
                        if (bodies.size == 1) {
                            response.code(200).body("""{"transport":{"sdp":"answer"}}""".toResponseBody()).build()
                        } else {
                            response.code(403).body("secret in upstream error".toResponseBody()).build()
                        }
                    }.build()
            val signaling = SkydiveSignaling(SubscriptionAccess(tokens), "low", client)
            val display = SkydiveDisplay(640, 1152, 1080, 1920)
            assertEquals("answer", signaling.answer("offer", "Open Clock", display, SkydiveAbilities()))
            val problem = runCatching { signaling.answer("another", "Stop", display, SkydiveAbilities()) }.exceptionOrNull()
            assertTrue(problem is SkydiveFailure && problem.message.orEmpty().contains("403"))
            assertFalse(problem.toString().contains("secret"))
            assertEquals(2, bodies.size)
            val request = Json.parseToJsonElement(bodies.first()).jsonObject
            val session = request.getValue("session").jsonObject
            assertEquals(setOf("type", "computer", "context", "input"), session.keys)
            assertEquals("skydive", session.str("type"))
            assertTrue(session.str("context").orEmpty().contains("640 by 1152"))
            val message =
                session
                    .getValue("input")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("user", message.str("role"))
            assertEquals(
                "Open Clock",
                message
                    .getValue("content")
                    .jsonArray
                    .single()
                    .jsonObject
                    .str("text"),
            )
            assertEquals("low", session.obj("computer")?.str("reasoning_effort"))
            assertEquals("[\"hangup\"]", session.obj("computer")?.get("command_extensions").toString())
            assertEquals(
                "true",
                session
                    .obj("computer")
                    ?.obj("timing")
                    ?.get("client_action_freshness")
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals("offer", request.obj("transport")?.str("sdp"))
            assertEquals("0", request.obj("transport")?.get("dcid").toString())
            assertFalse(bodies.last().contains("Open Clock"))
        }
}
