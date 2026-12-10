// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.fleet

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.core.FusionTokens
import org.json.JSONArray
import org.json.JSONObject

/** One machine of the widget, as the feed's `fleet` section says it (this phone is the row with id `phone`). */
data class FleetRow(
  val id: String,
  val label: String,
  val agents: List<String>,
  val online: Boolean,
  val running: Int,
  val needs: Int,
) {
  val phone: Boolean get() = id == FleetModel.PHONE_ID
}

data class FleetLatest(val title: String, val endedAt: Long)

/**
 * What the widget draws, read from the feed (pure: JVM-tested). [needs] is the header's "N 件等你": the snapshot's
 * `counts.needs` when the broker has a task section (FM-1, it counts the phone's own asks too), else the machines'.
 */
data class FleetModel(val ready: Boolean, val rows: List<FleetRow>, val latest: FleetLatest?, val needs: Int) {
  /** Machines other than this phone: with none, the widget component stays out of the picker (FleetPart). */
  val remotes: Int get() = rows.count { !it.phone }

  /** What fits in a widget of [widthDp] × [heightDp] (0 = unknown: as many as the slots hold). */
  fun plan(widthDp: Int, heightDp: Int): FleetPlan {
    val compact = widthDp in 1 until COMPACT_WIDTH_DP
    val room = if (heightDp <= 0) Int.MAX_VALUE else heightDp - CHROME_DP
    if (rows.size <= MAX_SLOTS) {
      if (rows.size * ROW_DP + (if (latest != null) FOOT_DP else 0) <= room) return FleetPlan(rows, 0, latest != null, compact)
      if (rows.size * ROW_DP <= room) return FleetPlan(rows, 0, false, compact)
    }
    // Not every machine fits: keep the ones that matter now (waiting, then running, then online), shown in their
    // usual order so a row never jumps above another.
    val fit = maxOf(1, minOf(MAX_SLOTS, room / ROW_DP))
    val keep = rows.withIndex().sortedWith(compareBy({ rank(it.value) }, { it.index })).take(fit).map { it.index }.toSet()
    val shown = rows.filterIndexed { index, _ -> index in keep }
    return FleetPlan(shown, rows.size - shown.size, false, compact)
  }

  private fun rank(row: FleetRow) = when {
    row.needs > 0 -> 0
    row.running > 0 -> 1
    row.online -> 2
    else -> 3
  }

  companion object {
    const val PHONE_ID = "phone"
    const val MAX_ROWS = 32
    /** Card padding 6 + 4 and the 44 dp title row; a machine row is 50 (line + 49), the last line 46. */
    const val CHROME_DP = 54
    const val ROW_DP = 50
    const val FOOT_DP = 46
    const val COMPACT_WIDTH_DP = 250
    const val MAX_LABEL = 32
    const val MAX_AGENT = 16
    /** Machine slots the layout declares (fixed views: the widget never adds a view at run time). */
    const val MAX_SLOTS = 6

    fun from(snapshot: FusionSnapshot): FleetModel? = parse(snapshot.raw["fleet"] as? JSONObject, snapshot.counts?.needs)

    /** The widget's model, or null without a fleet section. A malformed machine is left out, never guessed. */
    fun parse(fleet: JSONObject?, countsNeeds: Int?): FleetModel? {
      if (fleet == null) return null
      val nodes = fleet.opt("nodes") as? JSONArray ?: return null
      val rows = ArrayList<FleetRow>()
      for (i in 0 until nodes.length()) {
        if (rows.size >= MAX_ROWS) break
        rows += row(nodes.opt(i) as? JSONObject ?: continue) ?: continue
      }
      val latest = (fleet.opt("latest") as? JSONObject)?.let { l ->
        val title = l.opt("title") as? String
        val ended = (l.opt("endedAt") as? Number)?.toLong()
        if (title.isNullOrBlank() || ended == null || ended <= 0) null else FleetLatest(title.trim(), ended)
      }
      val needs = countsNeeds ?: rows.sumOf { it.needs }
      return FleetModel(fleet.opt("ready") == true, rows, latest, maxOf(0, needs))
    }

    private fun row(o: JSONObject): FleetRow? {
      val id = o.opt("id") as? String ?: return null
      if (id.isEmpty()) return null
      val agents = (o.opt("agents") as? JSONArray)?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter { it.isNotBlank() } }
        ?: return null
      val running = (o.opt("running") as? Number)?.toInt()?.takeIf { it >= 0 } ?: return null
      val needs = (o.opt("needs") as? Number)?.toInt()?.takeIf { it >= 0 } ?: return null
      val online = o.opt("online") as? Boolean ?: return null
      return FleetRow(id, clip((o.opt("label") as? String)?.trim()?.ifEmpty { id } ?: id, MAX_LABEL), agents.map { clip(it, MAX_AGENT) },
        online, running, needs)
    }

    /** A machine's own name, at most [max] characters (the row also ellipsizes by width). */
    fun clip(text: String, max: Int): String {
      val line = text.replace(Regex("\\s+"), " ")
      return if (line.codePointCount(0, line.length) <= max) line else line.substring(0, line.offsetByCodePoints(0, max - 1)) + "…"
    }
  }
}

/** The rows a widget of one size draws; [hidden] machines did not fit. */
data class FleetPlan(val rows: List<FleetRow>, val hidden: Int, val showLatest: Boolean, val compact: Boolean)

/** "刚刚 / N 分钟前 / N 小时前" for the last line, and when that text next changes (the only timed redraw). */
object FleetTime {
  sealed interface Ago {
    data object JustNow : Ago
    data class Minutes(val n: Int) : Ago
    data class Hours(val n: Int) : Ago
  }

  fun ago(now: Long, endedAt: Long): Ago {
    val elapsed = maxOf(0L, now - endedAt)
    return when {
      elapsed < MINUTE -> Ago.JustNow
      elapsed < HOUR -> Ago.Minutes((elapsed / MINUTE).toInt())
      else -> Ago.Hours((elapsed / HOUR).toInt())
    }
  }

  /** Milliseconds until [ago] says something else; null once it is a day old (the broker drops it by then). */
  fun nextChange(now: Long, endedAt: Long): Long? {
    val elapsed = maxOf(0L, now - endedAt)
    if (elapsed >= DAY) return null
    val step = if (elapsed < HOUR) MINUTE else HOUR
    return step - elapsed % step
  }

  private const val MINUTE = 60_000L
  private const val HOUR = 60 * MINUTE
  private const val DAY = 24 * HOUR
}

/**
 * The number cell's dot-matrix digits (reference frame e3: Doto 900 at 24 sp, which the APK does not ship and
 * RemoteViews could not set by its axes anyway). A 5 × 7 square-dot glyph on a 24/10.5 dp pitch, the cell padded
 * 3 / 7 / 2 dp around a 24 dp line, the LCD texture of 0.95 dp dots every 4.5 dp, measured from the frame.
 */
object FleetDigits {
  const val PITCH_DP = 24f / 10.5f
  const val DOT = 5f / 6f
  const val PAD_X_DP = 7f
  const val HEIGHT_DP = 29f
  const val GLYPH_TOP_DP = 16f / 3f
  const val RADIUS_DP = 8f
  const val LCD_STEP_DP = 4.5f
  const val LCD_DOT_DP = 0.95f

  private val GLYPHS: Map<Char, List<String>> = mapOf(
    '0' to listOf(".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."),
    '1' to listOf("..#..", ".##..", "#.#..", "..#..", "..#..", "..#..", "#####"),
    '2' to listOf(".###.", "#...#", "....#", "..##.", ".#...", "#....", "#####"),
    '3' to listOf("#####", "...#.", "..#..", "...#.", "....#", "#...#", ".###."),
    '4' to listOf("...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."),
    '5' to listOf("#####", "#....", "####.", "....#", "....#", "#...#", ".###."),
    '6' to listOf("..##.", ".#...", "#....", "####.", "#...#", "#...#", ".###."),
    '7' to listOf("#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."),
    '8' to listOf(".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."),
    '9' to listOf(".###.", "#...#", "#...#", ".####", "....#", "...#.", ".##.."),
    '+' to listOf(".....", "..#..", "..#..", "#####", "..#..", "..#..", "....."),
  )

  /** What the cell says: the count, "99+" past 99. */
  fun text(count: Int): String = if (count > 99) "99+" else maxOf(0, count).toString()

  /** The cell's width in dp: the side padding and one 6-pitch advance per glyph. */
  fun widthDp(text: String): Float = 2 * PAD_X_DP + text.length * 6 * PITCH_DP

  /** Lit dots of [text] as (column, row) on the glyph grid (6 columns per glyph, the sixth always dark). */
  fun dots(text: String): List<Pair<Int, Int>> = text.flatMapIndexed { index, char ->
    val glyph = GLYPHS[char] ?: return@flatMapIndexed emptyList()
    glyph.flatMapIndexed { row, line -> line.mapIndexedNotNull { column, c -> if (c == '#') Pair(index * 6 + column, row) else null } }
  }

  /** Two white masks of the cell, tinted by the widget: the LCD texture (clipped to the radius) and the digits. */
  fun bitmaps(text: String, density: Float): Pair<Bitmap, Bitmap> {
    val width = Math.round(widthDp(text) * density).coerceAtLeast(1)
    val height = Math.round(HEIGHT_DP * density)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    val lcd = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(lcd).apply {
      clipPath(Path().apply { addRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), RADIUS_DP * density, RADIUS_DP * density, Path.Direction.CW) })
      val step = LCD_STEP_DP * density
      var y = step / 2
      while (y < height) {
        var x = step / 2
        while (x < width) { drawCircle(x, y, LCD_DOT_DP * density, paint); x += step }
        y += step
      }
    }
    val digits = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(digits).apply {
      val pitch = PITCH_DP * density
      val dot = pitch * DOT
      paint.isAntiAlias = false
      for ((column, row) in dots(text)) {
        val left = PAD_X_DP * density + column * pitch
        val top = GLYPH_TOP_DP * density + row * pitch
        drawRect(left, top, left + dot, top + dot, paint)
      }
    }
    return Pair(lcd, digits)
  }
}

/**
 * The widget's RemoteViews from a [FleetModel] (layouts `fusion_fleet_widget` / `fusion_fleet_row`). Colours are
 * FusionTokens' light and dark pairs; from Android 12 the launcher switches them with the system's dark mode by
 * itself, before that the current mode is used. No input field, no animation, nothing but the fleet (red lines).
 */
object FleetRemoteViews {
  private class Pair2(val light: Int, val dark: Int)

  private val L = FusionTokens.LightArgb
  private val D = FusionTokens.DarkArgb
  private val CARD = Pair2(L.card, D.card)
  private val TEXT = Pair2(L.text, D.text)
  private val TEXT2 = Pair2(L.text2, D.text2)
  private val TEXT3 = Pair2(L.text3, D.text3)
  private val LINE = Pair2(L.line, D.line)
  private val LCD = Pair2(L.lcd, D.lcd)
  private val BRAND = Pair2(L.brand, D.brand)
  private val ONLINE = Pair2(L.green, D.green)
  private val OFFLINE = Pair2(L.text4, D.text4)
  private val CHECK = Pair2(L.greenStrong, D.greenStrong)
  /** shadowCard dark is a 1 dp white 6 % rim; light has a 1 dp black 4 % shadow, which a widget cannot cast. */
  private val RIM = Pair2(0x00FFFFFF, FusionTokens.DarkShadow.card.first().color)

  fun render(context: Context, model: FleetModel, widthDp: Int, heightDp: Int, now: Long): RemoteViews {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val plan = model.plan(widthDp, heightDp)
    val res = context.resources
    val views = RemoteViews(context.packageName, R.layout.fusion_fleet_widget)
    views.tintBackground(R.id.fusion_fleet_root, CARD, night)
    views.tintImage(R.id.fusion_fleet_rim, RIM, night)
    views.textColor(R.id.fusion_fleet_title, TEXT, night)
    // Every optional part's visibility is set on every render, both ways: a second updateAppWidget of the same
    // layout is a RemoteViews.reapply onto the views already there, so a part this render leaves alone keeps the
    // last render's state ("1 件等你" after the ask was answered).
    val shown = chrome(model, plan)
    for ((part, id) in CHROME_IDS) views.setViewVisibility(id, if (shown.getValue(part)) View.VISIBLE else View.GONE)
    if (plan.hidden > 0) {
      views.setTextViewText(R.id.fusion_fleet_more, res.getQuantityString(R.plurals.fusion_fleet_more, plan.hidden, plan.hidden))
      views.textColor(R.id.fusion_fleet_more, TEXT3, night)
    }
    if (model.needs > 0) {
      views.tintImage(R.id.fusion_fleet_needs_dot, BRAND, night)
      views.setTextViewText(R.id.fusion_fleet_needs, res.getQuantityString(R.plurals.fusion_fleet_needs, model.needs, model.needs))
      views.textColor(R.id.fusion_fleet_needs, TEXT, night)
    }
    for ((index, slot) in SLOTS.withIndex()) {
      val row = plan.rows.getOrNull(index)
      if (row == null) views.setViewVisibility(slot.root, View.GONE) else fill(context, views, slot, row, plan.compact, night)
    }
    val latest = model.latest
    if (plan.showLatest && latest != null) {
      views.background(R.id.fusion_fleet_foot_line, LINE, night)
      views.tintImage(R.id.fusion_fleet_check, CHECK, night)
      views.setTextViewText(R.id.fusion_fleet_latest, res.getString(R.string.fusion_fleet_latest, latest.title))
      views.textColor(R.id.fusion_fleet_latest, TEXT2, night)
      views.setTextViewText(R.id.fusion_fleet_latest_time, when (val ago = FleetTime.ago(now, latest.endedAt)) {
        FleetTime.Ago.JustNow -> res.getString(R.string.fusion_fleet_just_now)
        is FleetTime.Ago.Minutes -> res.getQuantityString(R.plurals.fusion_fleet_minutes_ago, ago.n, ago.n)
        is FleetTime.Ago.Hours -> res.getQuantityString(R.plurals.fusion_fleet_hours_ago, ago.n, ago.n)
      })
      views.textColor(R.id.fusion_fleet_latest_time, TEXT3, night)
    }
    views.setOnClickPendingIntent(R.id.fusion_fleet_root, FleetIntents.open(context))
    views.setContentDescription(R.id.fusion_fleet_root, res.getString(R.string.fusion_fleet_open))
    return views
  }

  /** The widget's optional parts outside the machine rows. */
  enum class Part { NEEDS_DOT, NEEDS, MORE, FOOT }

  private val CHROME_IDS = mapOf(
    Part.NEEDS_DOT to R.id.fusion_fleet_needs_dot,
    Part.NEEDS to R.id.fusion_fleet_needs,
    Part.MORE to R.id.fusion_fleet_more,
    Part.FOOT to R.id.fusion_fleet_foot,
  ).also { check(it.keys == Part.entries.toSet()) }

  /** Which optional parts one render shows; every [Part] has an answer, so render sets each one both ways (pure). */
  fun chrome(model: FleetModel, plan: FleetPlan): Map<Part, Boolean> = mapOf(
    Part.NEEDS_DOT to (model.needs > 0),
    Part.NEEDS to (model.needs > 0),
    Part.MORE to (plan.hidden > 0),
    Part.FOOT to (plan.showLatest && model.latest != null),
  )

  /** One machine slot's view IDs in `fusion_fleet_widget`. */
  private class Slot(val root: Int, val line: Int, val dot: Int, val name: Int, val meta: Int, val count: Int, val lcd: Int, val num: Int, val state: Int)

  private val SLOTS = listOf(
    Slot(R.id.fusion_fleet_row0, R.id.fusion_fleet_row0_line, R.id.fusion_fleet_row0_dot, R.id.fusion_fleet_row0_name, R.id.fusion_fleet_row0_meta,
      R.id.fusion_fleet_row0_count, R.id.fusion_fleet_row0_lcd, R.id.fusion_fleet_row0_num, R.id.fusion_fleet_row0_state),
    Slot(R.id.fusion_fleet_row1, R.id.fusion_fleet_row1_line, R.id.fusion_fleet_row1_dot, R.id.fusion_fleet_row1_name, R.id.fusion_fleet_row1_meta,
      R.id.fusion_fleet_row1_count, R.id.fusion_fleet_row1_lcd, R.id.fusion_fleet_row1_num, R.id.fusion_fleet_row1_state),
    Slot(R.id.fusion_fleet_row2, R.id.fusion_fleet_row2_line, R.id.fusion_fleet_row2_dot, R.id.fusion_fleet_row2_name, R.id.fusion_fleet_row2_meta,
      R.id.fusion_fleet_row2_count, R.id.fusion_fleet_row2_lcd, R.id.fusion_fleet_row2_num, R.id.fusion_fleet_row2_state),
    Slot(R.id.fusion_fleet_row3, R.id.fusion_fleet_row3_line, R.id.fusion_fleet_row3_dot, R.id.fusion_fleet_row3_name, R.id.fusion_fleet_row3_meta,
      R.id.fusion_fleet_row3_count, R.id.fusion_fleet_row3_lcd, R.id.fusion_fleet_row3_num, R.id.fusion_fleet_row3_state),
    Slot(R.id.fusion_fleet_row4, R.id.fusion_fleet_row4_line, R.id.fusion_fleet_row4_dot, R.id.fusion_fleet_row4_name, R.id.fusion_fleet_row4_meta,
      R.id.fusion_fleet_row4_count, R.id.fusion_fleet_row4_lcd, R.id.fusion_fleet_row4_num, R.id.fusion_fleet_row4_state),
    Slot(R.id.fusion_fleet_row5, R.id.fusion_fleet_row5_line, R.id.fusion_fleet_row5_dot, R.id.fusion_fleet_row5_name, R.id.fusion_fleet_row5_meta,
      R.id.fusion_fleet_row5_count, R.id.fusion_fleet_row5_lcd, R.id.fusion_fleet_row5_num, R.id.fusion_fleet_row5_state),
  ).also { check(it.size == FleetModel.MAX_SLOTS) }

  private fun fill(context: Context, views: RemoteViews, slot: Slot, row: FleetRow, compact: Boolean, night: Boolean) {
    val res = context.resources
    val name = if (row.phone) res.getString(R.string.fusion_fleet_phone) else row.label
    views.setViewVisibility(slot.root, View.VISIBLE)
    views.background(slot.line, LINE, night)
    views.tintImage(slot.dot, if (row.online) ONLINE else OFFLINE, night)
    views.setTextViewText(slot.name, name)
    views.textColor(slot.name, TEXT, night)
    val meta = if (!row.online) res.getString(R.string.fusion_fleet_offline) else row.agents.joinToString(" · ")
    views.setTextViewText(slot.meta, meta)
    views.textColor(slot.meta, TEXT3, night)
    views.setViewVisibility(slot.meta, if (compact && row.online) View.INVISIBLE else View.VISIBLE)
    if (row.running > 0) {
      val (lcd, digits) = FleetDigits.bitmaps(FleetDigits.text(row.running), res.displayMetrics.density)
      views.setViewVisibility(slot.count, View.VISIBLE)
      views.setImageViewBitmap(slot.lcd, lcd)
      views.setImageViewBitmap(slot.num, digits)
      views.tintImage(slot.lcd, LCD, night)
      views.tintBackground(slot.lcd, LINE, night)
      views.tintImage(slot.num, TEXT, night)
      views.textColor(slot.state, TEXT2, night)
    } else {
      views.setViewVisibility(slot.count, View.GONE)
    }
    views.setContentDescription(slot.name, res.getString(R.string.fusion_fleet_row_description, name,
      res.getString(if (row.online) R.string.fusion_fleet_online else R.string.fusion_fleet_offline), row.running))
  }

  private fun RemoteViews.textColor(id: Int, color: Pair2, night: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setColorInt(id, "setTextColor", color.light, color.dark)
    else setTextColor(id, if (night) color.dark else color.light)
  }

  private fun RemoteViews.background(id: Int, color: Pair2, night: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setColorInt(id, "setBackgroundColor", color.light, color.dark)
    else setInt(id, "setBackgroundColor", if (night) color.dark else color.light)
  }

  private fun RemoteViews.tintImage(id: Int, color: Pair2, night: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
      setColorStateList(id, "setImageTintList", ColorStateList.valueOf(color.light), ColorStateList.valueOf(color.dark))
    else setInt(id, "setColorFilter", if (night) color.dark else color.light)
  }

  private fun RemoteViews.tintBackground(id: Int, color: Pair2, night: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
      setColorStateList(id, "setBackgroundTintList", ColorStateList.valueOf(color.light), ColorStateList.valueOf(color.dark))
    else if (id == R.id.fusion_fleet_root) setInt(id, "setBackgroundColor", if (night) color.dark else color.light)
    // Before Android 12 the number cell keeps its outline drawable's own colour (white): the cell reads as LCD dots only.
  }
}
