// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import android.app.assist.AssistStructure
import android.text.InputType
import android.view.View
import org.agentos.agent.home.fusion.core.FusionInvocation

/**
 * Reads the page's `AssistStructure` into [FusionInvocation.AssistFacts] (FM-2): the app, the window title, how much
 * visible text the page has, whether it blocks assist, and the focused editable node (FM-3 decides from it whether
 * write-back is offered). It is programmed against the small [Node] / [Window] interfaces so the JVM tests feed it
 * fake structures; [AndroidWindow] adapts the real one.
 *
 * Bounds: at most [NODE_LIMIT] nodes and [DEPTH_LIMIT] levels are visited, iteratively (no recursion). A page past
 * either limit is [Read.complete] = false: the quote label then says "window screenshot" instead of a character count
 * it could not finish. It runs on a worker thread, never the UI thread (AskPart).
 */
object AssistFactsReader {
  const val NODE_LIMIT = 2048
  const val DEPTH_LIMIT = 96

  interface Node {
    val text: CharSequence?
    val visible: Boolean
    val focused: Boolean
    val inputType: Int
    val className: String?
    val idEntry: String?
    val hint: CharSequence?
    val contentDescription: CharSequence?
    /** The HTML tag of a WebView node (`input`, `textarea`, …), lower case; null for native views. */
    val htmlTag: String?
    /** The HTML `type` attribute of a WebView input (`password`, `search`, …), lower case. */
    val htmlType: String?
    val contentEditable: Boolean
    val assistBlocked: Boolean
    val childCount: Int
    fun child(index: Int): Node?
  }

  interface Window {
    val title: CharSequence?
    val root: Node?
  }

  /** The facts, and whether the whole structure was read (false: over a limit, or no structure at all). */
  data class Read(val facts: FusionInvocation.AssistFacts, val complete: Boolean, val nodes: Int)

  fun read(appName: String, packageName: String, windows: List<Window>?): Read {
    if (windows == null || windows.isEmpty()) {
      return Read(FusionInvocation.AssistFacts(appName, packageName, "", 0, false, null), complete = false, nodes = 0)
    }
    var chars = 0
    var nodes = 0
    var complete = true
    var blocked = false
    var focused: FusionInvocation.EditableNode? = null
    var titleNode: String? = null
    val stack = ArrayDeque<Pair<Node, Int>>()
    outer@ for (window in windows) {
      val root = window.root ?: continue
      if (root.assistBlocked) blocked = true
      stack.clear()
      stack.addLast(root to 0)
      while (stack.isNotEmpty()) {
        val (node, depth) = stack.removeLast()
        if (++nodes > NODE_LIMIT) { complete = false; nodes = NODE_LIMIT; break@outer }
        if (!node.visible) continue
        if (node.assistBlocked) blocked = true
        val password = isPassword(node)
        val text = node.text
        if (!password && text != null && text.isNotEmpty()) {
          chars += Character.codePointCount(text, 0, text.length)
          if (titleNode == null && node.idEntry?.contains("title", ignoreCase = true) == true) titleNode = text.toString().trim()
        }
        if (focused == null && node.focused && isEditable(node)) focused = editable(node, password)
        if (depth >= DEPTH_LIMIT) { if (node.childCount > 0) complete = false; continue }
        // Children pushed in reverse so they are visited in document order.
        for (i in node.childCount - 1 downTo 0) node.child(i)?.let { stack.addLast(it to depth + 1) }
      }
    }
    val title = windowTitle(windows.firstOrNull()?.title?.toString(), packageName, titleNode)
    return Read(FusionInvocation.AssistFacts(appName, packageName, title, chars, blocked, focused), complete, nodes)
  }

  /**
   * The page title: the window's own title unless it is only a component or package name (most app windows are
   * titled `com.app/.Activity`), then the first visible text of a view whose id names a title (toolbar titles,
   * chat names), else empty.
   */
  fun windowTitle(windowTitle: String?, packageName: String, titleNode: String?): String {
    val t = windowTitle?.trim().orEmpty()
    val technical = t.isEmpty() || t.contains('/') || t == packageName || Regex("[a-z][a-z0-9_]*(\\.[a-zA-Z0-9_$]+)+").matches(t)
    return if (!technical) t else titleNode?.takeIf { it.isNotEmpty() }.orEmpty()
  }

  fun isEditable(node: Node): Boolean =
    node.contentEditable || node.htmlTag == "textarea" || (node.htmlTag == "input" && node.htmlType !in NON_TEXT_INPUTS) ||
      node.className?.let { it.endsWith("EditText") || it.endsWith("TextField") } == true ||
      (node.inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_NULL

  fun isPassword(node: Node): Boolean {
    if (node.htmlType == "password") return true
    val cls = node.inputType and InputType.TYPE_MASK_CLASS
    val variation = node.inputType and InputType.TYPE_MASK_VARIATION
    return (cls == InputType.TYPE_CLASS_TEXT && variation in PASSWORD_TEXT) ||
      (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
  }

  private fun editable(node: Node, password: Boolean) = FusionInvocation.EditableNode(
    label = (node.hint ?: node.contentDescription ?: node.idEntry ?: "").toString().trim().take(120),
    inputType = node.inputType,
    idHint = node.idEntry.orEmpty().take(120),
    password = password,
    webEditor = node.htmlTag != null || node.contentEditable,
    textLength = node.text?.let { Character.codePointCount(it, 0, it.length) } ?: 0,
  )

  private val PASSWORD_TEXT = setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
  private val NON_TEXT_INPUTS = setOf("checkbox", "radio", "button", "submit", "reset", "file", "image", "range", "color", "hidden")
}

/** The real structure's window, for [AssistFactsReader.read]. */
internal class AndroidWindow(private val window: AssistStructure.WindowNode) : AssistFactsReader.Window {
  override val title: CharSequence? get() = window.title
  override val root: AssistFactsReader.Node? get() = window.rootViewNode?.let(::AndroidNode)

  companion object {
    fun all(structure: AssistStructure): List<AssistFactsReader.Window> =
      (0 until structure.windowNodeCount).map { AndroidWindow(structure.getWindowNodeAt(it)) }
  }
}

private class AndroidNode(private val node: AssistStructure.ViewNode) : AssistFactsReader.Node {
  private val html get() = node.htmlInfo
  override val text: CharSequence? get() = node.text
  override val visible: Boolean get() = node.visibility == View.VISIBLE
  override val focused: Boolean get() = node.isFocused
  override val inputType: Int get() = node.inputType
  override val className: String? get() = node.className
  override val idEntry: String? get() = node.idEntry
  override val hint: CharSequence? get() = node.hint
  override val contentDescription: CharSequence? get() = node.contentDescription
  override val htmlTag: String? get() = html?.tag?.lowercase()
  override val htmlType: String? get() = html?.attributes?.firstOrNull { it.first.equals("type", true) }?.second?.lowercase()
  override val contentEditable: Boolean
    get() = html?.attributes?.any { it.first.equals("contenteditable", true) && !it.second.equals("false", true) } == true
  override val assistBlocked: Boolean get() = node.isAssistBlocked
  override val childCount: Int get() = node.childCount
  override fun child(index: Int): AssistFactsReader.Node? = node.getChildAt(index)?.let(::AndroidNode)
}
