package org.agentos.agent.bridge.regions

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RegionSceneTest {
  private val card = """{"id":"paper","kind":"rect","w":300,"h":146,"r":24,"color":"#ffffff"}"""
  private val hit = """{"id":"tap","label":"Open","x":12,"y":6,"w":112,"h":52}"""
  private val title = """{"id":"reading","kind":"text","text":"125","x":20,"y":40,"size":18,"color":"#010203"}"""
  private fun scene(nodes: String, hits: String = "", state: String = "{}", height: Int = 160): RegionScene =
    RegionScene.parse(JSONObject("""{"height":$height,"nodes":[$nodes],"hits":[$hits],"state":$state}"""), 320f)

  private fun transition(a: String, b: String) = RegionMotion(RegionFrame.of(scene(a)), scene(b))
  private fun quantity(value: Int, unit: String = "km", field: String = "left") =
    """{"id":"reading","kind":"text","x":20,"y":40,"text":"$value","field":"$field","value":$value,"unit":"$unit"}"""

  private fun reject(block: () -> Unit) {
    try { block(); fail("expected refusal") } catch (_: IllegalArgumentException) { }
  }

  @Test fun normalizesVisibleOutputWithoutLeakingStateOrPointerMetadata() {
    val original = scene("$card,$title", hit, """{"secret":"private"}""")
    val revised = scene("$card,$title", hit.replace("Open", "Change"), """{"revision":9}""")
    assertEquals(original.signature, revised.signature)
    assertEquals(64, original.signature.length)
    assertEquals(0L, RegionMotion(RegionFrame.of(original), revised).durationMs)
    assertNotEquals(original.signature, scene("$title,$card").signature)
    assertNotEquals(original.signature, scene("$card,$title", height = 161).signature)
    assertNotEquals(original.signature, scene("$card,$title".replace("125", "126")).signature)
    assertEquals("private", original.state.getString("secret"))
    assertEquals(0xff010203.toInt(), original.nodes.last().color)
    assertEquals(0x80112233.toInt(), scene(title.replace("#010203", "#80112233")).nodes.first().color)
  }

  @Test fun pointerBoundariesAreHalfOpenAndOptIntoTheTopmostHit() {
    val overlay = hit.replace("tap", "overlay").replace("112", "56")
    val s = scene(title, "$hit,$overlay")
    assertEquals("overlay", s.hitAt(12f, 6f)?.id)
    assertEquals("tap", s.hitAt(68f, 6f)?.id)
    assertNull(s.hitAt(124f, 6f))
    assertNull(s.hitAt(13f, 58f))
    assertNull(s.hitAt(0f, 0f))
    reject { scene(title, "$hit,$hit") }
    reject { scene(title, hit.replace("112", "500")) }
    reject { scene(title, hit.replace("Open", "   ")) }
  }

  @Test fun rejectsBadGeometryDuplicatesUnknownOperationsAndOversizedPayloads() {
    reject { scene("") }
    reject { scene(title.replace("125", "  ")) }
    reject { scene(card.replace("#ffffff", "#00ffffff")) }
    reject { scene(card.replace("{", """{"x":-600,""")) }
    reject { scene("""{"id":"g","kind":"circle","x":10,"y":-100,"r":32}""") }
    reject { scene("$title,$title") }
    reject { scene(card, height = 0) }
    reject { scene(card, height = 1025) }
    reject { scene(title.replace("#010203", "content://local")) }
    reject { scene(title.replace("125", "x".repeat(513))) }
    reject { scene(title.replace("18", "0")) }
    reject { scene(title.replace("reading", "   ")) }
    reject { scene("""{"id":"external","kind":"open","url":"file:///dev/null"}""") }
    reject { scene(card.replace("300", "-1")) }
    reject { scene(card.replace("300", "1e50")) }
    reject { scene(card, state = """{"a":"${"a".repeat(16384)}"}""") }
    reject { scene((0..256).joinToString(",") { card.replace("paper","n$it") }) }
    reject { RegionScene.parse(JSONObject(), Float.NaN) }
  }

  @Test fun valuesAreCopiedAndOnlyBoundedRectsExposed() {
    val raw = JSONObject("""{"height":100,"nodes":[$title],"state":{"n":1}}""")
    val frozen = RegionScene.parse(raw, 300f)
    raw.getJSONObject("state").put("n", 7)
    raw.getJSONArray("nodes").getJSONObject(0).put("text", "tampered")
    assertEquals(1, frozen.state.getInt("n"))
    assertEquals("125", frozen.nodes.first().text)
    val nested = JSONObject()
    var part = nested
    repeat(16) { val child = JSONObject(); part.put("d", child); part = child }
    raw.put("state", nested)
    reject { RegionScene.parse(raw, 300f) }
    raw.put("state", JSONArray())
    reject { RegionScene.parse(raw, 300f) }
  }

  @Test fun quantityMovesWithItsOwnSemanticsAndNeverTypesetsAnInventedNumber() {
    val more = transition(quantity(15), quantity(25))
    assertEquals(48f, more.sample(0f).nodes.single().y, .01f)
    assertEquals("25", more.sample(0f).nodes.single().text)
    assertEquals("25", more.sample(.4f).nodes.single().text)
    assertEquals(40f, more.sample(1f).nodes.single().y, .01f)
    assertEquals(32f, transition(quantity(25), quantity(15)).sample(0f).nodes.single().y, .01f)
    for (n in listOf(transition(title, title.replace("125", "126")),
      transition(quantity(12), quantity(24, "mi")),
      transition(quantity(12), quantity(24, field = "another")))) {
      assertEquals(40f, n.sample(0f).nodes.single().y, .01f)
    }
  }

  @Test fun inFlightSizeAndColorChangesRetargetWithoutTouchingStableSiblings() {
    val small = card.replace("300", "100").replace("ffffff", "000000")
    val a = scene("$card,$title")
    val b = scene("$small,$title", height = 208)
    val first = RegionMotion(RegionFrame.of(a), b)
    val mid = first.sample(.5f)
    assertEquals(200f, mid.nodes.first().w, .01f)
    assertEquals(184f, mid.height, .01f)
    assertEquals(0xff808080.toInt(), mid.nodes.first().color)
    assertSame(b.nodes.last(), mid.nodes.last())
    val reverse = RegionMotion(mid, a)
    assertEquals(mid, reverse.sample(0f))
    assertEquals(RegionFrame.of(a), reverse.sample(1f))
  }

  @Test fun privateFieldsAreRemovedAtOnceAndNormalRollbackShrinksAtTheSameOrigin() {
    val secret = title.replace("{", """{"sensitive":true,""")
    val source = RegionFrame.of(scene("$card,$secret"))
    val exit = RegionMotion(source, null)
    assertEquals(80f, exit.sample(.5f).height, .01f)
    assertEquals("paper", exit.sample(.5f).nodes.single().id)
    assertEquals(0f, exit.sample(.5f).nodes.single().x, .01f)
    assertEquals(RegionFrame.of(null), exit.sample(1f))
    assertEquals(0L, RegionMotion(RegionFrame.of(scene(secret)), null).durationMs)
    val direct = transition(secret, title.replace("125", "9"))
    assertEquals(0L, direct.durationMs)
    assertEquals("9", direct.sample(0f).nodes.single().text)
  }

  @Test fun reducedMotionOrExplicitlyInstantSkipsAnimation() {
    val newScene = scene(title)
    val direct = RegionMotion(RegionFrame.of(null), newScene, reduced = true)
    assertEquals(RegionFrame.of(newScene), direct.sample(0f))
    assertEquals(0L, direct.durationMs)
    val noMotion = title.replace("{", """{"motion":"instant",""").replace("125","23")
    assertEquals(0L, transition(title, noMotion).durationMs)
  }

  @Test fun lineAndCircleTweenInLocalCoordinates() {
    val line = """{"id":"l","kind":"line","x":10,"y":11,"x2":111,"y2":110}"""
    val circle = """{"id":"c","kind":"circle","x":110,"y":120,"r":10}"""
    val tween = transition("$line,$circle", line.replace("111", "151") + "," + circle.replace(":10}", ":30}"))
    val mid = tween.sample(.5f).nodes
    assertEquals(131f, mid.first().x2, .01f)
    assertEquals(20f, mid.last().r, .01f)
  }

  @Test fun pathsAreBoundedNormalizeRelativeCoordinatesAndMorphOnlyCompatibleContours() {
    fun path(d: String) = """{"kind":"path","id":"curve","d":"$d","strokeWidth":2}"""
    val a = path("m10 10 h20 v30 l-10 -5 z")
    val b = path("M10,10 L30,10 30,40 20,35 Z")
    assertEquals(scene(a).signature, scene(b).signature)
    val from = path("M0 5 C20 30 40 70 80 40")
    val to = path("M0 5 C20 30 40 20 80 40")
    assertEquals(45f, transition(from, to).sample(.5f).nodes.first().path[1].points[3], .01f)
    assertEquals(0f, transition(from, b).sample(0f).nodes.first().opacity, .01f)
    for (input in listOf("", "Q5 5", "M0 0", "M1 2 L10", "M0 0 z 5", "M0 0+1e99 1",
      "M0 0 " + "l0 0 ".repeat(300), "M8192 0 l1 0", "M1 2 H1; V20")) reject { scene(path(input)) }
  }

  @Test fun alignmentSwitchUsesTheRealCentreOfTheMeasuredStringAtBothEnds() {
    val a = scene("""{"id":"k","kind":"text","x":21,"y":30,"align":"left","text":"iiW"}""")
    val b = scene("""{"id":"k","kind":"text","x":200,"y":50,"align":"right","text":"iiW"}""")
    val m = RegionMotion(RegionFrame.of(a), b) { RegionMotion.Glyph(38f,12f,4f) }
    fun centre(n: RegionScene.Node) = n.x + when (n.align) {
      "left" -> 19f
      "right" -> -19f
      else -> 0f
    }
    assertEquals(40f, centre(m.sample(0f).nodes.single()), .01f)
    assertEquals(110.5f, centre(m.sample(.5f).nodes.single()), .01f)
    assertEquals(181f, centre(m.sample(1f).nodes.single()), .01f)
  }

  private fun arrangement(rows: Boolean, swap: Boolean): RegionScene {
    val nodes = JSONArray()
    fun group(key: String, pos: Int) {
      val x = if (rows) 10 else 10 + pos * 156
      val y = if (rows) 10 + 68 * pos else 10
      val w = if (rows) 300 else 144
      val h = if (rows) 60 else 80
      nodes.put(JSONObject().put("id",key).put("kind","rect").put("x",x).put("y",y).put("w",w).put("h",h))
      fun text(suffix: String, dx: Int, dy: Int, size: Int, align: String = "left") {
        nodes.put(JSONObject().put("id",key+suffix).put("kind","text").put("text",suffix).put("x",x+dx)
          .put("y",y+dy).put("size",size).put("align",align))
      }
      text("A", 14, if (rows) 36 else 25, 16)
      text("B", w-14, if (rows) 36 else 25, 12, "right")
      text("C", if (rows) w-62 else 14, if (rows) 36 else 66, if (rows) 24 else 28, if (rows) "right" else "left")
      text("D", if (rows) w-48 else w-14, if (rows) 36 else 66, 12, "right")
      if (rows && pos == 0) text("E", 40, 36, 12)
    }
    group("east", if (swap) 1 else 0)
    group("west", if (swap) 0 else 1)
    return RegionScene.parse(JSONObject().put("height",if (rows) 150 else 100).put("nodes",nodes),320f)
  }

  private fun assertSeparated(a: RegionScene, b: RegionScene) {
    val motion = RegionMotion(RegionFrame.of(a), b) { RegionMotion.Glyph(it.size * .7f, it.size * .8f, it.size * .2f) }
    assertTrue(motion.exchanging)
    assertEquals(RegionFrame.of(b), motion.sample(1f))
    for (i in 0..100) {
      val frame = motion.sample(i/100f)
      val (first, second) = frame.nodes.filter { it.kind == "rect" }
      assertTrue("collision at step $i", first.x + first.w <= second.x || first.y + first.h <= second.y ||
        second.x + second.w <= first.x || second.y + second.h <= first.y)
      for (rect in listOf(first,second)) {
        assertTrue(rect.x >= 0f && rect.y >= 0f && rect.x + rect.w <= 320f && rect.y + rect.h <= frame.height)
        val ink = frame.nodes.filter { it.kind == "text" && it.id.startsWith(rect.id) && it.opacity > 0f }
        for (n in ink) {
          val width = n.size * .7f
          val left = n.x - when (n.align) { "right" -> width; "center" -> width/2; else -> 0f }
          assertTrue("label outside at step $i", left >= rect.x && left + width <= rect.x + rect.w)
          assertTrue(n.y > rect.y && n.y < rect.y + rect.h)
        }
      }
      val badge = frame.nodes.firstOrNull { it.id == "westE" }
      if (badge != null && a.nodes.none { it.id == badge.id } && i < 72) assertEquals(0f, badge.opacity, 0f)
    }
  }

  @Test fun siblingGroupsChangeFromColumnsToRowsAndBackWithoutCrossing() {
    val columns = arrangement(rows = false, swap = false)
    val rows = arrangement(rows = true, swap = true)
    assertSeparated(columns, rows)
    assertSeparated(rows, columns)
  }

  @Test fun changingTheOrderOfRowsPreservesEachChildAndDefersNewContent() {
    val one = arrangement(rows = true, swap = false)
    val two = arrangement(rows = true, swap = true)
    assertSeparated(one, two)
    assertSeparated(two, one)
    assertFalse(RegionMotion(RegionFrame.of(one), two, reduced = true).exchanging)
    assertEquals(0L, RegionMotion(RegionFrame.of(one), two, reduced = true).durationMs)
  }

  @Test fun independentParallelMovesKeepTheDirectTrajectory() {
    val a = scene("""{"id":"left","kind":"rect","x":8,"w":76,"h":80},{"id":"right","kind":"rect","x":120,"w":76,"h":80}""")
    val b = scene("""{"id":"left","kind":"rect","x":24,"w":76,"h":80},{"id":"right","kind":"rect","x":150,"w":76,"h":80}""")
    val m = RegionMotion(RegionFrame.of(a), b)
    assertFalse(m.exchanging)
    assertEquals(16f, m.sample(.5f).nodes.first().x, 0f)
  }

  @Test fun crowdedIntersectionsRevealAtDestinationWithoutMovingUnrelatedViews() {
    val a = arrangement(rows = true, swap = false)
    val b = arrangement(rows = true, swap = true)
    val m = RegionMotion(RegionFrame.of(a), b) { RegionMotion.Glyph(75f,12f,4f) }
    assertTrue(m.durationMs in 1L..180L)
    val start = m.sample(0f)
    val middle = m.sample(.5f)
    assertTrue(start.nodes.any { it.opacity in .01f..0.9f })
    assertTrue(start.nodes.zip(middle.nodes).any { (s,t) -> s.opacity < t.opacity })
    for ((s,t) in middle.nodes.zip(b.nodes)) {
      assertEquals(t.x, s.x, 0f)
      assertEquals(t.y, s.y, 0f)
    }
    assertEquals(RegionFrame.of(b), m.sample(1f))
    assertEquals(0L, RegionMotion(RegionFrame.of(a), b, reduced = true).durationMs)
  }

  private fun action(name: String, gesture: String) =
    """{"id":"$name","label":"$name","gesture":"$gesture","x":12,"y":6,"w":112,"h":52}"""

  @Test fun gesturesHaveDistinctProbeIdsAndCannotReachThroughTopmostControl() {
    val controls = listOf(hit, action("menu","longPress"), action("next","swipeLeft")).joinToString(",")
    val group = scene(title, controls)
    assertEquals(scene(title, hit).signature, group.signature)
    val button = group.buttonAt(13f, 10f)!!
    assertEquals("tap", button.primary.id)
    assertEquals(setOf("tap","menu","next"), button.actions.map { it.id }.toSet())
    assertSame(button, group.buttonAt(112f, 48f))
    val sheet = scene(title, "$controls," + hit.replace("tap","dismiss").replace("112","90"))
    assertEquals("dismiss", sheet.buttonAt(48f, 34f)!!.actions.single().id)
    assertEquals(3, sheet.buttonAt(112f, 40f)!!.actions.size)
    assertNull(sheet.buttonAt(128f, 34f))
    reject { scene(title, action("overwrite", "shell")) }
    reject { scene(title, "$hit," + action("tap", "swipeRight")) }
  }

  @Test fun aDragStartsOnlyInsideAnExplicitDedicatedZoneAwayFromSystemGestures() {
    val drag = action("scrub","drag")
    val raw = scene(title, drag)
    val area = raw.hits.single()
    fun begin(point: Float, allowed: Boolean = true) = RegionDrag.begin(area, point, 15f, allowed) { _,_,_,_ -> }
    assertNull(begin(11f))
    assertNull(begin(124f))
    assertNull(begin(Float.NaN))
    assertNull(begin(17f, allowed = false))
    assertNotNull(begin(12f))
    assertNull(RegionDrag.begin(scene(title, hit).hits.single(), 20f, 20f, true) { _,_,_,_ -> })
    reject { scene(title, "$drag,$hit") }
    reject { scene(title, "$drag," + action("second","drag")) }
    assertEquals(scene(title, hit).signature, raw.signature)
    val overlay = scene(title, "$drag," + hit.replace("112", "56"))
    assertEquals("tap", overlay.buttonAt(15f,17f)?.primary?.gesture)
    assertEquals("drag", overlay.buttonAt(82f,17f)?.primary?.gesture)
    // A normal click or swipe release is never dispatched for this gesture.
    val button = raw.buttons.single()
    assertNull(RegionGesture(button, 5f, 32f, true).release(0f, 0f, true, button))
    assertNull(RegionGesture(button, 5f, 32f, true).release(80f, 0f, false, button))
  }

  @Test fun dragCoordinatesStayLocalAndBothCancelAndReleaseAreTerminal() {
    val area = scene(title, action("scrub","drag")).hits.single()
    val received = mutableListOf<Triple<Float, Float, Boolean>>()
    val stroke = RegionDrag.begin(area, 12f, 6f, true) { id,x,y,ended ->
      assertEquals("scrub", id)
      received.add(Triple(x, y, ended))
    }!!
    stroke.sample(12f, 6f)
    stroke.sample(68f, 32f)
    stroke.sample(68f, 32f)
    stroke.sample(68f, Float.POSITIVE_INFINITY)
    stroke.sample(280f, -4f)
    stroke.sample(-12f, 88f)
    stroke.end()
    stroke.end()
    stroke.sample(98f, 28f)
    assertEquals(listOf(
      Triple(0f, 0f, false), Triple(.5f, .5f, false), Triple(1f, 0f, false),
      Triple(0f, 1f, false), Triple(0f, 1f, true),
    ), received)
  }

  @Test fun previewProjectionBorrowsOnlyTemporaryPaintAndLeavesTheCommittedFrameIntact() {
    val base = scene(title, action("scrub","drag"), """{"count":2}""")
    val sample = scene(card, hit, """{"count":999}""", 210)
    val committed = RegionFrame.of(base)
    val original = base.signature
    val preview = committed.preview(sample)
    assertEquals(committed.height, preview.height, 0f)
    assertSame(sample.nodes, preview.nodes)
    assertSame(base.nodes, committed.nodes)
    assertEquals(original, base.signature)
    assertEquals(2, base.state.getInt("count"))
    assertEquals("scrub", base.hitAt(35f, 17f)?.id)
    assertEquals(committed, RegionMotion(committed, base).sample(0f))
  }

  @Test fun holdAndDragNeverFallThroughToTapOrDispatchTwoActions() {
    val buttons = scene(title, RegionGesture.names.joinToString(",") { action(it, it) }).buttons.single()
    fun begin(edge: Boolean = false) = RegionGesture(buttons, 5f, 32f, !edge)
    fun drag(x: Float, y: Float) = begin().release(x, y, false, buttons)?.id
    assertEquals("tap", drag(2f, -2f))
    assertEquals("longPress", begin().release(0f, 1f, true, buttons)?.id)
    assertNull(begin().release(1f, 0f, true, null))
    assertEquals("swipeLeft", drag(-65f, -2f))
    assertEquals("swipeRight", drag(50f, -4f))
    assertEquals("swipeUp", drag(6f, -32f))
    assertEquals("swipeDown", drag(-1f, 42f))
    assertNull(drag(30f, -2f))
    assertNull(drag(35f, -33f))
    assertNull(begin(edge = true).release(50f, 1f, false, buttons))
    assertNull(begin().apply { move(-48f, 1f) }.release(1f, 0f, true, buttons))
    assertNull(begin().apply { move(15f, 1f) }.release(0f, 0f, false, buttons))
    assertNull(begin().apply { move(-42f, 1f) }.release(35f, 1f, false, buttons))
    // Legacy taps do not gain a new action. A swipe on a tap-only control must do nothing.
    val legacy = scene(title, hit).buttons.single()
    assertNull(begin().release(38f, 1f, false, legacy))
    assertEquals("swipeRight", begin().release(38f, 1f, false, null)?.id)
    assertEquals("tap", RegionGesture(legacy, 5f, 32f, true).release(0f, 0f, true, legacy)?.id)
    assertNull(RegionGesture(legacy, 5f, 32f, true).release(-60f, 0f, false, legacy))
  }

  private fun point(id: String, entity: String, x: Int, field: String = "position") =
    """{"id":"$id","kind":"circle","x":$x,"y":20,"r":10,"entity":"$entity","field":"$field"}"""

  @Test fun rowIndexChangesMatchTheirStableEntityAndFieldIncludingOnReverse() {
    val source = scene(point("index0", "east", 30) + "," + point("index1", "west", 220))
    val target = scene(point("index0", "west", 90) + "," + point("index1", "east", 170))
    assertEquals(2, RegionMotion.matches(source.nodes, target.nodes))
    val motion = RegionMotion(RegionFrame.of(source), target)
    val start = motion.sample(0f).nodes
    assertEquals(listOf(220f, 30f), start.map { it.x })
    assertEquals(listOf("index0", "index1"), start.map { it.id })
    val mid = motion.sample(.4f)
    val reverse = RegionMotion(mid, source)
    assertEquals(mid.nodes.associate { it.entity to it.x }, reverse.sample(0f).nodes.associate { it.entity to it.x })
    assertEquals(RegionFrame.of(source), reverse.sample(1f))
    assertEquals(RegionFrame.of(target), motion.sample(1f))
  }

  @Test fun unrelatedAmbiguousPrivateAndInstantNodesCannotBorrowAnAnchor() {
    val first = point("a","trip",30)
    val placed = point("b","trip",90)
    fun matched(a: String, b: String) = RegionMotion.matches(scene(a).nodes, scene(b).nodes)
    assertEquals(1, matched(first, placed))
    assertEquals(0, matched(first, point("a","other",90)))
    assertEquals(0, matched(first, point("b","trip",90,"other")))
    assertEquals(0, matched(first, placed.replace("circle", "rect").replace("\"r\":10", "\"w\":24,\"h\":60")))
    assertEquals(0, matched(first, placed + "," + point("c","trip",60)))
    assertEquals(0, matched(first + "," + point("c","trip",60), placed))
    assertEquals(0, matched(first.replace("{","{\"sensitive\":true,"), placed))
    assertEquals(0, matched(first, placed.replace("{","{\"motion\":\"instant\",")))
    assertEquals(90f, transition(first, point("a","other",90)).sample(0f).nodes.single().x, .01f)
    reject { scene(point("a","invalid id",30)) }
    reject { scene(point("a","x".repeat(97),30)) }
  }

  @Test fun bareTextSwapRevealsInPlaceWhileIndependentNeighbourStillMoves() {
    fun label(id: String, x: Int, y: Int) =
      """{"id":"$id","kind":"text","text":"$id","x":$x,"y":$y,"size":14}"""
    val source = listOf(label("a",16,30),label("b",16,90),label("c",220,30)).joinToString(",")
    val target = listOf(label("a",16,90),label("b",16,30),label("c",220,70)).joinToString(",")
    val motion = transition(source, target)
    for (i in 0..100) {
      val (a,b,c) = motion.sample(i / 100f).nodes
      assertEquals(90f, a.y, 0f)
      assertEquals(30f, b.y, 0f)
      assertEquals(30f + i * .4f, c.y, .01f)
      assertEquals(1f, c.opacity, 0f)
    }
    assertTrue(motion.sample(.5f).nodes.first().opacity < 1f)
  }

  @Test fun diagonalMotionDoesNotConfuseParallelLabelTracksWithCrossings() {
    fun label(id: String, x: Int, y: Int) =
      """{"id":"$id","kind":"text","text":"$id","x":$x,"y":$y,"size":14}"""
    val before = label("a",16,30) + "," + label("b",66,30)
    val after = label("a",100,115) + "," + label("b",150,115)
    val mid = transition(before, after).sample(.5f)
    assertEquals(listOf(58f,108f), mid.nodes.map { it.x })
    assertTrue(mid.nodes.all { it.opacity == 1f })
  }

  @Test fun parkedLabelsRemainObstaclesToOtherTrajectories() {
    fun label(id: String, x: Int, y: Int) =
      """{"id":"$id","kind":"text","text":"$id","x":$x,"y":$y,"size":14}"""
    val before = listOf(label("a",60,20), label("b",60,130), label("c",0,20)).joinToString(",")
    val after = listOf(label("a",60,130), label("b",60,20), label("c",120,20)).joinToString(",")
    // A and B swap. C would safely pass between them, until B is parked at (60,20).
    val mid = transition(before, after).sample(.5f)
    assertEquals(120f, mid.nodes.last().x, 0f)
    assertTrue(mid.nodes.all { it.opacity < 1f })
  }

  @Test fun displayListReuseRequiresIdenticalInkAndOnlyAnExactTranslation() {
    fun node(json: String) = scene(json).nodes.single()
    val box = node(card)
    val dot = node(point("part","item",90))
    val line = node("""{"id":"l","kind":"line","x":10,"y":11,"x2":111,"y2":110}""")
    val path = node("""{"id":"p","kind":"path","d":"M10 12 L30 42"}""")
    val label = node(title)
    for (n in listOf(box,dot,line,path,label)) {
      assertTrue(n.canTranslateTo(n.copy()))
      assertFalse(n.canTranslateTo(n.copy(color = 0)))
      assertFalse(n.canTranslateTo(n.copy(opacity = .3f)))
      assertFalse(n.canTranslateTo(n.copy(id = "other")))
      assertFalse(n.canTranslateTo(n.copy(sensitive = true)))
      assertFalse(n.copy(sensitive = true).canTranslateTo(n))
    }
    assertTrue(box.canTranslateTo(box.copy(x = 12f, y = 4f)))
    assertFalse(box.canTranslateTo(box.copy(w = 112f)))
    assertFalse(dot.canTranslateTo(dot.copy(r = 4f)))
    assertFalse(line.canTranslateTo(line.copy(x = 15f)))
    assertTrue(line.canTranslateTo(line.copy(x = 15f, x2 = 116f)))
    assertTrue(path.canTranslateTo(path.copy(y = 19f)))
    assertFalse(path.canTranslateTo(path.copy(path = path.path.reversed())))
    assertFalse(label.canTranslateTo(label.copy(x = 178f)))
    assertTrue(label.canTranslateTo(label.copy(y = 100f)))
    assertTrue(label.copy(w = 88f).canTranslateTo(label.copy(x = 176f, w = 88f)))
    assertFalse(label.canTranslateTo(label.copy(text = "changed")))
    assertFalse(label.canTranslateTo(label.copy(size = 19f)))
    assertFalse(label.canTranslateTo(label.copy(weight = 500)))
  }
}
