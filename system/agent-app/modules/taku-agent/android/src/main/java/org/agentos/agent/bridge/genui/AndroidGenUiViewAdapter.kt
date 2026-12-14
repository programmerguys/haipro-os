package org.agentos.agent.bridge.genui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Design tokens for L1 primitives (`$space.md`, `$tone.positive`, `$radius.lg`, …). Raw numbers are dp,
 * `#RRGGBB` / `#AARRGGBB` are literal colours; anything unknown falls back to the primitive default.
 */
object GenUiTokens {
  private val SPACE = mapOf("none" to 0f, "xs" to 4f, "sm" to 8f, "md" to 12f, "lg" to 16f, "xl" to 24f)
  private val RADIUS = mapOf("none" to 0f, "sm" to 6f, "md" to 10f, "lg" to 16f, "full" to 999f)
  private val COLORS = mapOf(
    "surface.card" to 0xFF1C1C1E.toInt(), "surface.raised" to 0xFF2C2C2E.toInt(), "surface.sunken" to 0xFF111113.toInt(),
    "tone.neutral" to 0xFFE5E5EA.toInt(), "tone.positive" to 0xFF34C759.toInt(), "tone.warning" to 0xFFFF9F0A.toInt(),
    "tone.critical" to 0xFFFF453A.toInt(), "tone.accent" to 0xFF0A84FF.toInt(), "tone.muted" to 0xFF8E8E93.toInt(),
  )

  fun dp(value: Any?, group: String = "space"): Float? = when (value) {
    is Long -> value.toFloat()
    is Double -> value.toFloat()
    is String -> value.removePrefix("$").split('.', limit = 2).let { (if (it.size == 2 && it[0] == group) (if (group == "radius") RADIUS else SPACE)[it[1]] else null) }
    else -> null
  }

  fun color(value: Any?): Int? = when {
    value !is String -> null
    value.startsWith("#") -> runCatching { Color.parseColor(value) }.getOrNull()
    value.startsWith("$") -> COLORS[value.substring(1)]
    else -> COLORS["tone.$value"]
  }
}

/** Live node data a view needs after creation (action bindings, gap) without a second lookup table. */
private class GenUiTag(val id: String, var node: GenUiNode)

/**
 * Android View binding for L1 primitives: Box → FrameLayout, Row/Column/List → LinearLayout, Text/Badge
 * → TextView, Metric → label + value column, Progress → horizontal ProgressBar, Button → TextView with
 * button semantics, Divider → hairline View. Declarative `on.press` / `on.longPress` bindings are
 * delivered to [onAction]; no code from the frame ever runs.
 */
class AndroidGenUiViewAdapter(
  private val context: Context,
  private val host: ViewGroup,
  private val onAction: (GenUiAction) -> Unit,
) : GenUiViewAdapter<View> {
  private val density = context.resources.displayMetrics.density
  private fun px(dp: Float): Int = (dp * density + 0.5f).toInt()

  private class MetricView(context: Context) : LinearLayout(context) {
    val label = TextView(context)
    val value = TextView(context)
    init {
      orientation = VERTICAL
      addView(label)
      addView(value)
    }
  }

  override fun create(id: String, node: GenUiNode): View {
    val view: View = when (node.type) {
      GenUiType.Box -> FrameLayout(context)
      GenUiType.Row -> LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
      GenUiType.Column, GenUiType.List -> LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
      GenUiType.Text, GenUiType.Badge -> TextView(context)
      GenUiType.Metric -> MetricView(context)
      GenUiType.Progress -> ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; isIndeterminate = false }
      GenUiType.Button -> TextView(context).apply { gravity = Gravity.CENTER; isClickable = true; isFocusable = true }
      GenUiType.Divider -> View(context)
    }
    view.tag = GenUiTag(id, node)
    for (key in KEYS.getValue(node.type)) bind(view, node, key)
    bind(view, node, "style")
    bind(view, node, "on")
    return view
  }

  override fun patch(view: View, node: GenUiNode, change: PropsChange) {
    (view.tag as? GenUiTag)?.node = node
    val keys = LinkedHashSet<String>().apply { addAll(change.set.keys); addAll(change.unset) }
    for (key in keys) bind(view, node, key)
  }

  override fun setChildren(parent: View, node: GenUiNode, children: List<View>) {
    val group = parent as? ViewGroup ?: return
    (parent.tag as? GenUiTag)?.node = node
    for ((index, child) in children.withIndex()) {
      if (index < group.childCount && group.getChildAt(index) === child) continue
      (child.parent as? ViewGroup)?.removeView(child)
      group.addView(child, minOf(index, group.childCount))
    }
    while (group.childCount > children.size) group.removeViewAt(group.childCount - 1)
    applyGap(group, node)
  }

  override fun discard(view: View) {
    (view.parent as? ViewGroup)?.removeView(view)
  }

  override fun mountRoot(view: View?) {
    host.removeAllViews()
    if (view != null) {
      (view.parent as? ViewGroup)?.removeView(view)
      host.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
  }

  private fun applyGap(group: ViewGroup, node: GenUiNode) {
    val gap = px(GenUiTokens.dp(node.props["gap"]) ?: 0f)
    val horizontal = (group as? LinearLayout)?.orientation == LinearLayout.HORIZONTAL
    for (i in 0 until group.childCount) {
      val child = group.getChildAt(i)
      val current = child.layoutParams as? ViewGroup.MarginLayoutParams
      val params = current
        ?: if (group is LinearLayout) LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        else FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      val lead = if (i == 0 || group !is LinearLayout) 0 else gap
      val fillWidth = group is LinearLayout && !horizontal
      // setLayoutParams requests a new layout even when passed the same LayoutParams instance.
      // Appending or reordering siblings need not mark the rest of the column for measurement.
      if (current != null && (if (horizontal) params.marginStart else params.topMargin) == lead &&
        (!fillWidth || params.width == ViewGroup.LayoutParams.MATCH_PARENT)) continue
      if (horizontal) params.marginStart = lead else params.topMargin = lead
      if (fillWidth) params.width = ViewGroup.LayoutParams.MATCH_PARENT
      child.layoutParams = params
    }
  }

  /** Binds one prop from [node] (absent = primitive default), so an unset and a set share one path. */
  private fun bind(view: View, node: GenUiNode, key: String) {
    val value = node.props[key]
    when (key) {
      "style" -> return bindStyle(view, value as? Map<*, *>)
      "on" -> return bindActions(view, value as? Map<*, *>)
      "testId" -> { view.contentDescription = value as? String; return }
      "gap" -> { (view as? ViewGroup)?.let { applyGap(it, node) }; return }
    }
    when (node.type) {
      GenUiType.Text -> (view as TextView).let { text ->
        when (key) {
          "text" -> text.text = value as? String ?: ""
          "variant" -> applyVariant(text, value as? String)
          "tone" -> text.setTextColor(GenUiTokens.color(value) ?: DEFAULT_TEXT)
          "maxLines" -> { text.maxLines = (value as? Long)?.toInt()?.takeIf { it > 0 } ?: Int.MAX_VALUE; text.ellipsize = if (value != null) TextUtils.TruncateAt.END else null }
        }
      }
      GenUiType.Badge -> (view as TextView).let { badge ->
        when (key) {
          "text" -> badge.text = value as? String ?: ""
          "tone" -> {
            val tone = GenUiTokens.color(value) ?: DEFAULT_TEXT
            badge.setTextColor(tone)
            badge.setPadding(px(6f), px(2f), px(6f), px(2f))
            badge.textSize = 11f
            badge.background = GradientDrawable().apply { cornerRadius = px(999f).toFloat(); setColor((tone and 0x00FFFFFF) or 0x33000000) }
          }
        }
      }
      GenUiType.Metric -> (view as MetricView).let { metric ->
        when (key) {
          "label" -> { metric.label.text = value as? String ?: ""; metric.label.setTextColor(MUTED_TEXT); metric.label.textSize = 12f }
          "value", "unit", "delta" -> {
            val main = formatNumber(node.props["value"]) + ((node.props["unit"] as? String) ?: "")
            val delta = node.props["delta"]?.let { "  " + (if ((it as? Number)?.toDouble()?.let { d -> d > 0 } == true) "+" else "") + formatNumber(it) } ?: ""
            metric.value.text = main + delta
            metric.value.textSize = 24f
            metric.value.typeface = Typeface.DEFAULT_BOLD
          }
          "tone" -> metric.value.setTextColor(GenUiTokens.color(value) ?: DEFAULT_TEXT)
        }
      }
      GenUiType.Progress -> (view as ProgressBar).let { bar ->
        when (key) {
          "value" -> bar.progress = (((value as? Number)?.toDouble() ?: 0.0) * 1000).toInt()
          "label" -> bar.contentDescription = value as? String
          "tone" -> bar.progressTintList = GenUiTokens.color(value)?.let(ColorStateList::valueOf)
        }
      }
      GenUiType.Button -> (view as TextView).let { button ->
        when (key) {
          "label" -> button.text = value as? String ?: ""
          "variant" -> {
            val primary = value == "primary"
            button.setTextColor(if (primary) Color.WHITE else ACCENT)
            button.setPadding(px(14f), px(8f), px(14f), px(8f))
            button.background = GradientDrawable().apply { cornerRadius = px(10f).toFloat(); setColor(if (primary) ACCENT else 0x1A0A84FF) }
          }
          "disabled" -> { button.isEnabled = value != true; button.alpha = if (value == true) 0.4f else 1f }
        }
      }
      GenUiType.Divider -> if (key == "inset") {
        val inset = px(GenUiTokens.dp(value) ?: 0f)
        view.setBackgroundColor(DIVIDER)
        view.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, px(0.5f))).apply { marginStart = inset; marginEnd = inset }
      }
      else -> Unit
    }
  }

  private fun applyVariant(text: TextView, variant: String?) {
    val (size, bold) = when (variant) {
      "title" -> 17f to true
      "headline" -> 22f to true
      "caption" -> 12f to false
      else -> 14f to false
    }
    text.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    text.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
  }

  private fun bindStyle(view: View, style: Map<*, *>?) {
    val pad = px(GenUiTokens.dp(style?.get("padding")) ?: 0f)
    if (style?.containsKey("padding") == true || view is ViewGroup) view.setPadding(pad, pad, pad, pad)
    val background = GenUiTokens.color(style?.get("background"))
    val radius = GenUiTokens.dp(style?.get("radius"), "radius")
    if (background != null || radius != null) {
      view.background = GradientDrawable().apply {
        cornerRadius = px(radius ?: 0f).toFloat()
        setColor(background ?: Color.TRANSPARENT)
      }
      view.clipToOutline = radius != null
    } else if (view is ViewGroup) view.background = null
    view.alpha = ((style?.get("opacity") as? Number)?.toFloat() ?: 1f).coerceIn(0f, 1f)
    GenUiTokens.dp(style?.get("height"))?.let { view.minimumHeight = px(it) }
  }

  private fun bindActions(view: View, on: Map<*, *>?) {
    val press = on?.get("press") as? Map<*, *>
    val longPress = on?.get("longPress") as? Map<*, *>
    view.setOnClickListener(press?.let { binding -> View.OnClickListener { dispatch(view, "press", binding) } })
    view.setOnLongClickListener(longPress?.let { binding -> View.OnLongClickListener { dispatch(view, "longPress", binding); true } })
    if (press == null && view !is TextView) view.isClickable = false
  }

  private fun dispatch(view: View, event: String, binding: Map<*, *>) {
    val tag = view.tag as? GenUiTag ?: return
    @Suppress("UNCHECKED_CAST")
    onAction(GenUiAction(tag.id, event, binding["action"] as? String ?: return, (binding["params"] as? Map<String, Any?>) ?: emptyMap()))
  }

  private fun formatNumber(value: Any?): String = when (value) {
    null -> ""
    is Long -> value.toString()
    is Double -> if (Math.abs(value) >= 100) "%.0f".format(value) else "%.2f".format(value).trimEnd('0').trimEnd('.')
    else -> value.toString()
  }

  companion object {
    private const val DEFAULT_TEXT = 0xFFE5E5EA.toInt()
    private const val MUTED_TEXT = 0xFF8E8E93.toInt()
    private const val ACCENT = 0xFF0A84FF.toInt()
    private const val DIVIDER = 0x33FFFFFF

    /** Keys bound at creation so every default is applied once. */
    private val KEYS: Map<GenUiType, List<String>> = mapOf(
      GenUiType.Box to emptyList(), GenUiType.Row to listOf("gap"), GenUiType.Column to listOf("gap"), GenUiType.List to listOf("gap"),
      GenUiType.Text to listOf("text", "variant", "tone", "maxLines"), GenUiType.Badge to listOf("text", "tone"),
      GenUiType.Metric to listOf("label", "value", "tone"), GenUiType.Progress to listOf("value", "label", "tone"),
      GenUiType.Button to listOf("label", "variant", "disabled"), GenUiType.Divider to listOf("inset"),
    ).mapValues { (_, keys) -> keys + "testId" }
  }
}
