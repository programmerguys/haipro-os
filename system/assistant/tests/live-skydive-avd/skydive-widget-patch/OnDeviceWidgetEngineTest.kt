package org.agentos.agent.live.skydive

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class OnDeviceWidgetEngineTest {
    private val sampleIcon = "......../..####../.#....#./.#.*..#./.#..*.#./.#....#./..####../........"

    @Test
    fun extractsAndStripsLeadingIconMatrix() {
        val raw = "```html\n<!-- icon: $sampleIcon -->\n<!DOCTYPE html><html><body><div>hi</div></body></html>\n```"
        val (icon, stripped) = OnDeviceWidgetProtocol.extractAndStripHtmlIcon(raw)
        assertEquals(sampleIcon, icon)
        assertFalse(stripped.contains("<!-- icon:"))
        assertTrue(stripped.startsWith("<!DOCTYPE html>"))

        val html = OnDeviceWidgetProtocol.extractAndValidateHtml(stripped)
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.endsWith("</html>"))
    }

    @Test
    fun validatesIconMatrixAliasesAndRejectsInvalid() {
        val alias = "........ | ..XXXX.. | .#....#. | .#.*..#. | .#..*.#. | .#....#. | ..####.. | ........"
        assertEquals(sampleIcon, OnDeviceWidgetProtocol.normalizeIconMatrix(alias))
        assertNull(OnDeviceWidgetProtocol.normalizeIconMatrix("......../..####.."))
        assertNull(OnDeviceWidgetProtocol.normalizeIconMatrix("......../......../......../......../......../......../......../........"))
        assertNull(OnDeviceWidgetProtocol.normalizeIconMatrix("......../..#Z##../.#....#./.#.*..#./.#..*.#./.#....#./..####../........"))
        assertNull(OnDeviceWidgetProtocol.normalizeIconMatrix(null))
    }

    @Test
    fun rejectsExternalCdnAndWrapsBareMarkup() {
        val badScript = runCatching {
            OnDeviceWidgetProtocol.extractAndValidateHtml("""<html><script src="https://cdn.example.com/a.js"></script></html>""")
        }
        assertTrue(badScript.isFailure)

        val badLink = runCatching {
            OnDeviceWidgetProtocol.extractAndValidateHtml("""<html><link rel="stylesheet" href="https://cdn.example.com/a.css"></html>""")
        }
        assertTrue(badLink.isFailure)

        val wrapped = OnDeviceWidgetProtocol.extractAndValidateHtml("""<canvas id="c"></canvas>""")
        assertTrue(wrapped.contains("<!DOCTYPE html>"))
        assertTrue(wrapped.contains("viewport"))
    }

    @Test
    fun extractsStaticCommentAndDynamicJsSlots() {
        val staticHtml = """
            <!DOCTYPE html><html><body>
              <img data-slot="egg" data-query="溏心煮鸡蛋" alt="鸡蛋" />
              <img alt="香煎三文鱼" data-slot="salmon" />
              <img data-slot="dup" data-query="${'$'}{item.query}" />
              <img data-slot="egg" data-query="重复ID" />
              <img data-slot="shrimp" data-query="蒜香大虾" />
              <img data-slot="rice" data-query="糙米饭" />
              <img data-slot="extra" data-query="超出上限" />
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                WidgetSlot("egg", "溏心煮鸡蛋"),
                WidgetSlot("salmon", "香煎三文鱼"),
                WidgetSlot("shrimp", "蒜香大虾"),
                WidgetSlot("rice", "糙米饭"),
            ),
            OnDeviceWidgetProtocol.extractHtmlSlots(staticHtml),
        )

        val dynamicHtml = """
            <!DOCTYPE html><html><body><div id="list"></div><script>
              const items = [
                { id: 'egg', name: '溏心煮鸡蛋', query: '溏心煮鸡蛋', kcal: 143 },
                { id: 'salmon', query: '香煎三文鱼', kcal: 208 },
                { id: 'shrimp', query: '蒜香大虾', kcal: 99 },
              ];
              list.innerHTML = items.map(d => '<img data-slot="' + d.id + '" data-query="' + d.query + '" />').join('');
            </script></body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                WidgetSlot("egg", "溏心煮鸡蛋"),
                WidgetSlot("salmon", "香煎三文鱼"),
                WidgetSlot("shrimp", "蒜香大虾"),
            ),
            OnDeviceWidgetProtocol.extractHtmlSlots(dynamicHtml),
        )

        val commentHtml = """<!-- slots: [{"id":"a","query":"苹果"},{"id":"b","query":"香蕉"}] --><html><body></body></html>"""
        assertEquals(
            listOf(WidgetSlot("a", "苹果"), WidgetSlot("b", "香蕉")),
            OnDeviceWidgetProtocol.extractHtmlSlots(commentHtml),
        )
        assertTrue(OnDeviceWidgetProtocol.extractHtmlSlots("<!DOCTYPE html><html><body><canvas></canvas></body></html>").isEmpty())
    }

    @Test
    fun clampsSlotBoxesWithThreePercentMarginAndRejectsDegenerate() {
        assertArrayEquals(intArrayOf(191, 91, 509, 409), OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(200.0, 100.0, 500.0, 400.0), 0.03))
        assertArrayEquals(intArrayOf(0, 0, 103, 103), OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(-10.0, -5.0, 100.0, 100.0), 0.03))
        assertArrayEquals(intArrayOf(897, 897, 1000, 1000), OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(900.0, 900.0, 1050.0, 1020.0), 0.03))

        assertNull(OnDeviceWidgetProtocol.clampSlotBox(null))
        assertNull(OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(0.0, 0.0, 0.0, 0.0)))
        assertNull(OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(500.0, 100.0, 200.0, 400.0)))
        assertNull(OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(100.0, 100.0, 105.0, 300.0)))
        assertNull(OnDeviceWidgetProtocol.clampSlotBox(doubleArrayOf(100.0, Double.NaN, 400.0, 300.0)))
    }

    @Test
    fun parsesVisionResponseAndComputesCropAndScaleGeometry() {
        val slots = listOf(WidgetSlot("egg", "煮鸡蛋"), WidgetSlot("missingItem", "牛排"))
        val raw = """
            ```json
            {"slots":[
              {"id":"egg","found":true,"box":[200,100,400,400]},
              {"id":"missingItem","found":false,"box":[0,0,0,0]}
            ]}
            ```
        """.trimIndent()
        val (found, missing) = OnDeviceWidgetProtocol.parseVisionBoxesResponse(raw, slots)
        assertEquals(1, found.size)
        assertEquals("egg", found[0].first)
        assertArrayEquals(intArrayOf(194, 91, 406, 409), found[0].second)
        assertEquals(listOf("missingItem"), missing)

        assertEquals(570 to 1280, OnDeviceWidgetProtocol.computeScaledSize(1080, 2424, 1280))
        assertEquals(280 to 280, OnDeviceWidgetProtocol.computeScaledSize(500, 500, 280))
        assertEquals(200 to 150, OnDeviceWidgetProtocol.computeScaledSize(200, 150, 280))

        val rect = OnDeviceWidgetProtocol.computeCropRect(1080, 2424, intArrayOf(200, 100, 400, 400))!!
        assertEquals(108, rect[0])
        assertEquals(484, rect[1])
        assertEquals(324, rect[2])
        assertEquals(486, rect[3])
    }

    @Test
    fun encodesAndDecodesFastLaneFramesMinus2Minus3Minus4() {
        val html = "<!DOCTYPE html><html><body><div>你好</div></body></html>"
        val (sha, htmlFrame) = OnDeviceWidgetProtocol.encodeHtmlFrame(0, 2, html)
        val decodedHtml = OnDeviceWidgetProtocol.decodeFrame(htmlFrame)
        assertEquals(-2, decodedHtml.kind)
        assertEquals(0, decodedHtml.slot)
        assertEquals(2, decodedHtml.turn)
        assertEquals(sha, decodedHtml.sha256Hex)
        assertEquals(html, String(decodedHtml.payloadBytes, StandardCharsets.UTF_8))

        val iconFrame = OnDeviceWidgetProtocol.encodeIconFrame(0, sampleIcon)!!
        val decodedIcon = OnDeviceWidgetProtocol.decodeFrame(iconFrame)
        assertEquals(-3, decodedIcon.kind)
        assertEquals(0, decodedIcon.slot)
        assertEquals(sampleIcon, String(decodedIcon.payloadBytes, StandardCharsets.UTF_8))

        val validUri = "data:image/jpeg;base64,/9j/4AAQSkZJRg=="
        val rawPayload = SlotImagesPayload(
            images = mapOf("egg" to validUri, "bad" to "https://evil.example/x.jpg", "bad id" to validUri),
            missing = listOf("shrimp", "egg", "shrimp", "bad id"),
        )
        val (json, slotFrame) = OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, 1, rawPayload)!!
        val decodedSlots = OnDeviceWidgetProtocol.decodeFrame(slotFrame)
        assertEquals(-4, decodedSlots.kind)
        assertEquals(0, decodedSlots.slot)
        assertEquals(1, decodedSlots.turn)
        val parsed = JSONObject(String(decodedSlots.payloadBytes, StandardCharsets.UTF_8))
        assertEquals(json, parsed.toString())
        assertEquals(validUri, parsed.getJSONObject("images").getString("egg"))
        assertEquals(1, parsed.getJSONObject("images").length())
        assertEquals("shrimp", parsed.getJSONArray("missing").getString(0))
        assertEquals(1, parsed.getJSONArray("missing").length())
    }

    @Test
    fun pinAssetRoundTripEnforces160KbSlotImagesCapAndSafeConfigHidesKey() {
        val validUri = "data:image/jpeg;base64,/9j/4AAQSkZJRg=="
        val smallAsset = PinnedWidgetAsset(
            id = "pin-123",
            title = "高蛋白卡片",
            request = "鸡蛋三文鱼大虾对比",
            html = "<!DOCTYPE html><html><body>ok</body></html>",
            iconMatrix = sampleIcon,
            slotImages = SlotImagesPayload(mapOf("egg" to validUri), emptyList()),
            texts = listOf("高蛋白卡片", "HTML5 互动工具"),
        )
        val json = OnDeviceWidgetProtocol.buildPinAssetJson(smallAsset).toString()
        val restored = OnDeviceWidgetProtocol.parsePinAssetJson(json)
        assertNotNull(restored)
        assertEquals("pin-123", restored!!.id)
        assertEquals(sampleIcon, restored.iconMatrix)
        assertEquals(validUri, restored.slotImages!!.images["egg"])

        val oversized = "data:image/jpeg;base64," + "A".repeat(170 * 1024)
        val bigAsset = smallAsset.copy(slotImages = SlotImagesPayload(mapOf("egg" to oversized), emptyList()))
        val bigJson = OnDeviceWidgetProtocol.buildPinAssetJson(bigAsset)
        assertFalse(bigJson.has("slotImages"))
        assertTrue(bigJson.has("html"))
        assertEquals(sampleIcon, bigJson.getString("iconMatrix"))

        val cfg = DeepSeekWidgetConfig.parse("""{"apiKey":"sk-test-123456","baseUrl":"https://api.deepseek.com/"}""")
        assertEquals("https://api.deepseek.com", cfg.baseUrl)
        assertEquals("deepseek-flash", cfg.model)
        assertTrue(cfg.enabled)
        assertFalse(cfg.toSafeJson().toString().contains("sk-test-123456"))
        assertFalse(cfg.toString().contains("sk-test-123456"))
    }

    @Test
    fun buildsStage1MultimodalUserMessageAndTextOnlyFallback() {
        val promptWithImg = OnDeviceWidgetProtocol.buildHtmlTurnPrompt(
            nextTurn = 1,
            clickedLabel = null,
            label = "营养对比",
            request = "对比屏幕上的高蛋白食材",
            hasScreenshot = true,
        )
        assertTrue(promptWithImg.contains("已附当前手机截图"))
        assertTrue(promptWithImg.contains("绝不编造"))
        assertTrue(promptWithImg.contains("1.4-2.2KB"))
        assertTrue(promptWithImg.contains("750tokens"))
        assertTrue(promptWithImg.contains("id"))
        assertTrue(promptWithImg.contains("query"))
        assertEquals(2048, OnDeviceWidgetProtocol.DEFAULT_MAX_TOKENS)

        val fakeB64 = "/9j/4AAQSkZJRg=="
        val multimodal = OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(promptWithImg, fakeB64)
        assertEquals("user", multimodal.getString("role"))
        val contentArr = multimodal.getJSONArray("content")
        assertEquals(2, contentArr.length())
        assertEquals("text", contentArr.getJSONObject(0).getString("type"))
        assertEquals(promptWithImg, contentArr.getJSONObject(0).getString("text"))
        assertEquals("image_url", contentArr.getJSONObject(1).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,$fakeB64",
            contentArr.getJSONObject(1).getJSONObject("image_url").getString("url"),
        )

        val promptNoImg = OnDeviceWidgetProtocol.buildHtmlTurnPrompt(
            nextTurn = 1,
            clickedLabel = null,
            label = "AA分账",
            request = "均摊餐费",
            hasScreenshot = false,
        )
        assertFalse(promptNoImg.contains("已附当前手机截图"))

        val textOnlyNull = OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(promptNoImg, null)
        assertEquals("user", textOnlyNull.getString("role"))
        assertEquals(promptNoImg, textOnlyNull.getString("content"))

        val textOnlyBlank = OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(promptNoImg, "   ")
        assertEquals("user", textOnlyBlank.getString("role"))
        assertEquals(promptNoImg, textOnlyBlank.getString("content"))

        val slots = listOf(WidgetSlot("egg", "溏心煮鸡蛋"))
        val prefixPrompt = OnDeviceWidgetProtocol.buildVisionBoxesUserPrompt(slots, reuseSessionScreenshot = true)
        assertTrue(prefixPrompt.contains("基于前面已看到的手机屏幕截图"))
        assertTrue(prefixPrompt.contains("egg"))
        assertTrue(prefixPrompt.contains("溏心煮鸡蛋"))
        assertTrue(OnDeviceWidgetProtocol.EMBEDDED_HTML_WIDGET_GUIDE.contains("1.4–2.2 KB"))
        assertTrue(OnDeviceWidgetProtocol.EMBEDDED_HTML_WIDGET_GUIDE.contains("500–750 tokens"))
        val standalonePrompt = OnDeviceWidgetProtocol.buildVisionBoxesUserPrompt(slots, reuseSessionScreenshot = false)
        assertTrue(standalonePrompt.contains("手机屏幕视觉定位器"))
    }

    @Test
    fun matchesActiveAndPinnedCardsWithPriorityAndRecency() {
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget(null, "pin-1", "咖啡配比"))
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget("   ", "pin-1", "咖啡配比"))
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget("pin-1", "pin-1", "咖啡配比"))
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget("咖啡配比", "pin-1", "咖啡配比"))
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget("咖啡", "pin-1", "咖啡配比"))
        assertTrue(OnDeviceWidgetProtocol.matchesActiveWidget("aa", "pin-1", "AA分账"))
        assertFalse(OnDeviceWidgetProtocol.matchesActiveWidget("番茄钟", "pin-1", "咖啡配比"))
        assertFalse(OnDeviceWidgetProtocol.matchesActiveWidget("pin-2", "pin-1", "咖啡配比"))

        val pins = listOf(
            PinnedMatchCandidate(id = "pin-old", title = "咖啡手冲配比", updatedAt = 100L),
            PinnedMatchCandidate(id = "pin-new", title = "咖啡手冲配比表", updatedAt = 200L),
            PinnedMatchCandidate(id = "pin-exact", title = "咖啡", updatedAt = 50L),
            PinnedMatchCandidate(id = "pin-pomo", title = "Focus番茄钟", updatedAt = 150L),
        )
        // Exact id wins even if older.
        assertEquals(0, OnDeviceWidgetProtocol.findMatchingPinnedIndex(pins, "pin-old"))
        // Exact title wins over substring contains even if older.
        assertEquals(2, OnDeviceWidgetProtocol.findMatchingPinnedIndex(pins, "咖啡"))
        // Substring contains picks most recently updated tie-breaker.
        assertEquals(1, OnDeviceWidgetProtocol.findMatchingPinnedIndex(pins, "手冲"))
        // Case-insensitive match.
        assertEquals(3, OnDeviceWidgetProtocol.findMatchingPinnedIndex(pins, "focus"))
        // Unmatched returns null.
        assertNull(OnDeviceWidgetProtocol.findMatchingPinnedIndex(pins, "不存在的卡片"))
        assertNull(OnDeviceWidgetProtocol.findMatchingPinnedIndex(emptyList(), "咖啡"))
    }

    @Test
    fun preservesPrefixCacheMessagesAndComputesIncrementalSlotsAndUpdatePrompt() {
        val sys = JSONObject().put("role", "system").put("content", "guide")
        val u1 = JSONObject().put("role", "user").put("content", "turn1-with-screenshot")
        val a1 = JSONObject().put("role", "assistant").put("content", "<html>v1</html>")
        val uCancelled = JSONObject().put("role", "user").put("content", "cancelled-update")

        val (cleanPrefix, hasAssistant1) = OnDeviceWidgetProtocol.trimTrailingCancelledUser(listOf(sys, u1, a1))
        assertEquals(3, cleanPrefix.size)
        assertTrue(hasAssistant1)
        assertEquals("<html>v1</html>", cleanPrefix.last().getString("content"))

        val (trimmed, hasAssistant2) = OnDeviceWidgetProtocol.trimTrailingCancelledUser(listOf(sys, u1, a1, uCancelled))
        assertEquals(3, trimmed.size)
        assertTrue(hasAssistant2)
        assertEquals("<html>v1</html>", trimmed.last().getString("content"))

        // Interrupted Turn 1 (no assistant yet): keeps system + screenshot user message intact!
        val (turn1Only, hasAssistant3) = OnDeviceWidgetProtocol.trimTrailingCancelledUser(listOf(sys, u1))
        assertEquals(2, turn1Only.size)
        assertFalse(hasAssistant3)

        val validEgg = "data:image/jpeg;base64,/9j/4AAQSkZJRg=="
        val newSlots = listOf(
            WidgetSlot("egg", "煮鸡蛋"),
            WidgetSlot("salmon", "三文鱼"),
            WidgetSlot("unsafe", "坏图"),
        )
        val (reusable, toCrop) = OnDeviceWidgetProtocol.computeIncrementalSlots(
            newSlots = newSlots,
            existingImages = mapOf(
                "egg" to validEgg,
                "unsafe" to "https://evil.example/a.jpg",
                "dropped" to validEgg,
            ),
        )
        assertEquals(mapOf("egg" to validEgg), reusable)
        assertEquals(listOf(WidgetSlot("salmon", "三文鱼"), WidgetSlot("unsafe", "坏图")), toCrop)

        val updatePrompt = OnDeviceWidgetProtocol.buildHtmlUpdatePrompt("把字体放大并加按热量排序", "营养对比", hasPreviousHtml = true)
        assertTrue(updatePrompt.contains("营养对比"))
        assertTrue(updatePrompt.contains("把字体放大并加按热量排序"))
        assertTrue(updatePrompt.contains("直接基于上一版 HTML 原地修改"))
        assertTrue(updatePrompt.contains("不改图标则省略"))
        assertTrue(updatePrompt.contains("data-slot"))

        val fallbackPrompt = OnDeviceWidgetProtocol.buildHtmlUpdatePrompt("加个按钮", "旧卡", hasPreviousHtml = false)
        assertTrue(fallbackPrompt.contains("补充修改要求"))
        assertTrue(fallbackPrompt.contains("旧卡"))
    }

    @Test
    fun encodesUpdateStatusFrameAndBuildsSafeStreamingPreviewAndSoftClipsMediaAudio() {
        val frame = OnDeviceWidgetProtocol.encodeUpdateStatusFrame(
            slot = 0,
            turn = 3,
            state = "streaming",
            message = "流式生成中：自动缩放纵轴",
            chars = 840,
            previewHtml = "<!DOCTYPE html><html><body><div>预览</div></body></html>",
        )
        val decoded = OnDeviceWidgetProtocol.decodeFrame(frame)
        assertEquals(-5, decoded.kind)
        assertEquals(0, decoded.slot)
        assertEquals(3, decoded.turn)
        val obj = JSONObject(String(decoded.payloadBytes, StandardCharsets.UTF_8))
        assertEquals("streaming", obj.getString("state"))
        assertEquals(840, obj.getInt("chars"))
        assertTrue(obj.getString("previewHtml").contains("预览"))

        val partial =
            "<!-- icon: ......../..####../..#**#../..#**#../..####../......../......../........ -->\n" +
                "<!DOCTYPE html><html><head><style>.w{padding:10px}</style></head>" +
                "<body><div class=\"w\"><h3>傅里叶波形</h3><p>分量 1Hz 与 3Hz 逐点相加演示区域</p><canvas id=\"c\"></canvas><script>const x = 1"
        val preview = OnDeviceWidgetProtocol.buildStreamingPreviewHtml(partial)
        assertTrue(preview != null && preview.contains("傅里叶波形"))
        assertFalse(preview!!.contains("<script"))
        assertTrue(preview.endsWith("</body></html>"))

        // Soft limiter keeps normal samples linear and prevents 16-bit wrap/clipping at loud peaks.
        assertEquals(10_000, MediaAudioBooster.softClip(10_000.0))
        assertEquals(-10_000, MediaAudioBooster.softClip(-10_000.0))
        val loudPos = MediaAudioBooster.softClip(90_000.0)
        val loudNeg = MediaAudioBooster.softClip(-90_000.0)
        assertTrue(loudPos in 28_001..32_767)
        assertTrue(loudNeg in -32_768..-28_001)
    }
}
