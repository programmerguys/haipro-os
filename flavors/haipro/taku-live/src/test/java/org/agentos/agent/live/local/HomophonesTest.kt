package org.agentos.agent.live.local

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the recogniser wrote is from a test with its real model. */
class HomophonesTest {
    private val sounds =
        "看kan 苗miao 秒miao 表biao 在zai 再zai 观guan 关guan 掉diao 它ta 日ri 里li 历li 打da 开kai 震zhen 振zhen 动dong 声sheng 音yin 和he 进jin 入ru " +
            "电dian 磁ci 池chi 往wang 下xia 滑hua 话hua 设she 置zhi 这zhe 是shi 什shen 么me 页ye 面mian 生sheng"
    private val readings = sounds.split(' ').associate { it[0] to it.drop(1) }
    private val homophones = Homophones { readings[it] ?: it.toString() }

    private fun mend(
        text: String,
        vararg names: String,
    ) = homophones.mend(text, names.toList())

    @Test fun theNameOnTheScreenWins() {
        assertEquals("看看秒表", mend("看看苗表", "闹钟", "秒表"))
        assertEquals("打开日历", mend("打开日里", "日历"))
        assertEquals("进入声音和振动", mend("进入声音和震动", "声音和振动"))
        assertEquals("and only that", "看看苗表", mend("看看苗表", "闹钟"))
    }

    @Test fun ordersAreKnownWithoutAName() {
        assertEquals("再关掉它", mend("在观掉它"))
        assertEquals("往下滑", mend("往下话"))
    }

    @Test fun neighbouringSoundsAreOne() {
        assertEquals("打开电池", mend("打开电磁", "电池"))
    }

    @Test fun whatIsWrittenRightStays() {
        assertEquals("这是什么页面", mend("这是什么页面", "生音"))
        assertEquals("声音", mend("声音", "声音", "生音"))
        assertEquals("", mend("", "电池"))
        assertEquals("one syllable is not enough", "关", mend("关", "观"))
        assertEquals("打开 Wi-Fi", mend("打开 Wi-Fi", "Wi-Fi"))
    }
}
