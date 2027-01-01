package org.agentos.agent.home.assistant

import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import org.agentos.agent.live.control.ScreenBox
import org.agentos.agent.live.control.UiNode
import kotlin.math.roundToInt

/**
 * Reads how the apps in front describe their screen. Only while a session shares that screen, and only what is visible
 * on it. What a password field holds is not even asked for.
 */
@RequiresApi(30)
internal class ScreenNodes private constructor(private val until: Long) {
  private var left = MOST_NODES
  private var cut = false

  private fun copy(node: AccessibilityNodeInfo, depth: Int): UiNode? {
    if (cut || --left < 0 || depth > DEEPEST || SystemClock.elapsedRealtime() > until) { cut = true; return null }
    // Nothing in an invisible branch can be seen either.
    if (!node.isVisibleToUser) return null
    val box = Rect().also(node::getBoundsInScreen)
    val hinting = node.isShowingHintText
    val text = if (node.isPassword) "" else node.text?.toString().orEmpty()
    return UiNode(
      box = ScreenBox(box.left, box.top, box.right, box.bottom),
      id = node.viewIdResourceName?.substringAfterLast('/').orEmpty(),
      text = if (hinting) "" else text,
      description = node.contentDescription?.toString().orEmpty(),
      hint = (if (hinting) text else node.hintText?.toString()).orEmpty(),
      state = node.stateDescription?.toString().orEmpty(),
      clickable = node.isClickable,
      checkable = node.isCheckable,
      checked = @Suppress("DEPRECATION") node.isChecked,
      editable = node.isEditable,
      focused = node.isFocused,
      password = node.isPassword,
      enabled = node.isEnabled,
      selected = node.isSelected,
      slider = slider(node),
      children = (0 until node.childCount).mapNotNull { at ->
        val child = if (Build.VERSION.SDK_INT >= 33) node.getChild(at, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID) else node.getChild(at)
        child?.let { copy(it, depth + 1) }
      },
    )
  }

  private fun slider(node: AccessibilityNodeInfo): Int? {
    val range = node.rangeInfo?.takeIf { it.max > it.min } ?: return null
    if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS !in node.actionList) return null
    return ((range.current - range.min) * 100 / (range.max - range.min)).roundToInt().coerceIn(0, 100)
  }

  companion object {
    private const val MOST_NODES = 1_200
    private const val DEEPEST = 60

    /**
     * The app windows from the top one down, or null when they did not answer [until] then, since boot: half a screen would
     * look like a change. Not on the main thread, since each step asks the app and waits for it.
     */
    fun read(windows: List<AccessibilityWindowInfo>, until: Long): List<UiNode>? {
      val reader = ScreenNodes(until)
      val found = windows
        .filter { it.displayId == Display.DEFAULT_DISPLAY }
        .sortedByDescending { it.layer }
        .mapNotNull { window ->
          // The keyboard only hides what is behind it. Nobody has to aim at its keys.
          if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
            val keys = Region().also(window::getRegionInScreen).bounds
            return@mapNotNull UiNode(ScreenBox(keys.left, keys.top, keys.right, keys.bottom))
          }
          if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
          val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID) else window.root
          root?.takeUnless { ScreenAccess.protectedWindow(it.packageName?.toString()) }?.let { reader.copy(it, 0) }
        }
      return found.takeUnless { reader.cut || it.isEmpty() }
    }
  }
}
