// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONObject

/**
 * What the current invocation is about (FM-2): the [FusionTarget] the quote label draws and the turn receives as
 * `invocationFusion`, and whether the user took it off with ×. One per process (AskPart), no Android.
 *
 * Two ways in:
 * - **Side key** (the page's AssistStructure): [begin] when the system hands Home the page (`FusionSeams.assist`),
 *   [facts] once a worker has read it. The target is FM-3's write-back field when `FusionInvocation.fieldResolver`
 *   names one, else the screen.
 * - **An entry part's intent** (FM-4's selection menu or share sheet): [overlay] with the target and cause it wrote.
 *
 * One-shot, like today's screenshot: [extra] answers only for the invocation the system names now (the caller passes
 * `SystemInvocation.latest`, which closing the bar clears; × marks the target [detached], and the gateway leaves the
 * target out of a message sent without its screenshot), so a target never rides on a later message sent from Home or
 * another conversation. [end] drops everything when the bar closes.
 */
class AskTargets {
  /** Where the current target came from. */
  enum class Source { SideKey, Intent }

  data class Current(
    val source: Source,
    val invocation: String?,
    val target: FusionTarget?,
    /** False while the page is still being read (side key), or when it was too big to read whole. */
    val complete: Boolean,
    val facts: FusionInvocation.AssistFacts?,
    val cause: FusionSurfaces.Cause,
    val detached: Boolean = false,
  )

  private val current = MutableStateFlow<Current?>(null)
  private val lock = ReentrantLock()
  private val changed = lock.newCondition()

  val state: StateFlow<Current?> get() = current

  /**
   * The system is handing Home a new side-key invocation's page (or the bar opened for it before the page came).
   * Anything earlier is dropped; the same invocation again keeps what it has (×, facts already read).
   */
  fun begin(invocation: String) = lock.withLock {
    val now = current.value
    if (now != null && now.source == Source.SideKey && now.invocation == invocation) return@withLock
    current.value = Current(Source.SideKey, invocation, null, complete = false, facts = null, cause = FusionSurfaces.Cause.UserKey)
    changed.signalAll()
  }

  /** The page of [invocation] was read; ignored when a newer invocation began meanwhile. */
  fun facts(invocation: String, read: AssistFactsReader.Read, resolveField: ((FusionInvocation.AssistFacts) -> FusionTarget.Field?)?) =
    lock.withLock {
      val now = current.value
      if (now == null || now.source != Source.SideKey || now.invocation != invocation || now.detached) return@withLock
      val f = read.facts
      val field = try { resolveField?.invoke(f) } catch (_: RuntimeException) { null }
      val target = field ?: FusionTarget.Screen(app = f.appName, title = f.windowTitle,
        chars = if (read.complete) f.visibleChars else 0, hasShot = !f.assistBlocked)
      current.value = now.copy(target = target, complete = read.complete, facts = f)
      changed.signalAll()
    }

  /** An entry part opened the bar for [target] with [cause] (`FusionTarget.read` / `cause` of its intent). */
  fun overlay(target: FusionTarget, cause: FusionSurfaces.Cause) = lock.withLock {
    current.value = Current(Source.Intent, null, target, complete = true, facts = null, cause = cause)
    changed.signalAll()
  }

  /** ×: this message goes without the target; the label disappears. */
  fun detach() = lock.withLock {
    current.value = current.value?.copy(detached = true, target = null)
    changed.signalAll()
  }

  /** The bar closed: nothing carries over. */
  fun end() = lock.withLock {
    current.value = null
    changed.signalAll()
  }

  /**
   * The `fusion` object for the gateway's `receive` of [invocation] (`FusionSeams.invocationExtra`, on the capture
   * thread): the target's JSON, or null when it is not this invocation's, was detached, or there is none. Waits up
   * to [waitMs] for the page to be read, since the capture handoff may run right after the page arrived.
   */
  fun extra(invocation: String?, waitMs: Long): JSONObject? {
    if (invocation == null) return null
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs.coerceAtLeast(0))
    lock.withLock {
      while (true) {
        val now = current.value ?: return null
        if (now.source != Source.SideKey || now.invocation != invocation || now.detached) return null
        if (now.target != null) return now.target.toJson()
        val left = deadline - System.nanoTime()
        if (left <= 0) return null
        changed.awaitNanos(left)
      }
    }
  }
}

/**
 * The quote label's two lines for a target (contract §3.3, frame a2): "App · title" and "window content · N chars" /
 * "window screenshot" / the field or selection line. Pure, so the copy rules test on the JVM; [Words] carries the
 * localized strings.
 */
object RefLabels {
  enum class Icon { Window, Pencil, At, Share, Close }

  data class Label(val icon: Icon, val title: String, val tag: String?, val sub: String)

  data class Words(
    val windowContent: (Int) -> String,
    val windowScreenshot: String,
    val currentScreen: String,
    val writable: String,
    val fieldAtCursor: String,
    val selectionChars: (Int) -> String,
    val shareCount: (Int) -> String,
  )

  /** Each half of the title line is cut to this many characters. */
  const val TITLE_PART = 24

  fun label(current: AskTargets.Current?, words: Words): Label? {
    if (current == null || current.detached) return null
    return when (val t = current.target) {
      null -> if (current.source == AskTargets.Source.SideKey) Label(Icon.Window, words.currentScreen, null, words.windowScreenshot) else null
      is FusionTarget.Screen -> Label(Icon.Window, titleLine(t.app, t.title, words.currentScreen), null,
        if (current.complete && current.facts?.assistBlocked != true) words.windowContent(t.chars) else words.windowScreenshot)
      is FusionTarget.Field -> Label(Icon.Pencil, titleLine(t.app, t.label.ifEmpty { t.title }, words.currentScreen),
        if (t.writable) words.writable else null, words.fieldAtCursor)
      is FusionTarget.Selection -> Label(Icon.At, titleLine(t.app, "", words.currentScreen), null,
        words.selectionChars(t.text.codePointCount(0, t.text.length)))
      is FusionTarget.Share -> Label(Icon.Share, titleLine(t.title, "", words.currentScreen), null,
        t.subtitle.ifEmpty { words.shareCount(t.count) })
    }
  }

  fun titleLine(app: String, title: String, fallback: String): String {
    val a = FusionTarget.clip(app.trim(), TITLE_PART)
    val b = FusionTarget.clip(title.trim(), TITLE_PART)
    return when {
      a.isEmpty() && b.isEmpty() -> fallback
      a.isEmpty() -> b
      b.isEmpty() || title.trim() == app.trim() -> a
      else -> "$a · $b"
    }
  }
}
