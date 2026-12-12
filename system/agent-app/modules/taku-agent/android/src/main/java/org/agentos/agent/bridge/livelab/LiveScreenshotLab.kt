package org.agentos.agent.bridge.livelab

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** An owner-initiated Notebook picker on the signed livecap gateway. No screenshot is read on launch.
 * A draft is selectable text only. Never writes to Notebook, grants image access, inserts, or sends. */
internal class LiveScreenshotLab(private val context: Context) {
  private val card = LinearLayout(context)
  private val status = label("按需读取已收藏的截图，仅使用已核实的来源。")
  private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val draft = label("").apply {
    setTextIsSelectable(true)
    visibility = View.GONE
    isSaveEnabled = false
  }
  private var busy = false
  private var generation = 0L
  private var shownRoot: String? = null
  private var offsetShown = 0
  private var pendingRefresh = false

  /** Do not open the user's library until they ask. Rebind only an already-open page. */
  fun changed(revision: String) {
    if (!card.isAttachedToWindow || shownRoot == null || revision == shownRoot) return
    if (busy) pendingRefresh = true else load(offsetShown)
  }

  fun view(): View {
    card.orientation = LinearLayout.VERTICAL
    card.setPadding(dp(14), dp(14), dp(14), dp(14))
    card.background = GradientDrawable().apply { setColor(0xFF17171C.toInt()); cornerRadius = dp(20).toFloat() }
    card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      .apply { topMargin = dp(12) }
    card.addView(label("LiveOS · 截图带来源引用", true))
    card.addView(status)
    card.addView(button("选择 Notebook 截图") { load(0) })
    card.addView(rows)
    card.addView(draft)
    card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
      override fun onViewAttachedToWindow(v: View) = Unit
      override fun onViewDetachedFromWindow(v: View) {
        generation++
        busy = false
        shownRoot = null
        pendingRefresh = false
        rows.removeAllViews()
        clearDraft()
        status.text = "重新读取已收藏的截图。"
      }
    })
    return card
  }

  private fun clearDraft() {
    draft.text = ""
    draft.visibility = View.GONE
  }

  private fun perform(work: () -> JSONObject, show: (JSONObject) -> Unit) {
    if (busy) return
    busy = true
    val current = ++generation
    clearDraft()
    status.text = "正在核对来源与能力版本…"
    Thread({
      val result = runCatching(work)
      card.post {
        if (generation == current && card.isAttachedToWindow) {
          busy = false
          runCatching { show(result.getOrThrow()) }.onFailure { error ->
            val code = error.message?.takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) } ?: "SOURCE_UNAVAILABLE"
            status.text = when (code) {
              "STALE_TARGET", "SOURCE_EXPIRED", "REV_CONFLICT", "PLAN_STALE" -> "截图或版本已变化，请重新选择。"
              "CAPABILITY_NOT_FOUND", "CAPABILITY_DISABLED" -> "截图引用已停用或移除，请重新选择。"
              "SOURCE_PENDING" -> "来源核验中，暂时不能引用。"
              "SOURCE_NOT_FOUND", "SOURCE_UNVERIFIED" -> "没有可核实的原帖链接。"
              else -> "当前无法获取引用 · " + code
            }
          }
          if (pendingRefresh && !busy) {
            pendingRefresh = false
            load(offsetShown)
          }
        }
      }
    }, "livecap-screenshot").start()
  }

  private fun load(offset: Int) = perform({
    val root = LiveCapGateway.call(context, "status")
    val page = LiveCapGateway.call(context, "list", JSONObject()
      .put("type", "screenshot").put("offset", offset).put("limit", PAGE_SIZE))
    JSONObject().put("root", root).put("page", page)
  }) { showPage(it, offset) }

  private fun showPage(result: JSONObject, offset: Int) {
    val root = result.getJSONObject("root")
    shownRoot = root.getString("rootRev")
    offsetShown = offset
    val entry = root.getJSONObject("active").optJSONObject(CAP)
    val page = result.getJSONObject("page")
    val items = page.getJSONArray("items")
    val revision = entry?.optString("revId")
    val enabled = entry?.optBoolean("enabled") == true
    rows.removeAllViews()
    val compatible = entry == null || entry.optJSONObject("definition")?.optJSONObject("targets")?.optString("type") == "screenshot"
    if (!compatible) {
      status.text = "同名能力已用于其他对象，未覆盖。"
      return
    }
    val state = if (entry == null) "未安装" else if (enabled) "已启用" else "已停用"
    status.text = "截图引用 · " + state + if (items.length() == 0) "。当前没有可选截图。" else "。选择已核实来源以生成草稿。"
    rows.addView(button(when {
      entry == null -> "添加带来源引用"
      enabled -> "停用带来源引用"
      else -> "启用带来源引用"
    }) { toggle(root.getString("rootRev"), entry) })
    for (i in 0 until items.length()) {
      val item = items.getJSONObject(i)
      val title = item.optString("title").ifBlank { "未命名截图" }
      val action = when {
        item.optBoolean("citable") -> if (enabled) "生成草稿" else "来源已核实"
        item.optString("sourceResolution") == "pending" -> "核验中"
        item.optString("sourceResolution") == "not_found" -> "未找到来源"
        else -> "来源不可用"
      }
      val actionable = item.optBoolean("citable") && enabled && !revision.isNullOrBlank()
      val row = button(action + " · " + title.take(80)) { cite(item, revision.orEmpty()) }
      row.isEnabled = actionable
      row.alpha = if (actionable) 1f else 0.72f
      rows.addView(row)
    }
    if (offset > 0) rows.addView(button("上一页") { load((offset - PAGE_SIZE).coerceAtLeast(0)) })
    if (page.optBoolean("hasMore")) rows.addView(button("下一页") { load(offset + PAGE_SIZE) })
  }

  private fun toggle(rootRev: String, entry: JSONObject?) = perform({
    val write = JSONObject().put("requestId", UUID.randomUUID().toString()).put("expectedRootRev", rootRev)
    if (entry == null) {
      val definition = JSONObject().put("schema", "haipro.live-capability/1").put("capId", CAP).put("abi", 1)
        .put("targets", JSONObject().put("type", "screenshot").put("arity", 1))
        .put("steps", JSONArray().put(JSONObject().put("id", "view").put("kind", "project").put("show", "citation")))
      val plan = LiveCapGateway.call(context, "plan", JSONObject().put("requestId", UUID.randomUUID().toString())
        .put("expectedRootRev", rootRev).put("scope", "type").put("definition", definition))
      LiveCapGateway.call(context, "apply", write.put("planId", plan.getString("planId")).put("planDigest", plan.getString("planDigest")))
    } else {
      LiveCapGateway.call(context, if (entry.getBoolean("enabled")) "disable" else "enable", write.put("capId", CAP))
    }
  }) { load(0) }

  private fun cite(item: JSONObject, rev: String) = perform({
    val target = JSONObject().put("objectRef", item.getString("objectRef")).put("sourceRev", item.getString("sourceRev"))
    LiveCapGateway.call(context, "invoke", JSONObject().put("capId", CAP).put("revId", rev).put("targets", JSONArray().put(target)))
  }) { result ->
    check(result.get("inserted") == false && result.get("sent") == false) { "INVALID_RESPONSE" }
    draft.text = result.getJSONObject("draft").getString("text")
    draft.visibility = View.VISIBLE
    status.text = "引用草稿 · 未插入，未发送。长按下方文字可选择。"
  }

  private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
  private fun label(value: String, heading: Boolean = false) = TextView(context).apply {
    text = value
    textSize = if (heading) 16f else 14f
    if (heading) typeface = Typeface.DEFAULT_BOLD
    setTextColor(if (heading) 0xFFFFFFFF.toInt() else 0xDDFFFFFF.toInt())
    setPadding(0, dp(6), 0, dp(3))
  }
  private fun button(value: String, act: () -> Unit) = label(value).apply {
    gravity = Gravity.CENTER
    minHeight = dp(48)
    setPadding(dp(10), dp(10), dp(10), dp(10))
    isFocusable = true
    val shape = GradientDrawable().apply { setColor(0xFF2A2A31.toInt()); cornerRadius = dp(14).toFloat() }
    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      .apply { topMargin = dp(8) }
    setOnClickListener { act() }
  }

  private companion object {
    const val CAP = "screenshot.cite"
    const val PAGE_SIZE = 5
  }
}
