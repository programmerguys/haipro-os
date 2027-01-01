package org.agentos.agent.live.qwen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QwenMemoryTest {
    private val memory = QwenMemory()

    @Test fun nothingHappenedYet() {
        memory.did("tap")
        memory.said("好")
        assertEquals("", memory.tell(news = true))
        assertEquals("", memory.words)
    }

    @Test fun stepsBelongToTheirRequest() {
        memory.asked("打开计算器")
        memory.did("open_app 计算器")
        memory.asked("算 1 加 1")
        memory.did("tap 1")
        assertEquals("以前的要求：“打开计算器”。已经做过：open_app 计算器。\n现在的要求：“算 1 加 1”。已经做过：tap 1。", memory.tell(news = false))
        assertEquals("以前的要求：“打开计算器”。已经做过：open_app 计算器。\n以前的要求：“算 1 加 1”。已经做过：tap 1。", memory.tell(news = true))
    }

    @Test fun theWordsOfASpokenRequestCanComeLate() {
        val request = memory.asked(null)
        memory.did("tap 蓝牙")
        assertEquals("现在的要求：用户刚才说的话。已经做过：tap 蓝牙。", memory.tell(news = false))
        memory.heard(request, "打开蓝牙")
        assertEquals("现在的要求：“打开蓝牙”。已经做过：tap 蓝牙。", memory.tell(news = false))
    }

    @Test fun aNoiseLeavesTheRequestBeforeItInPlace() {
        memory.asked("打开蓝牙")
        memory.did("tap 设置")
        val noise = memory.asked(null)
        memory.did("tap 蓝牙")
        memory.heard(noise, "")
        assertEquals("打开蓝牙", memory.words)
        assertEquals("现在的要求：“打开蓝牙”。已经做过：tap 设置，tap 蓝牙。", memory.tell(news = false))
        val first = QwenMemory()
        first.heard(first.asked(null), "")
        assertEquals("", first.tell(news = false))
    }

    @Test fun itStaysShort() {
        repeat(30) { request ->
            memory.asked("要求 $request " + "很长".repeat(500))
            repeat(100) { memory.did("tap 第 $it 个") }
            memory.said("好".repeat(500))
        }
        val all = memory.tell(news = false)
        assertEquals(5, all.lines().size)
        assertTrue("${all.length}", all.length < 3_500)
        assertTrue("the last steps", "tap 第 99 个" in all)
        assertFalse("tap 第 59 个，" in all)
    }
}
