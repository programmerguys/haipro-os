package org.agentos.agent.home.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.core.graphics.ColorUtils
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.agentos.agent.home.island.TakuLiveTaskFace.Sign
import org.agentos.island.DotMatrixLoader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A task as its card shows it, with the times at which something began. SystemUI asks for a new surface whenever the card
 * changes its size, so the motion belongs here and not to a view: the next view goes on where the last one was.
 * Main thread.
 */
internal class TakuLiveTaskCard(val id: String) {
  lateinit var face: TakuLiveTaskFace
    private set
  var before: TakuLiveTaskFace? = null
    private set
  var changedAt = 0L
    private set

  /** What the dots drew before, and when they began to draw something else. */
  var signBefore: Sign? = null
    private set
  var signAt = 0L
    private set

  /** When the worker took the task, which the mark answers with a pulse. */
  var acceptedAt = 0L
    private set
  var openedAt = 0L
    private set
  /** When it began to turn into the capsule. Zero while it stays. */
  var closingAt = 0L
    private set
  private var lastSeen = 0L
  private var accepted = false

  val views = mutableSetOf<View>()

  fun show(next: TakuLiveTaskFace, taken: Boolean, now: Long) {
    if (::face.isInitialized) {
      if (next != face) {
        before = face
        changedAt = now
      }
      if (next.sign != face.sign) {
        signBefore = face.sign
        signAt = now
      }
    }
    if (taken && !accepted) acceptedAt = now
    accepted = taken
    face = next
    views.forEach { it.invalidate(); it.contentDescription = "${next.title}, ${next.line}" }
  }

  /** A surface is there. A new one within moments belongs to the same opening. */
  fun appeared(now: Long) {
    if (now - lastSeen > SAME_OPENING_MS || closingAt != 0L) {
      openedAt = now
      // It opens for what has just happened, so that is not over before anybody can see it.
      if (now - signAt < NEWS_MS) signAt = now + SHOWN_MS
      if (now - acceptedAt < NEWS_MS) acceptedAt = now + SHOWN_MS
    }
    closingAt = 0
    lastSeen = now
  }

  fun close(now: Long) {
    closingAt = now
    views.forEach { it.invalidate() }
  }

  fun disappeared(now: Long) { lastSeen = now }

  private companion object {
    const val SAME_OPENING_MS = 400L
    const val NEWS_MS = 2_000L
    const val SHOWN_MS = 340L
  }
}

/** Draws a [TakuLiveTaskCard]: a pure function of the card and the clock. */
internal class TakuLiveTaskCardView(context: Context, display: Display, private val card: TakuLiveTaskCard,
  private val open: () -> Unit, private val close: () -> Unit) : View(context) {
  private val density = resources.displayMetrics.density
  private fun dp(value: Float) = value * density
  private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

  /** The camera, which is a hole in the card. Its path: the rectangle around it is larger than the hole. */
  private val hole = RectF().also { hole -> display.cutout?.let { it.cutoutPath?.computeBounds(hole, true) ?: hole.set(it.boundingRectTop) } }
  private val camera = (hole.bottom - dp(TOP_DP)).coerceIn(0f, dp(36f))

  private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
  private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(dp(13f), BlurMaskFilter.Blur.NORMAL) }
  private val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Faces.medium(context); letterSpacing = -.01f }
  private val place = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Faces.regular(context); textSize = sp(13f) }
  private val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Faces.regular(context); textSize = sp(14f) }
  private val marks = HashMap<Worker, Drawable>()
  private val pose = DotMatrixLoader.Pose()
  private val moving get() = ValueAnimator.areAnimatorsEnabled()
  private var pressed = 0L
  private var released = 0L

  private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
    override fun onFling(first: MotionEvent?, last: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
      if (first == null || first.y - last.y < dp(16f) || -velocityY < kotlin.math.abs(velocityX)) return false
      close()
      return true
    }
    override fun onDown(event: MotionEvent): Boolean { pressed = now(); released = 0; invalidate(); return true }
    override fun onSingleTapUp(event: MotionEvent): Boolean { performClick(); return true }
    override fun onLongPress(event: MotionEvent) { performClick() }
  })

  init {
    isClickable = true
    isFocusable = true
    contentDescription = "${card.face.title}, ${card.face.line}"
    setOnClickListener { open() }
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    gestures.onTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) { released = now(); invalidate() }
    return true
  }

  override fun onAttachedToWindow() { super.onAttachedToWindow(); card.views += this }
  override fun onDetachedFromWindow() { card.views -= this; super.onDetachedFromWindow() }

  override fun onPopulateAccessibilityEvent(event: AccessibilityEvent) {
    super.onPopulateAccessibilityEvent(event)
    event.text += contentDescription
  }

  private fun now() = SystemClock.uptimeMillis()

  /** From 0 to 1 the way a spring goes, [response] being its period in seconds. */
  private fun spring(millis: Long, response: Float, damping: Float = .78f): Float {
    if (!moving) return if (millis >= 0) 1f else 0f
    if (millis <= 0) return 0f
    val t = millis / 1000.0
    val natural = 2 * PI / response
    val damped = natural * sqrt(1.0 - damping * damping)
    return (1 - exp(-damping * natural * t) * (cos(damped * t) + damping * natural / damped * sin(damped * t))).toFloat()
  }

  private fun fade(millis: Long, over: Long): Float =
    if (!moving) (if (millis >= 0) 1f else 0f) else (millis.toFloat() / over).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

  /** The capsule that SystemUI shows next, as it lies under this card ([IslandCapsuleView]: 32 dp high, 8 dp from the camera). */
  private fun capsule(w: Float): RectF {
    val known = hole.width() > 0 && kotlin.math.abs(hole.centerX() - resources.displayMetrics.widthPixels / 2f) < dp(40f)
    val x = if (known) w / 2 + hole.centerX() - resources.displayMetrics.widthPixels / 2f else w / 2
    val y = if (known) hole.centerY() - dp(TOP_DP) else dp(18f)
    val arm = (if (known) hole.width() / 2 else dp(12f)) + dp(40f)
    return RectF(x - arm, y - dp(16f), x + arm, y + dp(16f))
  }

  override fun onDraw(canvas: Canvas) {
    val now = now()
    val face = card.face
    val opened = now - card.openedAt
    val changed = now - card.changedAt
    val w = width.toFloat()
    val h = height.toFloat()
    val turned = now - card.signAt
    val success = if (face.sign == Sign.DONE) turned else -1

    // Closing, the plate draws in around the camera, the mark becomes the capsule's left end and the dots its right end.
    val closing = if (card.closingAt == 0L) -1 else now - card.closingAt
    val shut = if (closing < 0) 0f else spring(closing, .34f, .84f)
    val going = if (closing < 0) 0f else fade(closing, 110)
    val end = capsule(w)
    fun to(from: Float, to: Float) = from + (to - from) * shut
    surface(canvas, RectF(to(0f, end.left), to(0f, end.top), to(w, end.right), to(h, end.bottom)), to(dp(CORNER), dp(16f)), shut, success, now)

    val middle = h / 2
    tile(canvas, face, to(dp(MARGIN + TILE / 2), end.left + dp(16f)), to(middle, end.centerY()), shut, going, opened, now)

    if (going < 1) {
      val text = layouts(face, w)
      canvas.save()
      canvas.clipRect(to(0f, end.left), to(0f, end.top), to(w, end.right), to(h, end.bottom))
      val last = card.before?.takeIf { card.changedAt > card.openedAt }
      val before = last?.takeIf { moving && changed < LEAVE_MS }
      val leaving = fade(changed, LEAVE_MS)
      if (before != null) words(canvas, layouts(before, w), before, face, middle, 1 - leaving, -dp(6f) * leaving, -dp(6f) * leaving, only = true, stays = 1 - going)
      val entering = if (last == null) LONG_AGO else changed - LEAVE_MS / 2
      words(canvas, text, face, last, middle, fade(entering, 200), dp(6f) * (1 - spring(entering, .42f)), dp(6f) * (1 - spring(entering - 40, .42f)), only = false,
        opening = opened, stays = 1 - going)
      canvas.restore()
    }

    // The capsule has the dots too, in white. What became of the task it says in a word.
    val kept = if (face.sign == Sign.WORKING && face.worker != Worker.SCREEN) 1f else 1 - going
    sign(canvas, face, to(w - dp(MARGIN + 22f), end.right - dp(16f)), to(middle, end.centerY()), to(1f, 6f / 7.4f), shut, kept, turned, opened, now)

    if (moving && (face.sign == Sign.WORKING || face.sign == Sign.ASKS || opened < OPENING_MS || changed < CHANGING_MS || turned < CHANGING_MS || closing in 0..CHANGING_MS ||
        now - card.acceptedAt < PULSE_MS || pressed != 0L)) postInvalidateOnAnimation()
  }

  /** Obsidian: a near-black plate whose upper edge catches the light. */
  private fun surface(canvas: Canvas, plate: RectF, corner: Float, shut: Float, success: Long, now: Long) {
    fill.color = ColorUtils.blendARGB(SURFACE, Color.BLACK, shut.coerceIn(0f, 1f))
    canvas.drawRoundRect(plate, corner, corner, fill)
    if (pressed != 0L) {
      val press = if (released == 0L) fade(now - pressed, 90) else 1 - fade(now - released, 260)
      if (released != 0L && press <= 0f) pressed = 0L
      fill.color = ColorUtils.setAlphaComponent(Color.WHITE, (press * 12).toInt())
      canvas.drawRoundRect(plate, corner, corner, fill)
    }
    if (shut >= 1) return
    line.strokeWidth = dp(1f)
    val half = line.strokeWidth / 2
    val edge = RectF(plate).apply { inset(half, half) }
    line.color = ColorUtils.setAlphaComponent(Color.WHITE, (255 * (1 - shut)).toInt())
    line.shader = LinearGradient(0f, plate.top, 0f, plate.bottom, 0x2EFFFFFF, 0x0DFFFFFF, Shader.TileMode.CLAMP)
    canvas.drawRoundRect(edge, corner - half, corner - half, line)
    line.shader = null
    if (success >= 0) {
      val light = fade(success - 120, 260) * (1 - .72f * fade(success - 700, 1100)) * (1 - shut)
      line.color = ColorUtils.setAlphaComponent(GREEN, (light * 120).toInt())
      canvas.drawRoundRect(edge, corner - half, corner - half, line)
    }
  }

  /** The worker's mark, set into the plate. It comes from where SystemUI showed it while the card was opening. */
  private fun tile(canvas: Canvas, face: TakuLiveTaskFace, x: Float, y: Float, shut: Float, going: Float, opened: Long, now: Long) {
    val size = dp(TILE)
    val come = spring(opened, .42f, .74f)
    val pulse = if (moving && card.acceptedAt != 0L) now - card.acceptedAt else PULSE_MS
    val bump = if (pulse in 0 until PULSE_MS) (.07f * sin(PI * (pulse / 260.0).coerceAtMost(1.0))).toFloat() else 0f
    canvas.save()
    canvas.translate(dp(32f) + (x - dp(32f)) * come, dp(32f) + (y - dp(32f)) * come)
    if (pulse in 0 until PULSE_MS && going < 1) {
      val out = 1 - (1 - pulse / PULSE_MS.toFloat()).let { it * it * it }
      val wide = size / 2 + dp(9f) * out
      line.strokeWidth = dp(1.5f)
      line.color = ColorUtils.setAlphaComponent(ORANGE, (210 * (1 - out) * (1 - going)).toInt())
      canvas.drawRoundRect(-wide, -wide, wide, wide, dp(TILE_CORNER) + dp(9f) * out, dp(TILE_CORNER) + dp(9f) * out, line)
    }
    canvas.scale(1 + bump, 1 + bump)
    val set = fade(opened, 200) * (1 - going)
    if (set > 0) {
      val half = size / 2 * (.6f + .4f * come) * (1 - .5f * shut)
      fill.color = ColorUtils.setAlphaComponent(INSET, (255 * set).toInt())
      canvas.drawRoundRect(-half, -half, half, half, dp(TILE_CORNER), dp(TILE_CORNER), fill)
      line.strokeWidth = dp(1f)
      line.color = ColorUtils.setAlphaComponent(Color.WHITE, (24 * set).toInt())
      val edge = half - dp(.5f)
      canvas.drawRoundRect(-edge, -edge, edge, edge, dp(TILE_CORNER - .5f), dp(TILE_CORNER - .5f), line)
    }
    val mark = marks.getOrPut(face.worker) { checkNotNull(context.getDrawable(markOf(face.worker))) }
    val full = if (face.worker == Worker.CODEX) 40f else 34f
    val half = (dp(20f + (full - 20f) * come + (16f - full) * shut) / 2).toInt()
    mark.setBounds(-half, -half, half, half)
    // The capsule of a background screen has the dots here.
    mark.alpha = if (face.worker == Worker.SCREEN && face.sign == Sign.WORKING) (255 * (1 - going)).toInt() else 255
    mark.draw(canvas)
    canvas.restore()
  }

  private inner class Words(val title: String, val titleSize: Float, val titleWidth: Float, val place: String?, val line: StaticLayout) {
    val titleHeight: Float
    val height: Float

    init {
      this@TakuLiveTaskCardView.title.textSize = titleSize
      titleHeight = this@TakuLiveTaskCardView.title.fontMetrics.let { it.descent - it.ascent }
      height = titleHeight + dp(GAP) + line.height
    }
  }

  private val measured = HashMap<TakuLiveTaskFace, Words>()

  private fun layouts(face: TakuLiveTaskFace, w: Float): Words = measured.getOrPut(face) {
    val room = w - dp(MARGIN + TILE + 16f) - dp(MARGIN + 44f + 4f)
    // A long title gives way a little before it is cut.
    var size = sp(17f)
    title.textSize = size
    val natural = title.measureText(face.title)
    if (natural > room) size *= max(room / natural, .82f)
    title.textSize = size
    val head = TextUtils.ellipsize(face.title, title, room, TextUtils.TruncateAt.END).toString()
    val wide = title.measureText(head)
    val said = if (face.lines == 1) TakuLiveTaskLines.one(face.line, room, body::measureText) else TakuLiveTaskLines.two(face.line, room, body::measureText)
    val where = face.place?.takeIf { wide + dp(8f) + place.measureText(it) <= room }
    val lines = StaticLayout.Builder.obtain(said, 0, said.length, body, room.toInt().coerceAtLeast(1))
      .setMaxLines(face.lines).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false)
      .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED).setLineSpacing(dp(1f), 1f).build()
    Words(head, size, wide, where, lines)
  }

  /**
   * Each of the two lines moves only when it changed: [only] draws what [other] no longer says, otherwise what it did not say
   * comes in with [alpha] and the rest stands.
   */
  private fun words(canvas: Canvas, words: Words, face: TakuLiveTaskFace, other: TakuLiveTaskFace?, middle: Float, alpha: Float,
    titleShift: Float, lineShift: Float, only: Boolean, opening: Long = LONG_AGO, stays: Float = 1f) {
    val x = dp(MARGIN + TILE + 16f)
    // Centred, unless it would run under the camera.
    val top = max(middle - words.height / 2, camera + dp(1f)).coerceAtMost(height - words.height - dp(10f))
    val sameTitle = other != null && other.title == face.title
    val sameLine = other != null && other.line == face.line
    if (!(only && sameTitle)) {
      val shown = (if (sameTitle) 1f else alpha) * fade(opening - 40, 160) * stays
      val shift = (if (sameTitle) 0f else titleShift) + dp(10f) * (1 - spring(opening - 40, .44f))
      title.textSize = words.titleSize
      title.color = ColorUtils.setAlphaComponent(Color.WHITE, (shown * 240).toInt())
      val baseline = top - title.fontMetrics.ascent + shift
      canvas.drawText(words.title, x, baseline, title)
      words.place?.let {
        place.color = ColorUtils.setAlphaComponent(Color.WHITE, (shown * 112).toInt())
        canvas.drawText(it, x + words.titleWidth + dp(8f), baseline, place)
      }
    }
    if (!(only && sameLine)) {
      val shown = (if (sameLine) 1f else alpha) * fade(opening - 90, 180) * stays
      val shift = (if (sameLine) 0f else lineShift) + dp(10f) * (1 - spring(opening - 90, .46f))
      body.color = ColorUtils.setAlphaComponent(Color.WHITE, (shown * 163).toInt())
      canvas.save()
      canvas.translate(x, top + words.titleHeight + dp(GAP) + shift)
      words.line.draw(canvas)
      canvas.restore()
    }
  }

  /** The nine dots of Taku's loader. When the work is over they run together into what became of it. */
  private fun sign(canvas: Canvas, face: TakuLiveTaskFace, x: Float, y: Float, scale: Float, shut: Float, kept: Float, changed: Long, opened: Long, now: Long) {
    if (kept <= 0f) return
    val from = card.signBefore ?: face.sign
    if (moving) DotMatrixLoader.thinking(now.toDouble() % DotMatrixLoader.CYCLE_MS, pose) else DotMatrixLoader.rest(pose)
    if (face.sign == Sign.DONE) {
      val light = fade(changed - 160, 300) * (1 - .45f * fade(changed - 650, 1200))
      if (light > 0) {
        glow.color = ColorUtils.setAlphaComponent(GREEN, (light * 110 * kept).toInt())
        canvas.drawCircle(x, y, dp(15f), glow)
      }
    }
    for (i in 0..8) {
      val shift = if (from == face.sign) 1f else spring(changed - i * 16L, .46f, .7f)
      val hue = if (from == face.sign) 1f else fade(changed - i * 16L, 220)
      val (fromX, fromY) = spot(from, i)
      val (toX, toY) = spot(face.sign, i)
      val color = ColorUtils.blendARGB(ColorUtils.blendARGB(color(from), color(face.sign), hue), Color.WHITE, shut.coerceIn(0f, 1f))
      val strength = strength(from, i, now) * (1 - hue) + strength(face.sign, i, now) * hue
      val size = size(from, i) * (1 - hue) + size(face.sign, i) * hue
      val come = spring(opened - 110 - i * 12L, .4f, .7f).coerceAtLeast(0f)
      fill.color = ColorUtils.setAlphaComponent(color, (255 * strength * kept * fade(opened - 110 - i * 12L, 140)).toInt())
      canvas.drawCircle(x + dp(fromX + (toX - fromX) * shift) * scale, y + dp(fromY + (toY - fromY) * shift) * scale, dp(size) * come * scale, fill)
    }
  }

  private fun strength(sign: Sign, dot: Int, now: Long): Float = when (sign) {
    Sign.WORKING -> max(pose.opacity[dot].toFloat(), .24f)
    Sign.ASKS -> if (moving) .82f + .18f * sin(now / 1600.0 * 2 * PI).toFloat() else 1f
    Sign.DONE -> 1f
    Sign.FAILED -> .86f
    Sign.STOPPED -> .56f
  }

  private fun size(sign: Sign, dot: Int) = if (sign == Sign.WORKING) 2.4f * pose.scale[dot].toFloat() else 1.85f

  companion object {
    const val TOP_DP = 8f
    private const val MARGIN = 22f
    private const val TILE = 52f
    private const val TILE_CORNER = 16f
    private const val CORNER = 40f
    private const val GAP = 3f
    private const val LEAVE_MS = 150L
    private const val OPENING_MS = 1_100L
    private const val CHANGING_MS = 2_100L
    private const val PULSE_MS = 720L
    private const val LONG_AGO = Long.MAX_VALUE / 2
    private val SURFACE = Color.parseColor(TakuLiveTaskPayload.SURFACE)
    private val ORANGE = Color.parseColor(TakuLiveTaskPayload.ORANGE)
    private val GREEN = Color.parseColor(TakuLiveTaskPayload.GREEN)
    private const val INSET = 0xFF0C0C0C.toInt()

    fun markOf(worker: Worker) = when (worker) {
      Worker.CODEX -> R.drawable.taku_task_codex
      Worker.TAKU -> R.drawable.taku_task_taku
      Worker.SCREEN -> R.drawable.taku_task_screen
    }

    private fun color(sign: Sign) = when (sign) {
      Sign.WORKING, Sign.ASKS -> ORANGE
      Sign.DONE -> GREEN
      Sign.FAILED, Sign.STOPPED -> Color.WHITE
    }

    /** Where each of the nine dots is, in dp from the middle. */
    private fun spot(sign: Sign, dot: Int): Pair<Float, Float> = when (sign) {
      Sign.WORKING -> (dot % 3 - 1) * 7.4f to (dot / 3 - 1) * 7.4f
      // A tick on a finer grid of the same kind. Two dots share its corner.
      Sign.DONE -> minOf(dot, 7).let { step -> (step - 3.5f) * 3.1f to (if (step < 2) step + 3 else 7 - step) * 3.1f - 7.75f }
      Sign.FAILED -> ((dot + 1) / 2).let { arm ->
        if (dot == 0) 0f to 0f
        else if (dot <= 4) (if (dot % 2 == 1) -1 else 1) * arm * 3.3f to (if (dot % 2 == 1) -1 else 1) * arm * 3.3f
        else (if (dot % 2 == 1) -1 else 1) * (arm - 2) * 3.3f to (if (dot % 2 == 1) 1 else -1) * (arm - 2) * 3.3f
      }
      Sign.ASKS -> 0f to if (dot == 8) 9.2f else -9.2f + dot % 4 * 4.2f
      Sign.STOPPED -> (dot % 3 - 1) * 4f to (dot / 3 - 1) * 4f
    }
  }

  /** Home's own fonts. Chinese is set in Noto Sans SC, whatever the phone would take. */
  private object Faces {
    private val loaded = HashMap<String, Typeface>()
    fun regular(context: Context) = load(context, "regular", 400)
    fun medium(context: Context) = load(context, "medium", 500)

    private fun load(context: Context, name: String, weight: Int) = loaded.getOrPut(name) {
      runCatching {
        fun family(font: String): FontFamily {
          val id = context.resources.getIdentifier("${font}_$name", "font", context.packageName)
          require(id != 0)
          return FontFamily.Builder(Font.Builder(context.resources, id).setWeight(weight).setFontVariationSettings("'wght' $weight").build()).build()
        }
        Typeface.CustomFallbackBuilder(family("hanken_grotesk")).addCustomFallback(family("noto_sans_sc")).build()
      }.getOrElse { Typeface.create("sans-serif", weight.let { if (it >= 500) Typeface.BOLD else Typeface.NORMAL }) }
    }
  }
}
