// SPDX-License-Identifier: Apache-2.0
package org.agentos.regiontest

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.agentos.agent.bridge.genui.*
import org.json.JSONArray
import org.json.JSONObject

/** Exercise the real AST codec, store, renderer and Android adapter in an isolated hardware window. */
class RegionProbe : Activity() {
  private class Region(ctx: Context) : FrameLayout(ctx) {
    var measures = 0
    var layouts = 0
    var draws = 0
    var attaches = 0
    override fun onMeasure(w: Int, h: Int) { measures++; super.onMeasure(w, h) }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
      layouts++; super.onLayout(changed, l, t, r, b)
    }
    override fun dispatchDraw(canvas: Canvas) { draws++; super.dispatchDraw(canvas) }
    override fun onAttachedToWindow() { attaches++; super.onAttachedToWindow() }
    fun reset() { measures = 0; layouts = 0; draws = 0 }
    fun counts() = listOf(measures, layouts, draws)
  }

  private val store = GenUiAstStore()
  private lateinit var renderer: GenUiNativeRenderer<View>
  private lateinit var a: Region
  private lateinit var b: Region
  private lateinit var editor: EditText
  private lateinit var kept: View
  private var lastAction = ""
  private val handler = Handler(Looper.getMainLooper())
  private val report = JSONObject()
  private var failures = 0
  private var rootMounts = 0

  private fun bind(name: String) = mapOf("on" to mapOf("press" to mapOf("action" to name)))
  private fun commit(vararg ops: GenUiOp) {
    val n = store.snapshot.revision
    store.commit(GenUiAstCodec.encode(GenUiFrame(n, n + 1, ops.toList())))
  }
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    a = Region(this); b = Region(this)
    val parent = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL; setPadding(48, 180, 48, 40)
      setBackgroundColor(Color.WHITE)
    }
    editor = EditText(this).apply {
      setText("retain input"); showSoftInputOnFocus = false; isCursorVisible = false
      setSingleLine(); setTextColor(Color.BLACK)
    }
    b.addView(editor)
    val width = ViewGroup.LayoutParams.MATCH_PARENT
    parent.addView(a, width, 700)
    parent.addView(b, width, 220)
    setContentView(parent)
    editor.requestFocus(); editor.setSelection(2, 7)
    renderer = GenUiNativeRenderer(AndroidGenUiViewAdapter(this, a) { lastAction = it.action })
    renderer.attach(store)
    commit(GenUiOp.SetRoot("group"),
      GenUiOp.Upsert("group", GenUiType.Column, mapOf("gap" to 8L), listOf("a","b","c")),
      GenUiOp.Upsert("a", GenUiType.Text, mapOf("text" to "Local update","tone" to "#163055") + bind("old"), emptyList()),
      GenUiOp.Upsert("b", GenUiType.Text, mapOf("text" to "row two","tone" to "#526273"), emptyList()),
      GenUiOp.Upsert("c", GenUiType.Text, mapOf("text" to "row three","tone" to "#526273"), emptyList()))
    rootMounts = renderer.mounts
    kept = checkNotNull(renderer.viewOf("a"))
    kept.performClick()
    check(lastAction == "old")
    handler.postDelayed({ check(a.isHardwareAccelerated); copy { step(0, it) } }, 900)
  }

  private fun copy(block: (Bitmap) -> Unit) {
    val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
    PixelCopy.request(window, bitmap, { code ->
      check(code == PixelCopy.SUCCESS) { "copy failure: $code" }
      block(bitmap)
    },handler)
  }

  private fun delta(old: Bitmap, new: Bitmap, v: View): Int {
    val xy = IntArray(2).also { v.getLocationInWindow(it) }
    val x = xy[0]; val y = xy[1]
    val left = IntArray(v.width); val right = IntArray(v.width)
    var changed = 0
    for (row in y until y + v.height) {
      old.getPixels(left,0,v.width,x,row,v.width,1)
      new.getPixels(right,0,v.width,x,row,v.width,1)
      for (col in left.indices) if (left[col] != right[col]) changed++
    }
    return changed
  }

  private fun step(index: Int, previous: Bitmap) {
    if (index == 5) {
      previous.recycle()
      Log.i("RegionProbe",report.put("failures", failures).toString())
      finish()
      return
    }
    a.reset(); b.reset()
    val ids = listOf("a","b","c")
    val views = ids.map { checkNotNull(renderer.viewOf(it)) }
    val name = listOf("action","color","repeat","append","gap")[index]
    when (index) {
      0 -> commit(GenUiOp.PatchProps("a",bind("new"), emptyList()))
      1,2 -> commit(GenUiOp.PatchProps("a",mapOf("tone" to "#c44117"), emptyList()))
      3 -> commit(
        GenUiOp.Upsert("d",GenUiType.Text,mapOf("text" to "row four","tone" to "#526273"),emptyList()),
        GenUiOp.Reorder("group",ids+"d"))
      4 -> commit(GenUiOp.PatchProps("group",mapOf("gap" to 12L),emptyList()))
    }
    val requested = views.map { it.isLayoutRequested }
    handler.postDelayed({ copy { next ->
      val changed = delta(previous,next,a)
      val neighbor = delta(previous,next,b)
      val stable = views.indices.all { views[it] === renderer.viewOf(ids[it]) }
      val continuous = editor.hasFocus() && editor.text.toString() == "retain input" &&
        editor.selectionStart == 2 && editor.selectionEnd == 7 && b.attaches == 1
      val untouched = b.counts().all { it == 0 } && neighbor == 0
      val local = when (index) {
        0,2 -> changed == 0 && a.counts().all { it == 0 }
        1 -> changed > 0 && changed == delta(previous,next,kept) && a.layouts == 0 && a.measures == 0
        3 -> changed > 0 && requested.none { it }
        else -> changed > 0 && requested == listOf(false,true,true)
      }
      if(index == 0)kept.performClick()
      val ok = stable && continuous && untouched && local && renderer.mounts == rootMounts && lastAction == "new"
      if (!ok) failures++
      report.put(name,JSONObject().put("A",JSONArray(a.counts())).put("B",JSONArray(b.counts()))
        .put("layoutRequests",JSONArray(requested)).put("changedPixels",JSONArray(listOf(changed,neighbor)))
        .put("stable",stable).put("input",continuous).put("action",lastAction)
        .put("remounts",renderer.mounts-rootMounts).put("ok",ok))
      previous.recycle();step(index+1,next)
    }},220)
  }
}
