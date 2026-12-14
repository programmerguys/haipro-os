package org.agentos.agent.bridge.regions

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.abs

/** A bounded display list. Data and pointer IDs never select framework operations or classes. */
class RegionScene private constructor(
  val width: Float, val height: Int, val nodes: List<Node>, val hits: List<Hit>,
  val state: JSONObject, val signature: String,
) {
  data class Hit(
    val id: String, val label: String, val x: Float, val y: Float, val w: Float, val h: Float,
    val gesture: String = "tap",
  ) {
    fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h
    fun sameBox(other: Hit) = x == other.x && y == other.y && w == other.w && h == other.h
  }

  /** The highest surface owns all gestures, even if a lower surface has a different action.
   * Alternate actions are explicit hits on the exact same rectangle, with their own IDs. */
  internal data class Button(val actions: List<Hit>) {
    val primary = actions.firstOrNull { it.gesture == "tap" } ?: actions.first()
  }

  private data class Box(val x: Float, val y: Float, val w: Float, val h: Float)
  internal val buttons by lazy {
    hits.groupBy { Box(it.x, it.y, it.w, it.h) }.values.map { group ->
      Button(group.asReversed().distinctBy { it.gesture })
    }
  }

  internal fun buttonAt(x: Float, y: Float): Button? {
    val top = hitAt(x, y) ?: return null
    return buttons.firstOrNull { top.sameBox(it.primary) }
  }

  data class Command(val op: Char, val points: List<Float>)
  data class Node(
    val id: String, val kind: String, val x: Float, val y: Float, val color: Int,
    val w: Float, val h: Float, val r: Float, val x2: Float, val y2: Float,
    val strokeWidth: Float, val text: String, val size: Float, val weight: Int, val align: String,
    val path: List<Command>, val field: String, val value: Double?, val unit: String,
    val motion: String, val opacity: Float, val sensitive: Boolean, val entity: String = "",
  ) {
    /** True when this node's recorded pixels can be reused with a translation alone.
     * Width and font environment are checked by the owning view, never shared across hosts. */
    internal fun canTranslateTo(next: Node): Boolean {
      if (sensitive || next.sensitive) return false
      if (this === next) return true
      if (id != next.id || kind != next.kind || entity != next.entity ||
        color != next.color || opacity != next.opacity || strokeWidth != next.strokeWidth) return false
      return when (kind) {
        "rect" -> w == next.w && h == next.h && r == next.r
        "circle" -> r == next.r
        "line" -> next.x - x == next.x2 - x2 && next.y - y == next.y2 - y2
        "path" -> path == next.path
        // With implicit width, even just moving x can change ellipsis.
        "text" -> text == next.text && size == next.size && weight == next.weight && align == next.align &&
          w == next.w && (w > 0f || x == next.x)
        else -> false
      }
    }

    // Reject certainly empty output; this cannot replace frame and visibility checks in the host.
    internal fun mayPaint(width: Float, height: Float): Boolean {
      if (opacity == 0f || color ushr 24 == 0) return false
      val pad = strokeWidth / 2
      fun overlaps(a: Float, b: Float, c: Float, d: Float) =
        a - pad < width && b - pad < height && c + pad > 0f && d + pad > 0f
      return when (kind) {
        "rect" -> overlaps(x, y, x + w, y + h)
        "circle" -> overlaps(x - r, y - r, x + r, y + r)
        "line" -> overlaps(minOf(x, x2), minOf(y, y2), maxOf(x, x2), maxOf(y, y2))
        "path" -> {
          var left = Float.POSITIVE_INFINITY
          var top = Float.POSITIVE_INFINITY
          var right = Float.NEGATIVE_INFINITY
          var bottom = Float.NEGATIVE_INFINITY
          for (cmd in path) for (i in cmd.points.indices step 2) {
            val px = x + cmd.points[i]
            val py = y + cmd.points[i + 1]
            left = minOf(left, px); top = minOf(top, py)
            right = maxOf(right, px); bottom = maxOf(bottom, py)
          }
          overlaps(left, top, right, bottom)
        }
        else -> text.isNotBlank() && y + size > 0f && y - 3f * size < height &&
          (align == "right" || x < width) && (align == "left" || x > 0f)
      }
    }
  }

  fun hitAt(x: Float, y: Float): Hit? = hits.lastOrNull { it.contains(x, y) }

  companion object {
    private val token = Regex("""[A-Za-z0-9_.:/-]{1,96}""")
    private val hex = Regex("""#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})""")
    private const val MAX_COORD = 8192f

    private fun JSONObject.str(key: String, limit: Int, default: String? = null): String {
      val s = (if (has(key)) opt(key) as? String else default)
      require(s != null && s.length <= limit && s.none { it < ' ' }) { "REGION_STRING " + key }
      return s
    }
    private fun JSONObject.num(key: String, default: Float? = null, min: Float = -MAX_COORD, max: Float = MAX_COORD): Float {
      val n = if (has(key)) (opt(key) as? Number)?.toFloat() else default
      require(n != null && n.isFinite() && n in min..max) { "REGION_NUMBER " + key }
      return n
    }
    private fun JSONObject.id(ids: MutableSet<String>): String {
      val id = str("id", 96)
      require(token.matches(id) && ids.add(id)) { "REGION_ID" }
      return id
    }

    /** Verify structural budgets before copying the input. The transport also bounds the raw frame. */
    private fun budget(root: Any, limit: Int) {
      var left = limit
      fun visit(v: Any?, depth: Int) {
        left -= 4
        require(depth <= 12 && left >= 0) { "REGION_LIMIT" }
        when (v) {
          is JSONObject -> for (key in v.keys()) {
            left -= key.length
            visit(v.opt(key), depth + 1)
          }
          is JSONArray -> for (i in 0 until v.length()) visit(v.opt(i), depth + 1)
          is String -> left -= v.length
          is Number -> require(v.toDouble().isFinite()) { "REGION_NUMBER" }
          else -> require(v is Boolean || v === JSONObject.NULL) { "REGION_TYPE" }
        }
        require(left >= 0) { "REGION_LIMIT" }
      }
      visit(root, 0)
    }

    fun parse(json: JSONObject, widthDp: Float): RegionScene {
      require(widthDp.isFinite() && widthDp in 1f..4096f) { "REGION_WIDTH" }
      budget(json, 65536)
      val rawHeight = json.num("height", min = 1f, max = 1024f)
      require(rawHeight.toInt().toFloat() == rawHeight) { "REGION_HEIGHT" }
      val state = if (json.has("state")) requireNotNull(json.optJSONObject("state")) { "REGION_STATE" } else JSONObject()
      budget(state, 16384)
      val input = requireNotNull(json.optJSONArray("nodes")) { "REGION_NODES" }
      require(input.length() in 1..256) { "REGION_NODES" }
      val ids = mutableSetOf<String>()
      var commands = 0
      var chars = 0
      val digest = MessageDigest.getInstance("SHA-256")
      fun stamp(value: Any) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        digest.update((bytes.size ushr 8).toByte())
        digest.update(bytes.size.toByte())
        digest.update(bytes)
      }
      stamp(widthDp)
      stamp(rawHeight)
      val nodes = List(input.length()) { i ->
        val o = requireNotNull(input.optJSONObject(i)) { "REGION_NODE" }
        val kind = o.str("kind", 10)
        require(kind in setOf("rect", "circle", "line", "text", "path")) { "REGION_KIND" }
        val id = o.id(ids)
        val x = o.num("x", 0f)
        val y = o.num("y", 0f)
        val color = o.str("color", 9, "#121212")
        require(hex.matches(color)) { "REGION_COLOR" }
        val ink = color.substring(1).toLong(16).toInt() or (if (color.length == 7) -0x1000000 else 0)
        val w = when (kind) {
          "rect" -> o.num("w", min = .01f)
          "text" -> o.num("w", 0f, min = 0f)
          else -> 0f
        }
        val h = if (kind == "rect") o.num("h", min = .01f) else 0f
        val r = when (kind) {
          "circle" -> o.num("r", min = .01f)
          "rect" -> o.num("r", 0f, min = 0f).coerceAtMost(minOf(w, h) / 2)
          else -> 0f
        }
        val x2 = if (kind == "line") o.num("x2") else 0f
        val y2 = if (kind == "line") o.num("y2") else 0f
        val stroke = when (kind) {
          "line" -> o.num("strokeWidth", 1f, .01f, 128f)
          "text" -> 0f
          else -> o.num("strokeWidth", 0f, 0f, 128f)
        }
        val text = if (kind == "text") o.str("text", 512) else ""
        val size = if (kind == "text") o.num("size", 16f, 6f, 144f) else 0f
        val weight = if (kind == "text") o.num("weight", 400f, 100f, 900f).toInt() else 0
        val align = if (kind == "text") o.str("align", 6, "left") else "left"
        require(align == "left" || align == "center" || align == "right") { "REGION_ALIGN" }
        val path = if (kind == "path") svg(o.str("d", 4096)) else emptyList()
        commands += path.size
        chars += text.length
        require(commands <= 1024 && chars <= 8192) { "REGION_LIMIT" }
        val field = o.str("field", 96, "")
        val entity = o.str("entity", 96, "")
        require(entity.isEmpty() || token.matches(entity)) { "REGION_ENTITY" }
        val quantity = if (!o.has("value")) null else requireNotNull((o.opt("value") as? Number)?.toDouble()) { "REGION_VALUE" }
        val unit = o.str("unit", 32, "")
        val motion = o.str("motion", 12, "auto")
        require(motion in setOf("auto", "instant", "fade")) { "REGION_MOTION" }
        val opacity = o.num("opacity", 1f, 0f, 1f)
        val sensitive = if (o.has("sensitive")) requireNotNull(o.opt("sensitive") as? Boolean) { "REGION_SENSITIVE" } else false
        // The visible signature excludes application state, hit labels, animation hints and code versions.
        for (v in listOf(kind, x, y, ink, w, h, r, x2, y2, stroke, text, size, weight, align, path, opacity)) stamp(v)
        Node(id, kind, x, y, ink, w, h, r, x2, y2, stroke, text, size, weight, align,
          path, field, quantity, unit, motion, opacity, sensitive, entity)
      }
      require(nodes.any { it.mayPaint(widthDp, rawHeight) }) { "REGION_EMPTY" }
      val inputHits = if (json.has("hits")) requireNotNull(json.optJSONArray("hits")) { "REGION_HITS" } else JSONArray()
      require(inputHits.length() <= 48) { "REGION_HITS" }
      ids.clear()
      val hits = List(inputHits.length()) { i ->
        val o = requireNotNull(inputHits.optJSONObject(i)) { "REGION_HIT" }
        val gesture = o.str("gesture", 12, "tap")
        require(RegionGesture.valid(gesture)) { "REGION_GESTURE" }
        val hit = Hit(o.id(ids), o.str("label", 128), o.num("x", min = 0f), o.num("y", min = 0f),
          o.num("w", min = 1f), o.num("h", min = 1f), gesture)
        require(hit.label.isNotBlank() && hit.x + hit.w <= widthDp + .01f && hit.y + hit.h <= rawHeight + .01f) { "REGION_HIT_BOUNDS" }
        hit
      }
      // A drag owns its own rectangle from DOWN. Don't silently hide a tap or let UP
      // activate a second action on the very same control. Smaller controls may overlap
      // intentionally, in which case the existing topmost-hit rule selects the owner.
      for (drag in hits) if (drag.gesture == "drag") {
        require(hits.none { it !== drag && it.sameBox(drag) }) { "REGION_DRAG_CONFLICT" }
      }
      val signature = java.math.BigInteger(1, digest.digest()).toString(16).padStart(64, '0')
      return RegionScene(widthDp, rawHeight.toInt(), nodes, hits, JSONObject(state.toString()), signature)
    }

    // Small SVG path grammar. Expand relative and implicit commands into absolute points once.
    private val part = Regex("""[MLHVQCZmlhvqcz]|[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?|[ ,]+""")
    private fun svg(d: String): List<Command> {
      val pieces = ArrayList<String>()
      var index = 0
      while (index < d.length) {
        val m = part.matchAt(d, index) ?: throw IllegalArgumentException("REGION_PATH")
        if (m.value.first() !in " ,") pieces.add(m.value)
        index = m.range.last + 1
      }
      require(pieces.firstOrNull()?.uppercase() == "M") { "REGION_PATH_START" }
      val out = mutableListOf<Command>()
      var i = 0
      var op = ' '
      var x = 0f
      var y = 0f
      var sx = 0f
      var sy = 0f
      fun point(base: Float): Float {
        val value = pieces.getOrNull(i++)?.toFloatOrNull() ?: throw IllegalArgumentException("REGION_PATH_POINT")
        val p = value + if (op.isLowerCase()) base else 0f
        require(p in -MAX_COORD..MAX_COORD) { "REGION_PATH_BOUNDS" }
        return p
      }
      while (i < pieces.size) {
        require(out.size < 256) { "REGION_PATH_LIMIT" }
        if (pieces[i].first().isLetter()) op = pieces[i++].first()
        val code = op.uppercaseChar()
        when (code) {
          'Z' -> { out.add(Command('Z', emptyList())); x = sx; y = sy; op = ' ' }
          'H' -> { x = point(x); out.add(Command('L', listOf(x, y))) }
          'V' -> { y = point(y); out.add(Command('L', listOf(x, y))) }
          'M', 'L', 'Q', 'C' -> {
            val n = when (code) { 'Q' -> 4; 'C' -> 6; else -> 2 }
            val ps = List(n) { if (it % 2 == 0) point(x) else point(y) }
            x = ps[n - 2]; y = ps[n - 1]
            if (code == 'M') { sx = x; sy = y; op = if (op == 'M') 'L' else 'l' }
            out.add(Command(code, ps))
          }
          else -> throw IllegalArgumentException("REGION_PATH")
        }
      }
      require(out.any { it.op in "LQC" }) { "REGION_PATH_EMPTY" }
      return out
    }
  }
}

/**
 * One pointer, one action, on release only. A drag which returns to its origin can never
 * turn into a tap. None of these decisions request exclusive ownership from a parent.
 */
internal class RegionGesture(
  private val origin: RegionScene.Button, private val slop: Float, private val swipe: Float,
  private val allowSwipe: Boolean,
) {
  private var moved = false
  private var firstDirection: String? = null
  private var cancelled = false

  fun move(dx: Float, dy: Float) {
    val horizontal = abs(dx)
    val vertical = abs(dy)
    if (maxOf(horizontal, vertical) > slop) moved = true
    if (!moved || maxOf(horizontal, vertical) < swipe) return
    val next = direction(dx, dy)
    if (next == null || firstDirection != null && next != firstDirection) cancelled = true
    firstDirection = next
  }

  private fun direction(dx: Float, dy: Float): String? = when {
    abs(dx) >= swipe && abs(dx) > abs(dy) * 1.5f -> if (dx > 0) "swipeRight" else "swipeLeft"
    abs(dy) >= swipe && abs(dy) > abs(dx) * 1.5f -> if (dy > 0) "swipeDown" else "swipeUp"
    else -> null
  }

  fun release(dx: Float, dy: Float, held: Boolean, end: RegionScene.Button?): RegionScene.Hit? {
    move(dx, dy)
    // A swipe may end in the empty margin, never on a different button.
    if (cancelled || end != null && end !== origin) return null
    val gesture = when {
      moved && !allowSwipe -> return null
      moved -> direction(dx, dy) ?: return null
      end == null -> return null
      held && origin.actions.any { it.gesture == "longPress" } -> "longPress"
      else -> "tap"
    }
    return origin.actions.firstOrNull { it.gesture == gesture }
  }

  companion object {
    val names = setOf("tap", "longPress", "swipeLeft", "swipeRight", "swipeUp", "swipeDown")
    fun valid(name: String) = name == "drag" || name in names
  }
}

/** A drag is transient sampling, never a business action. The origin and scale are those of
 * the committed hit rectangle and cannot change in response to preview geometry. */
internal class RegionDrag private constructor(
  private val hit: RegionScene.Hit,
  private val dispatch: (String, Float, Float, Boolean) -> Unit,
) {
  private var x = 0f
  private var y = 0f
  private var sampled = false
  private var ended = false

  fun sample(px: Float, py: Float) {
    if (ended || !px.isFinite() || !py.isFinite()) return
    val nx = ((px - hit.x) / hit.w).coerceIn(0f, 1f)
    val ny = ((py - hit.y) / hit.h).coerceIn(0f, 1f)
    if (sampled && nx == x && ny == y) return
    x = nx
    y = ny
    sampled = true
    dispatch(hit.id, nx, ny, false)
  }

  fun end() {
    if (ended) return
    ended = true
    if (sampled) dispatch(hit.id, x, y, true)
  }

  companion object {
    fun begin(hit: RegionScene.Hit, px: Float, py: Float, allowed: Boolean,
      dispatch: (String, Float, Float, Boolean) -> Unit): RegionDrag? {
      if (!allowed || hit.gesture != "drag" || !hit.contains(px, py)) return null
      return RegionDrag(hit, dispatch)
    }
  }
}
