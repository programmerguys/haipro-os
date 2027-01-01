package org.agentos.agent.live.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Validated on-device DeepSeek configuration loaded from `filesDir/deepseek_widget_config.json`. */
data class DeepSeekWidgetConfig(
    val apiKey: String,
    val baseUrl: String = OnDeviceWidgetProtocol.DEFAULT_BASE_URL,
    val model: String = OnDeviceWidgetProtocol.DEFAULT_MODEL,
    val enabled: Boolean = true,
) {
    /** Safe summary without ever exposing the API key. */
    fun toSafeJson(): JSONObject =
        JSONObject()
            .put("configured", true)
            .put("baseUrl", baseUrl)
            .put("model", model)
            .put("enabled", enabled)
            .put("keyLength", apiKey.length)

    override fun toString(): String =
        "DeepSeekWidgetConfig(baseUrl=$baseUrl, model=$model, enabled=$enabled, keyLength=${apiKey.length})"

    companion object {
        fun parse(rawJson: String): DeepSeekWidgetConfig {
            val obj = JSONObject(rawJson)
            val key = obj.optString("apiKey", "").trim()
            require(key.isNotEmpty() && !key.any(Char::isWhitespace)) {
                "apiKey is missing or contains whitespace"
            }
            val rawUrl = obj.optString("baseUrl", OnDeviceWidgetProtocol.DEFAULT_BASE_URL)
                .trim()
                .trimEnd('/')
            val baseUrl = rawUrl.ifEmpty { OnDeviceWidgetProtocol.DEFAULT_BASE_URL }
            val allowedUrl = baseUrl.startsWith("https://") ||
                baseUrl.startsWith("http://127.0.0.1") ||
                baseUrl.startsWith("http://localhost")
            require(allowedUrl) { "baseUrl must use https:// (or loopback http:// for local tests)" }
            val model = obj.optString("model", OnDeviceWidgetProtocol.DEFAULT_MODEL)
                .trim()
                .ifEmpty { OnDeviceWidgetProtocol.DEFAULT_MODEL }
            require(!model.any(Char::isWhitespace)) { "model name must not contain whitespace" }
            val enabled = if (obj.has("enabled")) obj.optBoolean("enabled", true) else true
            return DeepSeekWidgetConfig(apiKey = key, baseUrl = baseUrl, model = model, enabled = enabled)
        }
    }
}

/** One optional screen-cutout image slot declared by Stage 1 HTML. */
data class WidgetSlot(
    val id: String,
    val query: String,
)

/** Sanitized Stage 2 cutout payload sent over FastLane `-4` frame and optionally persisted with Pin. */
data class SlotImagesPayload(
    val images: Map<String, String>,
    val missing: List<String>,
) {
    fun toJson(): JSONObject {
        val imgObj = JSONObject()
        for ((k, v) in images) imgObj.put(k, v)
        val missArr = JSONArray()
        for (m in missing) missArr.put(m)
        return JSONObject()
            .put("images", imgObj)
            .put("missing", missArr)
    }

    fun toJsonString(): String = toJson().toString()
}

/** Decoded FastLane binary frame header (used by unit tests and protocol checks). */
data class DecodedFastFrame(
    val kind: Int,
    val slot: Int,
    val turn: Int,
    val sha256Hex: String?,
    val payloadBytes: ByteArray,
)

/** Lightweight descriptor for matching desktop pinned widget cards without Android deps. */
data class PinnedMatchCandidate(
    val id: String,
    val title: String,
    val updatedAt: Long,
)

/** Complete offline asset persisted when a user pins an HTML5 widget card on-device. */
data class PinnedWidgetAsset(
    val id: String,
    val title: String,
    val request: String,
    val engine: String = "html",
    val html: String,
    val iconMatrix: String? = null,
    val slotImages: SlotImagesPayload? = null,
    val texts: List<String> = emptyList(),
    val actionViews: Boolean = true,
    val sessionId: String = "",
    val turn: Int = 1,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * Pure Kotlin/JVM protocol, parser, sanitizer, and FastLane frame codec for the
 * fully on-device Skydive -> DeepSeek Flash -> LiveFloat HTML5 widget pipeline.
 */
object OnDeviceWidgetProtocol {
    const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    const val DEFAULT_MODEL = "deepseek-flash"
    const val MAX_HTML_BYTES = 512 * 1024
    const val MAX_ICON_BYTES = 256
    const val MAX_SLOT_IMAGES_BYTES = 512 * 1024
    const val MAX_PIN_SLOT_IMAGES_BYTES = 160 * 1024
    const val MAX_SLOT_IMAGE_URI_LEN = 256 * 1024
    const val MAX_SLOT_IMAGE_ENTRIES = 8
    const val MAX_SLOTS = 4
    const val SLOT_BOX_MARGIN = 0.03
    const val DEFAULT_MAX_TOKENS = 2048
    const val VISION_MAX_EDGE = 1280
    const val VISION_JPEG_QUALITY = 75
    const val SLOT_CROP_MAX_EDGE = 280
    const val SLOT_CROP_QUALITY = 80

    private val SLOT_ID_RE = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val DATA_IMAGE_URI_RE = Regex("^data:image/(?:jpeg|jpg|png|webp);base64,[A-Za-z0-9+/=]+$")
    private val FENCE_START_RE = Regex("^```(?:html|htm|json)?\\s*\\n?", RegexOption.IGNORE_CASE)
    private val FENCE_END_RE = Regex("\\n?```\\s*$")
    private val ICON_COMMENT_RE = Regex("<!--\\s*icon\\s*[:：]\\s*([^>]*?)-->\\s*", RegexOption.IGNORE_CASE)
    private val SLOTS_META_RE = Regex("<!--\\s*slots\\s*[:：]\\s*(\\[[\\s\\S]*?\\])\\s*-->", RegexOption.IGNORE_CASE)
    private val DOC_START_RE = Regex("<!doctype\\s+html\\b|<html\\b", RegexOption.IGNORE_CASE)
    private val DOC_END_RE = Regex("</html\\s*>", RegexOption.IGNORE_CASE)
    private val MARKUP_RE = Regex("<(?:html|body|canvas|svg|div|main|section|script|style)\\b", RegexOption.IGNORE_CASE)
    private val EXTERNAL_SCRIPT_RE = Regex("<script\\b[^>]*\\bsrc\\s*=\\s*[\"']?https?://", RegexOption.IGNORE_CASE)
    private val EXTERNAL_LINK_RE = Regex("<link\\b[^>]*\\bhref\\s*=\\s*[\"']?https?://", RegexOption.IGNORE_CASE)
    private val DATA_SLOT_PRESENCE_RE = Regex("data-slot\\s*=", RegexOption.IGNORE_CASE)
    private val DATA_SLOT_ANY_RE = Regex("data-slot|dataset\\.slot", RegexOption.IGNORE_CASE)
    private val HTML_TAG_WITH_SLOT_RE = Regex("<[A-Za-z][A-Za-z0-9-]*\\b([^>]*?\\bdata-slot\\s*=[^>]*)>", RegexOption.IGNORE_CASE)
    private val TAG_ATTR_RE = Regex("([A-Za-z_:][\\w:.-]*)\\s*=\\s*(?:\\{\\s*(?:\"([^\"]*)\"|'([^']*)')\\s*\\}|\"([^\"]*)\"|'([^']*)')")
    private val SCRIPT_BLOCK_RE = Regex("<script\\b[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)
    private val JS_OBJECT_RE = Regex("\\{[^{}]*\\}")
    private val JS_ID_RE = Regex("\\b(?:id|slot)\\s*:\\s*(?:\"([^\"]+)\"|'([^']+)')")
    private val JS_QUERY_RE = Regex("\\bquery\\s*:\\s*(?:\"([^\"]+)\"|'([^']+)')")

    /** Strip leading/trailing markdown code fences around generated HTML or JSON. */
    fun stripFences(raw: String?): String =
        raw.orEmpty()
            .trim()
            .replaceFirst(FENCE_START_RE, "")
            .replaceFirst(FENCE_END_RE, "")
            .trim()

    /** Validates and canonicalizes an 8×8 dot-matrix icon string (`/`-separated, `.` `#` `*`). */
    fun normalizeIconMatrix(raw: String?): String? {
        val cleaned = raw?.trim()?.trim('"', '\'', '`')?.trim() ?: return null
        if (cleaned.isEmpty() || cleaned.length > 512) return null
        val parts = cleaned
            .split(Regex("\\s*(?:/|\\||\\r?\\n)\\s*"))
            .map { it.trim().replace(Regex("\\s+"), "") }
            .filter { it.isNotEmpty() }
        if (parts.size != 8) return null
        var lit = 0
        val rows = ArrayList<String>(8)
        for (row in parts) {
            if (row.length != 8) return null
            val sb = StringBuilder(8)
            for (ch in row) {
                when (ch) {
                    '.', '0', '_' -> sb.append('.')
                    '#', 'X', 'x', '1' -> {
                        sb.append('#')
                        lit++
                    }
                    '*', 'o', 'O', '!', '2' -> {
                        sb.append('*')
                        lit++
                    }
                    else -> return null
                }
            }
            rows.add(sb.toString())
        }
        return if (lit > 0) rows.joinToString("/") else null
    }

    /**
     * Extracts the leading `<!-- icon: ... -->` 8×8 matrix comment from Stage 1 HTML output
     * and strips the comment cleanly from the returned HTML source.
     */
    fun extractAndStripHtmlIcon(raw: String): Pair<String?, String> {
        val unfenced = stripFences(raw)
        val searchLimit = min(unfenced.length, 600)
        val head = unfenced.substring(0, searchLimit)
        val match = ICON_COMMENT_RE.find(head) ?: return null to unfenced
        val icon = normalizeIconMatrix(match.groupValues[1])
        val stripped = (unfenced.substring(0, match.range.first) + unfenced.substring(match.range.last + 1)).trim()
        return icon to stripped
    }

    /**
     * Validates an offline self-contained HTML5 widget document, stripping markdown fences,
     * rejecting external CDN scripts/links, and wrapping bare fragments if needed.
     */
    fun extractAndValidateHtml(rawText: String): String {
        var html = stripFences(rawText)
        require(html.isNotEmpty()) { "Empty HTML output." }
        val startMatch = DOC_START_RE.find(html)
        if (startMatch != null && startMatch.range.first > 0) {
            html = html.substring(startMatch.range.first).trim()
        }
        val endMatch = DOC_END_RE.find(html)
        if (endMatch != null) {
            html = html.substring(0, endMatch.range.last + 1).trim()
        }
        require(MARKUP_RE.containsMatchIn(html)) { "Missing HTML document markup." }
        val byteLen = html.toByteArray(StandardCharsets.UTF_8).size
        require(byteLen <= MAX_HTML_BYTES) { "HTML exceeds $MAX_HTML_BYTES bytes ($byteLen)." }
        require(!EXTERNAL_SCRIPT_RE.containsMatchIn(html) && !EXTERNAL_LINK_RE.containsMatchIn(html)) {
            "External CDN script/link is forbidden; inline all CSS and JS."
        }
        if (!DOC_START_RE.containsMatchIn(html)) {
            html = "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no\">" +
                "<style>html,body{background:transparent;margin:0;padding:0;}</style></head><body>$html</body></html>"
        }
        return html
    }

    private fun unquoteAttr(value: String?): String {
        val s = value.orEmpty().trim()
        return if ((s.startsWith('"') && s.endsWith('"') && s.length >= 2) ||
            (s.startsWith('\'') && s.endsWith('\'') && s.length >= 2)
        ) {
            s.substring(1, s.length - 1).trim()
        } else {
            s
        }
    }

    private fun parseTagAttrs(attrText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in TAG_ATTR_RE.findAll(attrText)) {
            val key = m.groupValues[1]
            val value = m.groupValues[2].ifEmpty {
                m.groupValues[3].ifEmpty {
                    m.groupValues[4].ifEmpty { m.groupValues[5] }
                }
            }
            out[key] = value.trim()
        }
        return out
    }

    /**
     * Extracts up to [limit] unique screen-cutout slots from Stage 1 HTML.
     * Supports:
     * 1) `<!-- slots: [{"id":"egg","query":"煮鸡蛋"}] -->`
     * 2) Static HTML elements `<img data-slot="egg" data-query="煮鸡蛋" />`
     * 3) JS array literals `{ id: 'egg', query: '煮鸡蛋' }` inside `<script>` when `data-slot` is used.
     */
    fun extractHtmlSlots(html: String?, limit: Int = MAX_SLOTS): List<WidgetSlot> {
        val text = html.orEmpty()
        if (text.isEmpty() || limit <= 0) return emptyList()
        val slots = ArrayList<WidgetSlot>(min(limit, MAX_SLOTS))
        val seen = HashSet<String>()

        fun push(idRaw: String?, queryRaw: String?) {
            if (slots.size >= limit) return
            val id = unquoteAttr(idRaw)
            val query = unquoteAttr(queryRaw)
            if (!SLOT_ID_RE.matches(id) || query.isEmpty() || !seen.add(id)) return
            if (query.contains("\${") || query.contains("'+") || query.contains("\"+")) return
            slots.add(WidgetSlot(id = id, query = query.take(80)))
        }

        // 1) Explicit JSON metadata comment.
        for (m in SLOTS_META_RE.findAll(text)) {
            if (slots.size >= limit) break
            runCatching {
                val arr = JSONArray(m.groupValues[1])
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id").ifEmpty { item.optString("slot") }
                    push(id, item.optString("query"))
                }
            }
        }

        // 2) Static HTML attributes in any order.
        if (slots.size < limit && DATA_SLOT_PRESENCE_RE.containsMatchIn(text)) {
            for (m in HTML_TAG_WITH_SLOT_RE.findAll(text)) {
                if (slots.size >= limit) break
                val attrs = parseTagAttrs(m.groupValues[1])
                val query = attrs["data-query"].takeUnless { it.isNullOrEmpty() }
                    ?: attrs["alt"].takeUnless { it.isNullOrEmpty() }
                    ?: attrs["title"]
                push(attrs["data-slot"], query)
            }
        }

        // 3) Dynamic JS-rendered arrays referencing data-slot / dataset.slot.
        if (slots.size < limit && DATA_SLOT_ANY_RE.containsMatchIn(text)) {
            for (block in SCRIPT_BLOCK_RE.findAll(text)) {
                if (slots.size >= limit) break
                for (objMatch in JS_OBJECT_RE.findAll(block.value)) {
                    if (slots.size >= limit) break
                    val obj = objMatch.value
                    val idMatch = JS_ID_RE.find(obj) ?: continue
                    val qMatch = JS_QUERY_RE.find(obj) ?: continue
                    val id = idMatch.groupValues[1].ifEmpty { idMatch.groupValues[2] }
                    val query = qMatch.groupValues[1].ifEmpty { qMatch.groupValues[2] }
                    push(id, query)
                }
            }
        }

        return slots
    }

    /**
     * Clamps a normalized `[ymin, xmin, ymax, xmax]` box into `[0, 1000]`, rejects degenerate
     * boxes (< 10 units wide/tall), and expands by [marginRatio] (default 3%) on each side.
     */
    fun clampSlotBox(box: DoubleArray?, marginRatio: Double = SLOT_BOX_MARGIN): IntArray? {
        if (box == null || box.size != 4) return null
        if (box.any { !it.isFinite() }) return null
        val ymin = box[0].coerceIn(0.0, 1000.0)
        val xmin = box[1].coerceIn(0.0, 1000.0)
        val ymax = box[2].coerceIn(0.0, 1000.0)
        val xmax = box[3].coerceIn(0.0, 1000.0)
        val h = ymax - ymin
        val w = xmax - xmin
        if (h < 10.0 || w < 10.0) return null
        val safeMargin = max(0.0, marginRatio)
        val padY = h * safeMargin
        val padX = w * safeMargin
        return intArrayOf(
            max(0, floor(ymin - padY).toInt()),
            max(0, floor(xmin - padX).toInt()),
            min(1000, ceil(ymax + padY).toInt()),
            min(1000, ceil(xmax + padX).toInt()),
        )
    }

    /** Parses DeepSeek Vision JSON output into clamped found boxes and missing slot IDs. */
    fun parseVisionBoxesResponse(
        rawContent: String,
        slots: List<WidgetSlot>,
    ): Pair<List<Pair<String, IntArray>>, List<String>> {
        val stripped = stripFences(rawContent)
        val parsed = JSONObject(stripped)
        val items = parsed.optJSONArray("slots") ?: JSONArray()
        val byId = LinkedHashMap<String, JSONObject>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isNotEmpty() && !byId.containsKey(id)) byId[id] = item
        }
        val found = ArrayList<Pair<String, IntArray>>(slots.size)
        val missing = ArrayList<String>(slots.size)
        for (slot in slots) {
            val hit = byId[slot.id]
            val arr = hit?.optJSONArray("box")
            val clamped = if (hit?.optBoolean("found", false) == true && arr != null && arr.length() == 4) {
                clampSlotBox(DoubleArray(4) { idx -> arr.optDouble(idx, Double.NaN) })
            } else {
                null
            }
            if (clamped != null) found.add(slot.id to clamped) else missing.add(slot.id)
        }
        return found to missing
    }

    /** Validates slot IDs and data URIs, deduplicates `missing`, and strips any unsafe/external URL. */
    fun sanitizeSlotImagesPayload(raw: JSONObject?): SlotImagesPayload? {
        if (raw == null) return null
        val images = LinkedHashMap<String, String>()
        val imagesIn = raw.optJSONObject("images")
        if (imagesIn != null) {
            val keys = imagesIn.keys()
            while (keys.hasNext() && images.size < MAX_SLOT_IMAGE_ENTRIES) {
                val key = keys.next()
                if (!SLOT_ID_RE.matches(key)) continue
                val uri = imagesIn.optString(key, "")
                if (uri.length > MAX_SLOT_IMAGE_URI_LEN) continue
                if (!DATA_IMAGE_URI_RE.matches(uri)) continue
                images[key] = uri
            }
        }
        val missing = ArrayList<String>()
        val seenMissing = HashSet<String>()
        val missingIn = raw.optJSONArray("missing")
        if (missingIn != null) {
            for (i in 0 until missingIn.length()) {
                if (missing.size >= MAX_SLOT_IMAGE_ENTRIES) break
                val key = missingIn.optString(i, "")
                if (!SLOT_ID_RE.matches(key)) continue
                if (images.containsKey(key) || !seenMissing.add(key)) continue
                missing.add(key)
            }
        }
        if (images.isEmpty() && missing.isEmpty()) return null
        return SlotImagesPayload(images = images, missing = missing)
    }

    fun sanitizeSlotImagesPayload(rawJson: String?): SlotImagesPayload? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching { sanitizeSlotImagesPayload(JSONObject(rawJson)) }.getOrNull()
    }

    /** Computes proportional target dimensions fitting within [maxEdge] without upscaling. */
    fun computeScaledSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxEdge > 0) { "Dimensions must be positive" }
        val longest = max(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest.toDouble()
        val w = (width * scale).roundToInt().coerceIn(1, maxEdge)
        val h = (height * scale).roundToInt().coerceIn(1, maxEdge)
        return w to h
    }

    /** Converts a `[ymin, xmin, ymax, xmax]` normalized box (0..1000) into pixel crop `(left, top, width, height)`. */
    fun computeCropRect(imgWidth: Int, imgHeight: Int, box: IntArray): IntArray? {
        if (imgWidth <= 0 || imgHeight <= 0 || box.size != 4) return null
        val ymin = box[0].coerceIn(0, 1000)
        val xmin = box[1].coerceIn(0, 1000)
        val ymax = box[2].coerceIn(0, 1000)
        val xmax = box[3].coerceIn(0, 1000)
        val left = floor(xmin / 1000.0 * imgWidth).toInt().coerceIn(0, imgWidth - 1)
        val top = floor(ymin / 1000.0 * imgHeight).toInt().coerceIn(0, imgHeight - 1)
        val right = ceil(xmax / 1000.0 * imgWidth).toInt().coerceIn(left + 1, imgWidth)
        val bottom = ceil(ymax / 1000.0 * imgHeight).toInt().coerceIn(top + 1, imgHeight)
        val w = right - left
        val h = bottom - top
        if (w < 8 || h < 8) return null
        return intArrayOf(left, top, w, h)
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"

    /** Builds a Pin asset JSON object, dropping `slotImages` if they exceed 160KB UTF-8. */
    fun buildPinAssetJson(asset: PinnedWidgetAsset): JSONObject {
        val obj = JSONObject()
            .put("id", asset.id)
            .put("title", asset.title.take(40))
            .put("request", asset.request.take(2000))
            .put("engine", asset.engine)
            .put("html", asset.html)
            .put("actionViews", asset.actionViews)
            .put("sessionId", asset.sessionId.take(64))
            .put("turn", max(1, asset.turn))
            .put("updatedAt", asset.updatedAt)
            .put("texts", JSONArray(asset.texts.take(16)))
        normalizeIconMatrix(asset.iconMatrix)?.let { obj.put("iconMatrix", it) }
        val sanitizedSlots = asset.slotImages?.let { sanitizeSlotImagesPayload(it.toJson()) }
        if (sanitizedSlots != null && sanitizedSlots.images.isNotEmpty()) {
            val bytes = sanitizedSlots.toJsonString().toByteArray(StandardCharsets.UTF_8).size
            if (bytes <= MAX_PIN_SLOT_IMAGES_BYTES) {
                obj.put("slotImages", sanitizedSlots.toJson())
            }
        }
        return obj
    }

    fun parsePinAssetJson(rawJson: String): PinnedWidgetAsset? {
        return runCatching {
            val obj = JSONObject(rawJson)
            val id = obj.optString("id").trim()
            val html = obj.optString("html")
            if (id.isEmpty() || html.isBlank()) return@runCatching null
            val texts = obj.optJSONArray("texts")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotEmpty()) add(s.take(120))
                        if (size >= 16) break
                    }
                }
            } ?: emptyList()
            val slotImages = obj.optJSONObject("slotImages")?.let { sanitizeSlotImagesPayload(it) }
            PinnedWidgetAsset(
                id = id,
                title = obj.optString("title").trim().ifEmpty { "工具卡" }.take(40),
                request = obj.optString("request").trim().take(2000),
                engine = obj.optString("engine", "html").ifBlank { "html" },
                html = html,
                iconMatrix = normalizeIconMatrix(obj.optString("iconMatrix", "")),
                slotImages = slotImages,
                texts = texts,
                actionViews = obj.optBoolean("actionViews", true),
                sessionId = obj.optString("sessionId").trim().take(64),
                turn = max(1, obj.optInt("turn", 1)),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
            )
        }.getOrNull()
    }

    /** Encodes FastLane `-1` turn-start signal, `-2` HTML5 frame, `-3` icon frame, and `-4` slot-images frame. */
    fun encodeTurnSignal(slot: Int, turn: Int): ByteArray {
        require(slot in 0..3) { "Invalid slot index: $slot" }
        require(turn in 1..1_000_000) { "Invalid turn: $turn" }
        return ByteBuffer.allocate(12).putInt(-1).putInt(slot).putInt(turn).array()
    }

    fun encodeHtmlFrame(slot: Int, turn: Int, html: String): Pair<String, ByteArray> {
        require(slot in 0..3) { "Invalid slot index: $slot" }
        require(turn in 1..1_000_000) { "Invalid turn: $turn" }
        val htmlBytes = html.toByteArray(StandardCharsets.UTF_8)
        require(htmlBytes.isNotEmpty() && htmlBytes.size <= MAX_HTML_BYTES) {
            "HTML exceeds $MAX_HTML_BYTES bytes (${htmlBytes.size})"
        }
        val digest = sha256(htmlBytes)
        val out = ByteArrayOutputStream(16 + digest.size + htmlBytes.size)
        DataOutputStream(out).use { dos ->
            dos.writeInt(-2)
            dos.writeInt(slot)
            dos.writeInt(turn)
            dos.writeInt(htmlBytes.size)
            dos.write(digest)
            dos.write(htmlBytes)
        }
        return hex(digest) to out.toByteArray()
    }

    fun encodeIconFrame(slot: Int, rawIconMatrix: String): ByteArray? {
        require(slot in 0..3) { "Invalid slot index: $slot" }
        val normalized = normalizeIconMatrix(rawIconMatrix) ?: return null
        val iconBytes = normalized.toByteArray(StandardCharsets.UTF_8)
        if (iconBytes.isEmpty() || iconBytes.size > MAX_ICON_BYTES) return null
        val out = ByteArrayOutputStream(12 + iconBytes.size)
        DataOutputStream(out).use { dos ->
            dos.writeInt(-3)
            dos.writeInt(slot)
            dos.writeInt(iconBytes.size)
            dos.write(iconBytes)
        }
        return out.toByteArray()
    }

    fun encodeSlotImagesFrame(slot: Int, turn: Int, rawPayload: SlotImagesPayload): Pair<String, ByteArray>? {
        require(slot in 0..3) { "Invalid slot index: $slot" }
        require(turn in 1..1_000_000) { "Invalid turn: $turn" }
        val sanitized = sanitizeSlotImagesPayload(rawPayload.toJson()) ?: return null
        val json = sanitized.toJsonString()
        val jsonBytes = json.toByteArray(StandardCharsets.UTF_8)
        require(jsonBytes.isNotEmpty() && jsonBytes.size <= MAX_SLOT_IMAGES_BYTES) {
            "Slot images payload exceeds $MAX_SLOT_IMAGES_BYTES bytes (${jsonBytes.size})"
        }
        val out = ByteArrayOutputStream(16 + jsonBytes.size)
        DataOutputStream(out).use { dos ->
            dos.writeInt(-4)
            dos.writeInt(slot)
            dos.writeInt(turn)
            dos.writeInt(jsonBytes.size)
            dos.write(jsonBytes)
        }
        return json to out.toByteArray()
    }

    /**
     * Encodes a `-5` live update transition / streaming status frame pushed to `LiveFloat`
     * while an active widget card is regenerating in the background.
     */
    fun encodeUpdateStatusFrame(
        slot: Int,
        turn: Int,
        state: String,
        message: String,
        chars: Int = 0,
        previewHtml: String? = null,
    ): ByteArray {
        require(slot in 0..3) { "Invalid slot index: $slot" }
        require(turn in 1..1_000_000) { "Invalid turn: $turn" }
        val obj = JSONObject()
            .put("state", state)
            .put("message", message.take(120))
            .put("chars", chars.coerceAtLeast(0))
        if (!previewHtml.isNullOrBlank()) {
            obj.put("previewHtml", previewHtml)
        }
        val jsonBytes = obj.toString().toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(16 + jsonBytes.size)
        DataOutputStream(out).use { dos ->
            dos.writeInt(-5)
            dos.writeInt(slot)
            dos.writeInt(turn)
            dos.writeInt(jsonBytes.size)
            dos.write(jsonBytes)
        }
        return out.toByteArray()
    }

    /**
     * Extracts a safe, script-free progressive HTML snapshot from a partial SSE stream so the card
     * can start streaming visual layout before the final `<script>` finishes arriving.
     */
    fun buildStreamingPreviewHtml(partialRaw: String): String? {
        val cleaned = extractAndStripHtmlIcon(partialRaw).second
        val lower = cleaned.lowercase()
        val bodyIdx = lower.indexOf("<body")
        if (bodyIdx < 0) return null
        val bodyCloseBracket = cleaned.indexOf('>', bodyIdx)
        if (bodyCloseBracket < 0 || bodyCloseBracket + 1 >= cleaned.length) return null
        val styleEnd = lower.indexOf("</style>")
        if (lower.contains("<style") && styleEnd < 0) return null
        val headPart = cleaned.substring(0, bodyCloseBracket + 1)
        var bodySlice = cleaned.substring(bodyCloseBracket + 1)
        // Strip any partial or complete <script> block so incomplete JS never throws during streaming preview.
        val scriptIdx = bodySlice.lowercase().indexOf("<script")
        if (scriptIdx >= 0) bodySlice = bodySlice.substring(0, scriptIdx)
        // Trim any incomplete trailing HTML tag (e.g., "<div cl...").
        val lastLt = bodySlice.lastIndexOf('<')
        val lastGt = bodySlice.lastIndexOf('>')
        if (lastLt > lastGt) bodySlice = bodySlice.substring(0, lastLt)
        if (bodySlice.trim().length < 40) return null
        if (EXTERNAL_SCRIPT_RE.containsMatchIn(headPart) || EXTERNAL_LINK_RE.containsMatchIn(headPart)) return null
        return "$headPart$bodySlice</body></html>"
    }

    /** Decodes a `-2`, `-3`, `-4`, or `-5` binary frame for verification in JVM unit tests. */
    fun decodeFrame(frame: ByteArray): DecodedFastFrame {
        val buf = ByteBuffer.wrap(frame)
        val kind = buf.int
        return when (kind) {
            -2 -> {
                val slot = buf.int
                val turn = buf.int
                val len = buf.int
                val digest = ByteArray(32).also { buf.get(it) }
                val body = ByteArray(len).also { buf.get(it) }
                require(!buf.hasRemaining()) { "Trailing bytes in -2 frame" }
                DecodedFastFrame(kind, slot, turn, hex(digest), body)
            }
            -3 -> {
                val slot = buf.int
                val len = buf.int
                val body = ByteArray(len).also { buf.get(it) }
                require(!buf.hasRemaining()) { "Trailing bytes in -3 frame" }
                DecodedFastFrame(kind, slot, 0, null, body)
            }
            -4, -5 -> {
                val slot = buf.int
                val turn = buf.int
                val len = buf.int
                val body = ByteArray(len).also { buf.get(it) }
                require(!buf.hasRemaining()) { "Trailing bytes in $kind frame" }
                DecodedFastFrame(kind, slot, turn, null, body)
            }
            else -> throw IllegalArgumentException("Unsupported frame kind: $kind")
        }
    }

    fun buildHtmlTurnPrompt(
        nextTurn: Int,
        clickedLabel: String?,
        label: String,
        request: String,
        hasScreenshot: Boolean = false,
    ): String {
        if (nextTurn == 1) {
            val screenshotHint = if (hasScreenshot) {
                "已附当前手机截图，名称/数字/价格/参数以图为准绝不编造。"
            } else {
                ""
            }
            return "需求「$label」：$request\n" +
                screenshotHint +
                "按压缩单行模板直出：`<!-- icon: 8行8字符/分隔 -->`（含1–4个`*`橙点且贴合功能）+ 完整离线HTML5（单焦视图/无注释/无代码块/无CDN/单行CSS/精简ES6/目标1.4-2.2KB/≤750tokens/调window.LiveFloat?.ready）。" +
                "确有适合展示的实物/菜品/商品/封面图时加≤4个`<img data-slot=\"a\" data-query=\"物体特征\" alt=\"物体特征\">`（`id`仅用英文数字，JS渲染对象须含字面键`id`和`query`；禁填src；无需图勿加）。"
        }
        return "用户点击了交互按钮「${clickedLabel.orEmpty()}」。基于需求「$label」返回更新后的完整自包含紧凑HTML5" +
            "（无代码块/无CDN/无注释/单行CSS/精简ES6/透明背景/一屏紧凑/调window.LiveFloat?.ready(...)）。"
    }

    /**
     * Builds the Stage 1/N user message for DeepSeek chat/completions.
     * When [imageBase64] is present, emits an OpenAI-compatible multimodal content array
     * (`text` + `image_url` data URI); otherwise silently emits a plain text user message.
     */
    fun buildHtmlTurnUserMessage(
        prompt: String,
        imageBase64: String? = null,
    ): JSONObject {
        val b64 = imageBase64?.trim().orEmpty()
        if (b64.isEmpty()) {
            return JSONObject().put("role", "user").put("content", prompt)
        }
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$b64"),
                ),
            )
        return JSONObject().put("role", "user").put("content", content)
    }

    /**
     * Checks whether an `update_widget` [target] matches the currently active floating session.
     * Blank/null target always matches the active session; otherwise checks exact `cardId`,
     * case-insensitive exact `label`, or case-insensitive substring match inside `label`.
     */
    fun matchesActiveWidget(
        target: String?,
        cardId: String,
        label: String,
    ): Boolean {
        val needle = target?.trim().orEmpty()
        if (needle.isEmpty()) return true
        if (cardId == needle) return true
        if (label.equals(needle, ignoreCase = true)) return true
        if (label.contains(needle, ignoreCase = true)) return true
        return false
    }

    /**
     * Finds the best matching pinned card index for [target].
     * Priority: exact `id` -> case-insensitive exact `title` -> case-insensitive `title` contains.
     * Ties are broken by most recent `updatedAt`.
     */
    fun findMatchingPinnedIndex(
        items: List<PinnedMatchCandidate>,
        target: String?,
    ): Int? {
        val needle = target?.trim().orEmpty()
        if (needle.isEmpty() || items.isEmpty()) return null
        val exactId = items.withIndex()
            .filter { it.value.id == needle }
            .maxByOrNull { it.value.updatedAt }
        if (exactId != null) return exactId.index
        val exactTitle = items.withIndex()
            .filter { it.value.title.equals(needle, ignoreCase = true) }
            .maxByOrNull { it.value.updatedAt }
        if (exactTitle != null) return exactTitle.index
        val containsTitle = items.withIndex()
            .filter { it.value.title.contains(needle, ignoreCase = true) }
            .maxByOrNull { it.value.updatedAt }
        return containsTitle?.index
    }

    /**
     * Splits newly declared HTML slots into reusable cached images and genuinely new slots
     * that still require Stage 2 vision bbox lookup + cropping.
     */
    fun computeIncrementalSlots(
        newSlots: List<WidgetSlot>,
        existingImages: Map<String, String>,
    ): Pair<Map<String, String>, List<WidgetSlot>> {
        val reusable = LinkedHashMap<String, String>()
        val toCrop = ArrayList<WidgetSlot>()
        for (slot in newSlots) {
            val cached = existingImages[slot.id]
            if (!cached.isNullOrEmpty() && DATA_IMAGE_URI_RE.matches(cached)) {
                reusable[slot.id] = cached
            } else {
                toCrop.add(slot)
            }
        }
        return reusable to toCrop
    }

    /**
     * Builds the prefix-safe message snapshot before appending an in-place update prompt.
     * Keeps `[system, user(initial+screenshot), ..., assistant(prevHTML)]` untouched for
     * maximum DeepSeek Prefix Cache reuse, trimming only a dangling cancelled trailing `user`
     * message when a previous `assistant` response already exists.
     */
    fun trimTrailingCancelledUser(messages: List<JSONObject>): Pair<MutableList<JSONObject>, Boolean> {
        val copy = ArrayList<JSONObject>(messages)
        while (copy.size >= 3 &&
            copy.last().optString("role") == "user" &&
            copy[copy.size - 2].optString("role") == "assistant"
        ) {
            copy.removeAt(copy.lastIndex)
        }
        val hasPreviousAssistant = copy.any { it.optString("role") == "assistant" }
        return copy to hasPreviousAssistant
    }

    fun buildHtmlUpdatePrompt(
        request: String,
        label: String,
        hasPreviousHtml: Boolean = true,
    ): String {
        val req = request.trim()
        if (!hasPreviousHtml) {
            return "补充修改要求（卡片「$label」）：$req\n" +
                "请结合上面的原始需求与屏幕截图（如有），直出完整离线紧凑 HTML5：" +
                "`<!-- icon: 8行8字符/分隔 -->` + 单焦视图/透明无重背景/无代码块/无注释/无CDN/单行CSS/精简ES6/目标1.4-2.2KB/≤750tokens/调window.LiveFloat?.ready。"
        }
        return "原地修改指令（卡片「$label」）：$req\n" +
            "直接基于上一版 HTML 原地修改，保持透明无重背景、一屏紧凑、单焦视图、2行压缩结构与既有风格，只改用户要求的部分。" +
            "若需更换图标可首行输出新 `<!-- icon: 8行8字符/分隔 -->`；不改图标则省略，宿主自动沿用。" +
            "直出完整自包含离线 HTML5（无代码块/无注释/无CDN/单行CSS/精简ES6/目标1.4-2.2KB/≤750tokens/调window.LiveFloat?.ready）。" +
            "既有实物图槽的 `data-slot`/`id` 尽量保留原名以便自动贴回（禁填src）。"
    }

    /** Builds the Stage 2 vision bbox lookup prompt (short text-only follow-up when reusing Stage 1 prefix). */
    fun buildVisionBoxesUserPrompt(
        slots: List<WidgetSlot>,
        reuseSessionScreenshot: Boolean,
    ): String {
        val queryList = JSONArray()
        for (s in slots) {
            queryList.put(JSONObject().put("id", s.id).put("query", s.query))
        }
        val lead = if (reuseSessionScreenshot) {
            "基于前面已看到的手机屏幕截图，定位下列实物/元素（紧贴物体边缘，不含大面积无关文字或空白）。\n"
        } else {
            "你是手机屏幕视觉定位器。请在这张手机截图中定位下列实物/元素（紧贴物体边缘，不要包含大面积无关文字或空白）。\n"
        }
        return lead +
            "只返回 JSON：{\"slots\":[{\"id\":string,\"found\":boolean,\"box\":[ymin,xmin,ymax,xmax]}]}\n" +
            "坐标为 0 到 1000 的归一化整数（0=上/左，1000=下/右）。" +
            "画面中不存在、太模糊或无法确定时返回 found:false 且 box:[0,0,0,0]。\n" +
            "待定位清单：$queryList"
    }

    /** Embedded fallback guide matching `float-js/html-widget.md` if asset loading is unavailable. */
    val EMBEDDED_HTML_WIDGET_GUIDE: String = """
        Build a sleek, minimal, self-contained HTML5 widget for Android LiveFloat WebView (Taku Design System).

        Output rules (<=5s speed target):
        - Line 1: single-line `<!-- icon: r1/r2/r3/r4/r5/r6/r7/r8 -->` (8 rows × 8 chars: `.` empty, `#` `#1B1B1B`, `*` `#FF5A1F`, 1–4 `*` accent dots).
        - Line 2+: minified offline HTML (`<!DOCTYPE html>`..`</html>`), NO fences, NO prose, NO comments, NO external CDN/images/fetch().
        - Single focused view (no extra unrequested tabs). Target 1.4–2.2 KB / 500–750 tokens. Put `<head><style>...</style></head>` on ONE line, concise ES6 `<script>`. Mirror this compactness:
        <!-- icon: ...**.../..####../.#..#.#./#...*..#/#...*..#/.#....#./..####../........ -->
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"><style>html,body{background:transparent;margin:0;color:#1B1B1B;font:13px/1.3 -apple-system,sans-serif;user-select:none;overflow-x:hidden}.w{padding:10px 14px 12px}.r{display:flex;align-items:center;gap:8px;padding:7px;border-radius:12px;background:rgba(0,0,0,.06);margin-top:6px}.b{border:0;border-radius:99px;padding:5px 10px;background:rgba(0,0,0,.06);font:inherit}.on{background:#FF5A1F;color:#fff}</style></head><body><div class="w">...</div><script>const $=s=>document.querySelector(s),rd=()=>requestAnimationFrame(()=>window.LiveFloat?.ready(Math.ceil(document.documentElement.scrollHeight)));rd();</script></body></html>

        Visual system & reliability:
        - Transparent bg (NO dark/heavy slab), height 240–360px (never 100vh). Palette: `#1B1B1B`, `#FF5A1F`, `rgba(0,0,0,.64)`, `rgba(0,0,0,.48)`, `rgba(0,0,0,.06)`, `rgba(0,0,0,.08)`, `#64CE74`, `#FFC53D`, `#F14E42`. Concise Chinese copy. Do NOT duplicate host header/Pin/Close.
        - Canvas/SVG safety: ALWAYS set explicit non-zero CSS height (e.g., `width:100%;height:170px;display:block`) and draw inside a helper invoked on load, `requestAnimationFrame`, and `window.addEventListener('resize', draw)` (guard `w = canvas.clientWidth || 300`). NEVER leave a blank canvas!
        - Math/plot correctness: actual JS calculation and plotting functions MUST strictly match displayed formulas term-for-term; auto-scale Y-axis across the full slider range so curves never clip; wrap long multi-line equations (e.g., Maxwell's equations) so nothing clips horizontally.
        - With a screenshot, ALL names/numbers/prices/params MUST match it accurately.
        - Optional cutout slots (max 4, only for real photos/items/products): `<img data-slot="a" data-query="物体特征" alt="物体特征">` (omit `src`; ASCII `id`, literal `id`/`query` keys in JS arrays). Skip for calculators/timers/drawing/games.
        - Optional `window.LiveFloat?.next("操作名")`. Respond concisely to same-session follow-ups (bbox JSON/refinement).
    """.trimIndent()
}
