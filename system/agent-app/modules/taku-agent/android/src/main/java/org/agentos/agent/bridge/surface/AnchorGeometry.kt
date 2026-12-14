package org.agentos.agent.bridge.surface

/** Pixels in a single embedded window. No View, previous content, or executable callback. */
internal data class AnchorBox(val x: Float, val y: Float, val w: Float, val h: Float) {
  fun visible(width: Int, height: Int) = x < width && y < height && x + w > 0 && y + h > 0 &&
    w > 0f && h > 0f && x.isFinite() && y.isFinite() && w.isFinite() && h.isFinite()

  fun intersects(other: AnchorBox) = x < other.x + other.w && other.x < x + w &&
    y < other.y + other.h && other.y < y + h

  /** Apply scale around the target view's center, then translate in parent coordinates. */
  fun startingAt(old: AnchorBox): AnchorDelta = AnchorDelta(
    old.x - x + (old.w - w) * 0.5f, old.y - y + (old.h - h) * 0.5f, old.w / w, old.h / h,
  )

  /** Text and icons are already laid out at the destination. Do not warp glyphs to fit the old
   * rectangle. Keep a shared edge stationary, otherwise use the center, and reveal only this node. */
  fun contentStart(old: AnchorBox): AnchorDelta {
    val full = startingAt(old)
    // Yoga can round the bottom edge to the adjacent pixel when reflowing a row.
    if (kotlin.math.abs(old.w - w) <= 1f && kotlin.math.abs(old.h - h) <= 1f)
      return AnchorDelta(old.x - x, old.y - y)
    if (full.sx == full.sy && full.sx in 0.9f..1.1f) return full
    val dx = if (old.x == x || old.x + old.w == x + w) 0f else full.dx
    val dy = if (old.y == y || old.y + old.h == y + h) 0f else full.dy
    return AnchorDelta(dx, dy, reveal = true)
  }

  fun transformed(by: AnchorDelta): AnchorBox = AnchorBox(
    x + by.dx + w * (1 - by.sx) * 0.5f, y + by.dy + h * (1 - by.sy) * 0.5f, w * by.sx, h * by.sy,
  )
}

internal data class AnchorDelta(val dx: Float = 0f, val dy: Float = 0f, val sx: Float = 1f, val sy: Float = 1f,
  val reveal: Boolean = false, val clearAt: Float? = null) {
  fun opacity(remaining: Float): Float {
    val clear = clearAt ?: return if (reveal) 1f - 0.65f * remaining else 1f
    return if (remaining <= 0f) 1f else (1f - remaining / clear.coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
  }
  val moved get() = dx != 0f || dy != 0f
  val scaled get() = sx != 1f || sy != 1f
  fun remaining(fraction: Float) = AnchorDelta(dx * fraction, dy * fraction, 1 + (sx - 1) * fraction, 1 + (sy - 1) * fraction)
}

internal class AnchorScene(val width: Int, val height: Int, val revision: String?) {
  val boxes = mutableMapOf<String, AnchorBox>()
  private val seen = mutableSetOf<String>()

  /** Suppress every occurrence of a reused ID, even when one of the views is hidden. */
  fun record(id: String, box: AnchorBox?) {
    if (!seen.add(id)) boxes.remove(id)
    else if (box != null && box.visible(width, height)) boxes[id] = box
  }

  fun match(old: AnchorScene, reload: Boolean): Map<String, AnchorDelta> {
    if (width != old.width || height != old.height) return emptyMap()
    if (!reload && (revision == null || old.revision == null || revision == old.revision)) return emptyMap()
    val deltas = mutableMapOf<String, AnchorDelta>()
    for ((id, target) in boxes) {
      val origin = old.boxes[id] ?: continue
      val delta = target.contentStart(origin)
      if (delta.dx.isFinite() && delta.dy.isFinite() && delta.sx.isFinite() && delta.sy.isFinite() &&
        delta.sx > 0f && delta.sy > 0f) deltas[id] = delta
    }
    // A wide incoming projection can cover the neighbouring title even with no scale.
    // Both rectangles follow the same interpolated clock. Find the last clear fraction
    // starting at the destination. Never hide the smaller, stationary reading target.
    for ((id, delta) in deltas) {
      if (!delta.reveal) continue
      val initial = old.boxes.getValue(id)
      val target = boxes.getValue(id)
      if (initial.w >= target.w && initial.h >= target.h) continue
      var limit = 1f
      for ((otherId, path) in deltas) {
        if (id == otherId) continue
        val other = boxes.getValue(otherId)
        val source = old.boxes.getValue(otherId)
        if (target.intersects(other) || initial.intersects(source)) continue
        // If both have grown, only defer the larger expansion. Break ties deterministically.
        val growth = (target.w / initial.w) * (target.h / initial.h)
        val otherGrowth = (other.w / source.w) * (other.h / source.h)
        if (path.reveal && (source.w < other.w || source.h < other.h) &&
          (growth < otherGrowth || (growth == otherGrowth && id < otherId))) continue
        fun overlaps(t: Float) = target.transformed(delta.remaining(t)).intersects(other.transformed(path.remaining(t)))
        if (!overlaps(1f)) continue
        var clear = 0f
        var overlapping = 1f
        repeat(12) {
          val mid = (clear + overlapping) / 2
          if (overlaps(mid)) overlapping = mid else clear = mid
        }
        limit = minOf(limit, clear)
      }
      if (limit < 1f) deltas[id] = delta.copy(clearAt = limit)
    }
    return deltas
  }
}
