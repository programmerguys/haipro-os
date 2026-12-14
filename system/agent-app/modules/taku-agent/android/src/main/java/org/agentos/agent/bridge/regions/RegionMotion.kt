package org.agentos.agent.bridge.regions

import org.agentos.agent.bridge.regions.RegionScene.Node
import org.agentos.agent.bridge.regions.RegionScene.Command

/** The starting point of an interrupted transition is the frame currently on the canvas. */
internal data class RegionFrame(val height: Float, val nodes: List<Node>) {
  /** Drag previews borrow only paint commands. Layout and interaction stay on the committed frame. */
  fun preview(scene: RegionScene) = RegionFrame(height, scene.nodes)

  companion object {
    fun of(scene: RegionScene?) = RegionFrame(scene?.height?.toFloat() ?: 0f, scene?.nodes.orEmpty())
  }
}

/** One shared clock for related nodes. The content is never warped and replaced text is never retained. */
internal class RegionMotion(
  val from: RegionFrame, scene: RegionScene?, reduced: Boolean = false,
  private val measure: (Node) -> Glyph = { Glyph(it.size * it.text.length, it.size * .8f, it.size * .2f) },
) {
  data class Glyph(val width: Float, val above: Float, val below: Float)
  val target = RegionFrame.of(scene)
  private val collapsing = scene == null
  private val old = anchors(from.nodes, target.nodes)
  private val noContinuity = from.height > 0f && old.isEmpty()
  private val tracks = run {
    if (collapsing) from.nodes.filterNot { it.sensitive || it.motion == "instant" }.map { Track(it, it.copy(opacity = 0f)) }
    else target.nodes.map { next ->
      val previous = old[next.id]
      if (previous?.kind == "text" && next.kind == "text" && previous.align != next.align &&
        previous.field == next.field && !previous.sensitive && !next.sensitive && next.motion == "auto") {
        // RN and Canvas text positions are alignment-dependent anchors. Compare actual ink centres.
        val before = centred(previous)
        val after = centred(next)
        Track(start(before, after), after)
      } else Track(start(previous, next), next)
    }
  }
  private val moves = !collapsing && !reduced && tracks.any { it.geometry }
  private val routed = if (moves && tracks.any { it.geometry && it.b.kind == "rect" }) routes() else emptyMap()
  val exchanging = !routed.isNullOrEmpty()
  private val reveal = if (moves && routed?.isEmpty() == true) crossingLabels() else emptySet()
  val durationMs = when {
    reduced -> 0L
    routed == null -> 160L
    exchanging -> 330L
    collapsing && tracks.isEmpty() -> 0L
    from.height != target.height -> if (collapsing) 190L else 240L
    tracks.any { it.geometry } -> 220L
    tracks.any { it.changed } -> 170L
    else -> 0L
  }

  fun sample(fraction: Float): RegionFrame {
    if (fraction >= 1f || durationMs == 0L) return target
    val t = fraction.coerceIn(0f, 1f)
    // A crowded permutation has no collision-free straight path. Draw only the
    // new labels at their final positions and reveal the changed group locally.
    // Never let one failing route suppress motion for the entire program.
    if (routed == null) {
      val opacity = .34f + .66f * t
      return RegionFrame(mix(from.height, target.height, t), target.nodes.mapIndexed { index, node ->
        if (tracks[index].changed && !node.sensitive && node.motion != "instant")
          node.copy(opacity = node.opacity * opacity)
        else node
      })
    }
    if (!exchanging) return RegionFrame(mix(from.height, target.height, t), tracks.map {
      if (it.b.id in reveal) it.b.copy(opacity = it.b.opacity * (.35f + .65f * t)) else it.sample(t)
    })
    val travel = smooth((t - .28f) / .44f)
    return RegionFrame(mix(from.height, target.height, travel), tracks.map { track ->
      val route = routed?.get(track.b.id)
      when {
        route == null -> track.sample(travel)
        t < .28f -> route.enter.sample(smooth(t / .28f))
        t < .72f -> route.travel(travel)
        else -> route.leave.sample(smooth((t - .72f) / .28f))
      }
    })
  }

  private fun smooth(v: Float): Float {
    val t = v.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }

  private fun centred(n: Node) = n.copy(x = centre(n, measure(n)), align = "center")
  private fun centre(n: Node, g: Glyph) = n.x + when (n.align) {
    "right" -> -g.width / 2
    "center" -> 0f
    else -> g.width / 2
  }

  private class Route(val enter: Track, val exchange: Track, val leave: Track, val order: Int = 0) {
    fun travel(t: Float): Node {
      // Move labels into their columns before their baselines converge. On the reverse
      // journey separate the baselines first. No changes to glyph width or typography.
      val x = when (order) {
        1 -> 1f - (1f - t) * (1f - t) * (1f - t) * (1f - t) * (1f - t) * (1f - t)
        -1 -> t * t * t * t * t * t
        else -> t
      }
      return exchange.sample(t, x)
    }
  }
  private data class Bounds(val cx: Float, val cy: Float, val w: Float, val h: Float)
  private fun bounds(n: Node): Bounds = when (n.kind) {
    "text" -> measure(n).let { Bounds(centre(n, it), n.y + (it.below - it.above) / 2, it.width, it.above + it.below) }
    "circle" -> Bounds(n.x, n.y, 2 * n.r, 2 * n.r)
    else -> Bounds(n.x + n.w / 2, n.y + n.h / 2, n.w, n.h)
  }

  private fun left(a: Node, b: Node) = a.x + a.w <= b.x
  private fun above(a: Node, b: Node) = a.y + a.h <= b.y
  private fun apart(a: Node, b: Node) = left(a, b) || left(b, a) || above(a, b) || above(b, a)

  /** Text-only rows have no containing rectangle to lane-pack. If their glyphs would cross,
   * reveal only those labels in place. Find the time interval where both linear bounds
   * intersect, instead of mistaking two parallel diagonal moves for a collision. */
  private fun crossingLabels(): Set<String> {
    if (tracks.none { it.b.kind == "text" && it.geometry }) return emptySet()
    val labels = tracks.filter { it.b.kind == "text" && it.b.opacity > 0f }
    if (labels.size < 2) return emptySet()
    val after = labels.map { bounds(it.b) }
    val before = labels.mapIndexed { i, track -> if (track.geometry) bounds(track.a) else after[i] }
    val moving = labels.indices.filter { labels[it].geometry }
    val result = mutableSetOf<String>()
    val fixed = ArrayDeque<Int>()
    fun reveal(i: Int) {
      if (labels[i].geometry && result.add(labels[i].b.id)) fixed.addLast(i)
    }
    // Reuse a single intersection window over all pairs on this frame.
    var first = 0f
    var last = 1f
    fun overlap(start: Float, end: Float): Boolean {
      if (start <= 0f && end <= 0f) return false
      if (start <= 0f) first = maxOf(first, start / (start - end))
      if (end <= 0f) last = minOf(last, start / (start - end))
      return first < last
    }
    fun intersects(a: Bounds, b: Bounds, c: Bounds, d: Bounds): Boolean {
      first = 0f
      last = 1f
      val w = (a.w + c.w) / 2
      val w2 = (b.w + d.w) / 2
      val h = (a.h + c.h) / 2
      val h2 = (b.h + d.h) / 2
      return overlap(w + a.cx - c.cx, w2 + b.cx - d.cx) &&
        overlap(w - a.cx + c.cx, w2 - b.cx + d.cx) &&
        overlap(h + a.cy - c.cy, h2 + b.cy - d.cy) &&
        overlap(h - a.cy + c.cy, h2 - b.cy + d.cy)
    }
    for (i in moving) for (j in labels.indices) {
      if (labels[j].geometry && j >= i) continue
      if (!intersects(before[i], after[i], before[j], after[j])) continue
      reveal(i)
      reveal(j)
    }
    // Once parked at its destination, a label can obstruct a previously clear path.
    // Check that new obstacle once, including any secondary displacements.
    while (fixed.isNotEmpty()) {
      val obstacle = after[fixed.removeFirst()]
      for (i in moving) {
        if (labels[i].b.id !in result && intersects(before[i], after[i], obstacle, obstacle)) reveal(i)
      }
    }
    return result
  }

  /** A straight tween is safe when a separating edge exists throughout. Otherwise first
   * compact into two lanes, then move the disjoint boxes, then restore the final widths.
   * Ambiguous clusters and shapes that cannot carry legible glyphs commit directly. */
  private fun routes(): Map<String, Route>? {
    val boxes = tracks.filter { it.b.kind == "rect" && it.b.strokeWidth == 0f &&
      it.b.motion == "auto" && it.a.opacity > 0f && it.b.opacity > 0f && !it.b.sensitive }
    val ends = mutableMapOf<String, Pair<Node, Node>>()
    for (i in boxes.indices) for (j in 0 until i) {
      val u = boxes[i]
      val v = boxes[j]
      if (!apart(u.a, v.a) || !apart(u.b, v.b) ||
        left(u.a,v.a) && left(u.b,v.b) || left(v.a,u.a) && left(v.b,u.b) ||
        above(u.a,v.a) && above(u.b,v.b) || above(v.a,u.a) && above(v.b,u.b)) continue
      if (u.b.id in ends || v.b.id in ends) return null
      val horizontal = !(left(u.a,v.a) && left(v.b,u.b) || left(v.a,u.a) && left(u.b,v.b))
      val first = if (horizontal) {
        when {
          left(u.a,v.a) || left(u.b,v.b) -> true
          left(v.a,u.a) || left(v.b,u.b) -> false
          else -> u.b.id < v.b.id
        }
      } else when {
        above(u.a,v.a) || above(u.b,v.b) -> true
        above(v.a,u.a) || above(v.b,u.b) -> false
        else -> u.b.id < v.b.id
      }
      fun compact(a: Node, b: Node, near: Boolean): Node {
        val start = if (horizontal) minOf(a.x,b.x) else minOf(a.y,b.y)
        val end = if (horizontal) maxOf(a.x+a.w,b.x+b.w) else maxOf(a.y+a.h,b.y+b.h)
        val span = if (horizontal) a.w else a.h
        val length = minOf(span, (end - start) * .48f)
        val offset = if (near) start else end - length
        return if (horizontal) a.copy(x = offset, w = length) else a.copy(y = offset, h = length)
      }
      ends[u.b.id] = compact(u.a,v.a,first) to compact(u.b,v.b,first)
      ends[v.b.id] = compact(v.a,u.a,!first) to compact(v.b,u.b,!first)
    }
    if (ends.isEmpty()) return emptyMap()
    val parents = tracks.filter { it.b.id in ends }
    val result = mutableMapOf<String, Route>()
    for (parent in parents) {
      val (startLane,endLane) = ends.getValue(parent.b.id)
      val before = mutableListOf<Node>()
      val after = mutableListOf<Node>()
      for (child in tracks) {
        if (child.b.id in ends || child.b.sensitive || child.b.motion != "auto") continue
        val b = child.b
        if (b.kind != "text" && b.kind != "circle" && b.kind != "rect") continue
        val box = bounds(b)
        if (!inside(box, parent.b)) continue
        // Ignore underlays, notably the outer backdrop, that also contain this rectangle.
        if (b.kind == "rect" && (b.w >= parent.b.w || b.h >= parent.b.h)) continue
        if (child.a.opacity > 0f) {
          if (!inside(bounds(child.a), parent.a)) return null
          before.add(child.a)
        }
        after.add(child.b)
      }
      val inLane = pack(parent.a, startLane, before) ?: return null
      val outLane = pack(parent.b, endLane, after) ?: return null
      fun spread(nodes: List<Node>): Float {
        if (nodes.size < 2) return 0f
        val centres = nodes.map { bounds(it).cy }
        return centres.max() - centres.min()
      }
      val delta = spread(before) - spread(after)
      val order = when {
        startLane.x != endLane.x || kotlin.math.abs(startLane.w - endLane.w) > 4f -> 0
        delta > 12f -> 1
        delta < -12f -> -1
        else -> 0
      }
      for (child in tracks) {
        val id = child.b.id
        val a = inLane[id]
        val b = outLane[id] ?: continue
        val end = if (a == null) b.copy(opacity = 0f) else b
        val start = a ?: end
        result[id] = Route(Track(child.a, start), Track(start, end), Track(end, child.b), order)
      }
      result[parent.b.id] = Route(Track(parent.a,startLane), Track(startLane,endLane), Track(endLane,parent.b))
    }
    return result
  }

  private fun inside(b: Bounds, n: Node) = b.cx >= n.x && b.cx <= n.x + n.w && b.cy >= n.y && b.cy <= n.y + n.h

  /** Pack real ink bounds along the short axis. Preserve natural glyph size, baseline and
   * alignment. A forward and backward pass keep neighbouring labels apart, including at
   * the edges. Content already authored on separate rows can use the same x positions. */
  private fun pack(box: Node, lane: Node, nodes: List<Node>): Map<String, Node>? {
    val horizontal = lane.y == box.y && lane.h == box.h
    val original = if (horizontal) box.x else box.y
    val dest = if (horizontal) lane.x else lane.y
    val extent = if (horizontal) lane.w else lane.h
    val scale = extent / if (horizontal) box.w else box.h
    val bounds = nodes.associate { it.id to bounds(it) }
    fun pos(b: Bounds) = if (horizontal) b.cx else b.cy
    fun size(b: Bounds) = if (horizontal) b.w else b.h
    fun share(a: Bounds, b: Bounds) = if (horizontal)
      kotlin.math.abs(a.cy - b.cy) < (a.h + b.h) / 2
    else kotlin.math.abs(a.cx - b.cx) < (a.w + b.w) / 2
    val sorted = nodes.sortedBy { pos(bounds.getValue(it.id)) }
    val mid = FloatArray(sorted.size)
    val result = mutableMapOf<String, Node>()
    for (i in sorted.indices) {
      val b = bounds.getValue(sorted[i].id)
      mid[i] = maxOf(dest + 3f + size(b)/2, dest + (pos(b) - original) * scale)
      for (j in 0 until i) {
        val previous = bounds.getValue(sorted[j].id)
        if (share(previous,b)) mid[i] = maxOf(mid[i], mid[j] + (size(previous) + size(b))/2 + 3f)
      }
    }
    for (i in sorted.indices.reversed()) {
      val n = sorted[i]
      val b = bounds.getValue(n.id)
      mid[i] = minOf(mid[i], dest + extent - 3f - size(b)/2)
      for (j in i+1 until sorted.size) {
        val other = bounds.getValue(sorted[j].id)
        if (share(b,other)) mid[i] = minOf(mid[i], mid[j] - (size(other) + size(b))/2 - 3f)
      }
      if (mid[i] - size(b)/2 < dest + 2.99f) return null
      val shift = mid[i] - pos(b)
      result[n.id] = if (horizontal) n.copy(x = n.x + shift) else n.copy(y = n.y + shift)
    }
    return result
  }

  private fun start(previous: Node?, next: Node): Node {
    if (next.sensitive || previous?.sensitive == true || next.motion == "instant") return next
    if (previous == null || previous.kind != next.kind || previous.field != next.field) {
      // Never leave an existing region empty for a frame when the replacement
      // has no common anchors. Only the new, authorized pixels are displayed.
      return next.copy(opacity = if (noContinuity) next.opacity * .35f else 0f)
    }
    // Retarget a live anchor from its current coordinates rather than restarting from the old goal.
    if (next.motion == "fade" && previous != next) return next.copy(opacity = 0f)
    if (next.kind == "text") {
      val replaced = previous.text != next.text
      val direction = if (replaced && next.field.isNotBlank() && previous.value != null &&
        next.value != null && previous.unit == next.unit) next.value.compareTo(previous.value) else 0
      return next.copy(x = previous.x, y = previous.y + direction * 8f * previous.opacity,
        size = if (replaced) next.size else previous.size,
        weight = if (replaced) next.weight else previous.weight,
        color = previous.color, opacity = if (replaced) minOf(.35f, previous.opacity) else previous.opacity)
    }
    if (next.kind == "path" && previous.path !== next.path &&
      (previous.path.size != next.path.size || next.path.indices.any { previous.path[it].op != next.path[it].op })) {
      return next.copy(x = previous.x, y = previous.y, opacity = 0f)
    }
    // A change from fill to stroke is a change of paint semantics, not a zero-width stroke.
    if ((previous.strokeWidth > 0f) != (next.strokeWidth > 0f)) return next.copy(opacity = 0f)
    return previous
  }

  private class Track(val a: Node, val b: Node) {
    val morph = a.path != b.path
    val geometry = a.x != b.x || a.y != b.y || a.w != b.w || a.h != b.h || a.r != b.r ||
      a.x2 != b.x2 || a.y2 != b.y2 || a.strokeWidth != b.strokeWidth || a.size != b.size || morph
    val changed = geometry || a.color != b.color || a.opacity != b.opacity
    fun sample(t: Float, horizontal: Float = t): Node {
      if (!changed) return b
      if (t == 0f) return a
      return b.copy(size = mix(a.size, b.size, t), x = mix(a.x, b.x, horizontal), y = mix(a.y, b.y, t), w = mix(a.w, b.w, t), h = mix(a.h, b.h, t),
        r = mix(a.r, b.r, t), x2 = mix(a.x2, b.x2, t), y2 = mix(a.y2, b.y2, t),
        color = argb(a.color, b.color, t), opacity = mix(a.opacity, b.opacity, t),
        strokeWidth = mix(a.strokeWidth, b.strokeWidth, t),
        path = if (!morph) b.path else b.path.mapIndexed { i, cmd ->
          Command(cmd.op, cmd.points.mapIndexed { j, dst -> mix(a.path[i].points[j], dst, t) })
        })
    }
  }

  companion object {
    private data class Anchor(val entity: String, val field: String, val kind: String)

    /** An entity follows its field across a rewrite, even when list indices and render IDs
     * change. Never guess between repeated parts, by content, or by nearest position. */
    private fun anchors(before: List<Node>, after: List<Node>): Map<String, Node> {
      val exact = before.associateBy { it.id }
      val result = mutableMapOf<String, Node>()
      val entities = after.any { it.entity.isNotEmpty() }
      fun unique(nodes: List<Node>): Map<Anchor, Node?> {
        if (!entities) return emptyMap()
        val index = mutableMapOf<Anchor, Node?>()
        for (node in nodes) if (node.entity.isNotEmpty()) {
          val key = Anchor(node.entity, node.field, node.kind)
          index[key] = if (key in index) null else node
        }
        return index
      }
      val source = unique(before)
      val destination = unique(after)
      for (node in after) {
        val prior = exact[node.id]
        if (prior != null && prior.entity == node.entity && prior.kind == node.kind && prior.field == node.field) {
          result[node.id] = prior
        } else if (node.entity.isNotEmpty()) {
          val key = Anchor(node.entity, node.field, node.kind)
          if (destination[key] != null) source[key]?.let { result[node.id] = it.copy(id = node.id) }
        }
      }
      return result
    }

    fun matches(before: List<Node>, after: List<Node>): Int {
      val index = anchors(before, after)
      return after.count { !it.sensitive && it.motion != "instant" && index[it.id]?.sensitive == false }
    }

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun argb(a: Int, b: Int, t: Float): Int {
      if (a == b) return a
      fun channel(shift: Int) = (mix((a ushr shift and 255).toFloat(), (b ushr shift and 255).toFloat(), t) + .5f).toInt() shl shift
      return channel(24) or channel(16) or channel(8) or channel(0)
    }
  }
}
