package org.agentos.agent.live.qwen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ScreenSketchTest {
    /** A white 576 by 1280 screen with dark rectangles: left, top, right, bottom. */
    private fun sketch(vararg dark: List<Int>): ScreenSketch {
        val stride = 592
        val luma = ByteBuffer.allocateDirect(stride * 1280)
        for (y in 0 until 1280) for (x in 0 until 576) {
            val inside = dark.any { (l, t, r, b) -> x in l until r && y in t until b }
            luma.put(y * stride + x, (if (inside) 40 else 235).toByte())
        }
        return ScreenSketch(luma, stride, 576, 1280)
    }

    @Test fun aClockAndACursorAreNotAChange() {
        val before = sketch()
        assertTrue(before.same(sketch()))
        assertTrue(before.same(sketch(listOf(40, 16, 56, 32))))
        assertTrue(before.same(sketch(listOf(300, 600, 303, 630))))
    }

    @Test fun aSwitchThatFlippedIsAChangeOfAScreenAtRest() {
        val flipped = sketch(listOf(480, 600, 552, 644))
        assertFalse(sketch().same(flipped))
        assertTrue(sketch().still(flipped))
    }

    @Test fun aPageThatSlidesIsNotAtRest() {
        val page = List(12) { listOf(40, 100 + it * 90, 500, 130 + it * 90) }
        val moved = page.map { (l, t, r, b) -> listOf(l, t + 45, r, b + 45) }
        assertFalse(sketch(*page.toTypedArray()).still(sketch(*moved.toTypedArray())))
    }

    @Test fun onlyAPictureWithNothingNewIsIdentical() {
        val before = sketch()
        assertTrue(before.identical(sketch()))
        assertTrue("the clock", before.identical(sketch(listOf(40, 16, 56, 32))))
        assertFalse("a tick", before.identical(sketch(listOf(300, 600, 306, 606))))
        assertFalse("a cursor", before.identical(sketch(listOf(300, 600, 303, 630))))
        assertFalse("right below the status bar", before.identical(sketch(listOf(300, 70, 306, 76))))
    }

    @Test fun theGlowAlongTheEdgesIsNotNews() {
        fun glowing(brightness: Int): ScreenSketch {
            val luma = ByteBuffer.allocateDirect(576 * 1280)
            for (y in 0 until 1280) for (x in 0 until 576) luma.put(y * 576 + x, (if (x < 12 || x >= 564 || y >= 1268) brightness else 20).toByte())
            return ScreenSketch(luma, 576, 576, 1280)
        }
        assertTrue(glowing(40).identical(glowing(60)))
        assertFalse(glowing(40).identical(glowing(160)))
    }

    @Test fun aPictureIsSentAtTheSizeThatStillReadsWell() {
        assertEquals(384 to 864, ScreenPicture.size(560, 1264))
        assertEquals(384 to 864, ScreenPicture.size(576, 1280))
        assertEquals(864 to 384, ScreenPicture.size(1264, 560))
        assertEquals("never larger", 320 to 320, ScreenPicture.size(320, 320))
    }

    @Test fun theAddressComesFromTheWorkspace() {
        assertEquals("wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime", QwenEndpoint.url(""))
        assertEquals("wss://ws-abc123.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime", QwenEndpoint.url("ws-abc123"))
        assertEquals("ws-abc123", QwenEndpoint.workspace(" ws-ABC123 "))
        assertEquals("ws-abc123", QwenEndpoint.workspace(QwenEndpoint.url("ws-abc123")))
        assertEquals("llm-x1y2", QwenEndpoint.workspace("llm-x1y2"))
        for (wrong in listOf("", "a b", "ws_abc", "https://example.com/ws-abc123", "evil.com/x.maas.aliyuncs.com", "ws-abc@evil", "-ws-")) {
            assertNull(wrong, QwenEndpoint.workspace(wrong))
        }
        assertNull("a key in the wrong field", QwenEndpoint.workspace("sk-0123456789abcdef0123456789abcdef"))
    }
}
