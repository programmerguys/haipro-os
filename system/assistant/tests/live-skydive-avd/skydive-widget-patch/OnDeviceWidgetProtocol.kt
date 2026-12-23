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

    /** Decodes a `-2`, `-3`, or `-4` binary frame for verification in JVM unit tests. */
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
            -4 -> {
                val slot = buf.int
                val turn = buf.int
                val len = buf.int
                val body = ByteArray(len).also { buf.get(it) }
                require(!buf.hasRemaining()) { "Trailing bytes in -4 frame" }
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
                "消息已附带当前手机屏幕截图：卡片里的名称、数字、价格、克重、参数等务必以截图中真实内容为准，绝不编造；"
            } else {
                ""
            }
            return "请为需求「$label」直接生成一个完整、离线可运行、通透极简的单文件 HTML5 互动微应用。" +
                screenshotHint +
                "第 1 行先输出 `<!-- icon: 8行8字符用/分隔 -->` 专属点阵图标（`.` 空白、`#` 主墨 #1B1B1B、`*` 橙色强调点 #FF5A1F），" +
                "紧接着输出 HTML 文档（不要 markdown 代码块，不要外部 CDN，背景透明，默认紧凑 260–380px 高，" +
                "初始化后调用 window.LiveFloat?.ready(Math.ceil(document.documentElement.scrollHeight))）。" +
                "若截图/需求中有清晰且适合放入卡片的实物/菜品/商品图，" +
                "可在合适位置放最多 4 个 `<img data-slot=\"id\" data-query=\"中文物体名\" alt=\"中文物体名\" " +
                "style=\"width:64px;height:64px;border-radius:12px;object-fit:cover;background:rgba(0,0,0,0.06);\" />`" +
                "（静态直出最优；若用 JS 循环渲染，请同时在对象中写明 `id` 与 `query` 字段；不要填 src，不要外部 URL；无需图片时完全不要放）：\n$request"
        }
        return "用户点击了交互按钮「${clickedLabel.orEmpty()}」。请基于当前需求「$label」返回升级/切换后的完整自包含 HTML5 单文件文档" +
            "（仍保持背景透明、无外部 CDN、紧凑一屏、调用 window.LiveFloat?.ready(...)）。不要输出 markdown 代码块或解释。"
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
        Write a refined, minimal, self-contained HTML5 interactive widget for Android LiveFloat WebView following the Taku Feed & Panel Design System.

        Output requirements:
        - Optional first line (strongly recommended on turn 1): emit `<!-- icon: row1/row2/row3/row4/row5/row6/row7/row8 -->` (EXACTLY 8 rows separated by `/`, EXACTLY 8 chars per row: `.` empty, `#` `#1B1B1B`, `*` `#FF5A1F` accent).
        - Output ONLY one complete self-contained HTML document starting with `<!DOCTYPE html>` and ending with `</html>`.
        - Inline ALL CSS and ALL JavaScript. STRICTLY NO external CDN, NO remote images, NO fetch()/XMLHttpRequest.
        - Do NOT wrap output in markdown code fences.

        Required <head> meta:
        - <meta charset="utf-8">
        - <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">

        Visual design system:
        - Transparent background: `html, body { background: transparent; margin: 0; padding: 0; color: #1B1B1B; overflow-x: hidden; }`
        - Do NOT wrap the whole page in a dark/heavy background slab. Compact single-screen layout (~260px to 380px tall, never `100vh`).
        - Palette: `#1B1B1B`, `#FF5A1F`, `rgba(0,0,0,0.64)`, `rgba(0,0,0,0.48)`, `rgba(0,0,0,0.06)`, `rgba(0,0,0,0.08)`, `#64CE74`, `#FFC53D`, `#F14E42`.
        - All user-visible copy must be concise, natural Chinese.

        Host bridge API (window.LiveFloat):
        - Fast usable v1 first, refine on demand: on turn 1 prioritize delivering a clean, compact, fully working initial version quickly (avoid over-engineering that slows first paint). If a follow-up message arrives in the same session (e.g. bounding-box localization JSON or `Next`/refinement), answer directly and concisely using the existing context.
        - Turn 1 may include a screenshot of the current phone screen. Always use real names, numbers, prices, weights, and parameters visible in the screenshot — never fabricate them.
        - Up to 4 optional `<img data-slot="egg" data-query="煮鸡蛋" alt="煮鸡蛋" />` slots (omit `src`) when the screenshot clearly shows real items/dishes/products worth embedding. Host crops them from the original screen and patches via `window.__liveFloatPatchImages(payload)`.
        - Call `window.LiveFloat?.ready(Math.ceil(document.documentElement.scrollHeight))` after layout and dynamic height changes.
        - Optional `window.LiveFloat?.next("操作名")` for multi-turn follow-up. Do NOT duplicate host header, Pin, or Close buttons.
    """.trimIndent()
}
