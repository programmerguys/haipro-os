package org.agentos.agent.live.local

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.local.Screens.outline
import org.agentos.agent.live.local.Screens.question
import org.agentos.agent.live.local.Screens.row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPromptTest {
    private val screen = outline(*(0..9).map { row(it, "选项$it") }.toTypedArray())

    @Test fun theUsersWordsComeLast() {
        val text = LocalPrompt.question(question("打开选项3", screen, earlier = "返回"))
        assertTrue(text.startsWith("控件清单：\n选项0"))
        assertTrue(text.indexOf("返回") in 1 until text.indexOf("用户说：“打开选项3”"))
        assertTrue(text.endsWith("输出第一个动作。"))
    }

    @Test fun whatHasBeenDoneIsTold() {
        val text = LocalPrompt.question(question("找到选项30", screen, *(1..12).map { "swipe$it" }.toTypedArray(), news = listOf("屏幕变化：有了“选项20”。")))
        assertFalse("swipe4，" in text)
        assertTrue("已经做过：swipe5，" in text)
        assertTrue("屏幕变化：有了“选项20”。" in text)
        assertTrue(text.endsWith("没完成就输出下一个动作。"))
    }

    @Test fun theRequestIsTheOneThatTheUserTestedAsBest() {
        val request = LocalPrompt.request(question("返回"))
        assertEquals("qwen3-vl-2b", request.str("model"))
        assertEquals("0.0", request["temperature"].toString())
        assertEquals("128", request["max_tokens"].toString())
        assertEquals("json_schema", request.obj("response_format")!!.str("type"))
        val parts = request["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals("data:image/jpeg;base64,AQID", parts[0].jsonObject.obj("image_url")!!.str("url"))
        assertTrue("返回" in parts[1].jsonObject.str("text")!!)
    }

    @Test fun theFormHoldsEveryAction() {
        val forms = LocalPrompt.request(question("返回")).obj("response_format")!!.obj("json_schema")!!.obj("schema")!!["anyOf"]!!.jsonArray
        val actions = forms.flatMap { it.jsonObject.obj("properties")!!.obj("action")!!["enum"]!!.jsonArray }.map { it.toString().trim('"') }
        assertEquals(listOf("tap", "long_press", "swipe", "type_text", "press_key", "open_app", "circle", "say", "wait", "done"), actions)
        assertFalse("no long thoughts", "reason" in forms.toString())
    }
}
