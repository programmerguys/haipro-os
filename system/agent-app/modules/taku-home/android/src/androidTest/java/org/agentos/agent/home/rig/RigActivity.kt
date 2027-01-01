package org.agentos.agent.home.rig

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.text.InputType
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import kotlin.math.hypot

/** The app the screen operations act on. Tests read its own state, never a command's return value. */
internal class RigActivity : Activity() {
  enum class Page { FIELDS, WEB, LIST, TOUCH }

  lateinit var line: EditText private set
  lateinit var lines: EditText private set
  lateinit var password: EditText private set
  lateinit var number: EditText private set
  lateinit var search: EditText private set
  lateinit var web: WebView private set
  lateinit var list: ListView private set
  lateinit var touch: TouchPad private set

  /** Text of the search field at each IME_ACTION_SEARCH. */
  val searches = mutableListOf<String>()
  /** Positions of the rows tapped. */
  val rows = mutableListOf<Int>()
  var backs = 0
    private set
  var resumed = false
    private set

  private lateinit var frame: FrameLayout
  private lateinit var pages: Map<Page, View>

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { backs++ }
    frame = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
    frame.setOnApplyWindowInsetsListener { view, insets ->
      val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }
    pages = mapOf(Page.FIELDS to fields(), Page.WEB to web(), Page.LIST to list(), Page.TOUCH to TouchPad(this).also { touch = it })
    setContentView(frame)
    show(Page.TOUCH)
  }

  override fun onResume() { super.onResume(); resumed = true }
  override fun onPause() { resumed = false; super.onPause() }
  override fun onDestroy() { web.destroy(); super.onDestroy() }

  fun show(page: Page) {
    frame.removeAllViews()
    frame.addView(pages.getValue(page), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
  }

  private fun fields(): View {
    fun field(hint: String, type: Int) = EditText(this).apply {
      this.hint = hint
      inputType = type
      tag = hint
    }
    line = field("line", InputType.TYPE_CLASS_TEXT)
    lines = field("lines", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { minLines = 3 }
    password = field("password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    number = field("number", InputType.TYPE_CLASS_NUMBER)
    search = field("search", InputType.TYPE_CLASS_TEXT).apply {
      imeOptions = EditorInfo.IME_ACTION_SEARCH
      setOnEditorActionListener { view, action, _ ->
        if (action == EditorInfo.IME_ACTION_SEARCH) searches += view.text.toString()
        action == EditorInfo.IME_ACTION_SEARCH
      }
    }
    return LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      for (view in listOf(line, lines, password, number, search)) addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
  }

  private fun web(): View = WebView(this).also {
    web = it
    it.settings.javaScriptEnabled = true
    it.settings.builtInZoomControls = true
    it.settings.displayZoomControls = false
    it.loadDataWithBaseURL("https://rig.invalid/", PAGE, "text/html", "utf-8", null)
  }

  private fun list(): View = ListView(this).also {
    list = it
    it.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, List(300) { row -> "Row $row" })
    it.setOnItemClickListener { _, view, position, _ ->
      rows += position
      (view as TextView).text = "Row $position tapped"
    }
  }

  private companion object {
    const val PAGE = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{font:16px sans-serif} input,textarea{display:block;width:90%;font-size:18px;margin:4px 0 20px;padding:8px}</style>
line<input id="line">area<textarea id="area" rows="3"></textarea>
<form id="form">query<input id="query" type="search" enterkeyhint="search"></form>password<input id="secret" type="password"><pre id="log"></pre>
<script>
const events = []
for (const type of ['click', 'keydown', 'input', 'copy', 'cut', 'paste', 'submit']) {
  document.addEventListener(type, e => {
    if (type === 'submit') e.preventDefault()
    events.push([type, e.target.id, e.key].filter(Boolean).join(' '))
    document.getElementById('log').textContent = events.slice(-12).join('\n')
  })
}
</script>"""
  }
}

/** Records each gesture as it arrived, and what Android's own detectors made of it. */
internal class TouchPad(context: Context) : View(context) {
  /** Screen pixels. [spans] is the distance between the first two fingers, first and last. */
  data class Gesture(
    val fingers: Int, val downX: Float, val downY: Float, val upX: Float, val upY: Float, val millis: Long, val moves: Int,
    val spans: Pair<Float, Float>?,
    /** Since boot. */
    val downAt: Long,
  )

  val gestures = mutableListOf<Gesture>()
  var taps = 0
    private set
  var doubleTaps = 0
    private set
  var longPresses = 0
    private set
  /** Where the gestures began that were cancelled, in screen pixels. */
  val cancelled = mutableListOf<Float>()
  var held = false
    private set
  var zoom = 1f

  private val trail = mutableListOf<Triple<Int, Float, Float>>()
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var fingers = 0
  private var moves = 0
  private var firstSpan = 0f
  private var lastSpan = 0f
  private var downX = 0f
  private var downY = 0f
  private var downAt = 0L

  private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
    override fun onDown(e: MotionEvent) = true
    override fun onSingleTapConfirmed(e: MotionEvent): Boolean { taps++; invalidate(); return true }
    override fun onDoubleTap(e: MotionEvent): Boolean { doubleTaps++; invalidate(); return true }
    override fun onLongPress(e: MotionEvent) { longPresses++; invalidate() }
  })
  private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScale(detector: ScaleGestureDetector): Boolean { zoom *= detector.scaleFactor; return true }
  })

  @android.annotation.SuppressLint("ClickableViewAccessibility")
  override fun onTouchEvent(event: MotionEvent): Boolean {
    detector.onTouchEvent(event)
    scale.onTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      trail.clear()
      fingers = 0
      moves = 0
      downX = event.rawX
      downY = event.rawY
      downAt = event.eventTime
    }
    fingers = maxOf(fingers, event.pointerCount)
    for (i in 0 until event.pointerCount) trail += Triple(event.getPointerId(i), event.getX(i), event.getY(i))
    if (event.actionMasked == MotionEvent.ACTION_MOVE) moves++
    if (event.pointerCount >= 2) {
      lastSpan = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
      if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) firstSpan = lastSpan
    }
    held = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
    if (event.actionMasked == MotionEvent.ACTION_CANCEL) cancelled += downX
    if (event.actionMasked == MotionEvent.ACTION_UP) {
      gestures += Gesture(
        fingers, downX, downY, event.rawX, event.rawY, event.eventTime - downAt, moves,
        (firstSpan to lastSpan).takeIf { fingers >= 2 },
        downAt,
      )
    }
    invalidate()
    return true
  }

  override fun onDraw(canvas: Canvas) {
    paint.color = Color.LTGRAY
    paint.strokeWidth = 2f
    val step = 60f * zoom
    var at = width / 2f % step
    while (at < width) { canvas.drawLine(at, 0f, at, height.toFloat(), paint); at += step }
    at = height / 2f % step
    while (at < height) { canvas.drawLine(0f, at, width.toFloat(), at, paint); at += step }
    for ((finger, x, y) in trail) {
      paint.color = if (finger == 0) Color.RED else Color.BLUE
      canvas.drawCircle(x, y, 12f, paint)
    }
    paint.color = Color.BLACK
    paint.textSize = 40f
    val lines = listOf("taps $taps  double $doubleTaps  long $longPresses", "zoom %.2f".format(zoom)) +
      gestures.takeLast(5).map { "$it" }.flatMap { it.chunked(52) }
    lines.forEachIndexed { i, text -> canvas.drawText(text, 20f, 60f + i * 48f, paint) }
  }
}
