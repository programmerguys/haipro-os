// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.util.concurrent.Executors
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionSurfaces.Cause
import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONObject

/**
 * The text-menu entry 「Taku」 (`ACTION_PROCESS_TEXT`, FM-4, contract §3.5): a 42 dp black bar on the right edge with
 * 收藏, 翻译 and 问 Taku. Read only: it never calls `setResult`, so the user's selection is never rewritten.
 *
 * The window is only the bar (plus a margin for its shadow), not focusable and not touch-modal: the app underneath
 * keeps its focus, its keyboard and the touches outside the bar, and a touch outside closes the bar
 * (`WATCH_OUTSIDE_TOUCH`). Back, 8 s without a touch, or leaving also close it. Nothing runs until a button is tapped.
 * 翻译 turns the window into the translation card at the top of the screen.
 */
class FusionProcessTextActivity : ComponentActivity() {
  private val main = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "fusion-entry-text").apply { isDaemon = true } }
  private val idle = Runnable { finish() }
  private var selection: SelectionBarRules.Selection? = null
  private var sourcePackage: String? = null
  private var sourceLabel: String = ""
  private val busy = mutableStateOf<SelectionBarRules.Action?>(null)
  private val ticked = mutableStateOf<SelectionBarRules.Action?>(null)
  /** The translation card's own line: why saving the translation failed (the card stays, the user may retry). */
  private val cardNotice = mutableStateOf<String?>(null)
  private val cardSaved = mutableStateOf(false)
  /** Null while on the bar; "" while the translation runs; the translation once it is back. */
  private val card = mutableStateOf<String?>(null)
  private var translateRequest: String? = null
  private val surface = object : EntrySurface {
    override fun state(): JSONObject = JSONObject().put("surface", if (card.value == null) "selectionBar" else "translationCard")
      .put("sourcePackage", sourcePackage ?: JSONObject.NULL).put("sourceLabel", sourceLabel)
      .put("chars", selection?.codePoints ?: 0).put("cut", selection?.cut == true).put("readOnly", selection?.readOnly == true)
      .put("busy", busy.value?.name?.lowercase() ?: JSONObject.NULL).put("translation", card.value?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)

    override fun act(action: String, args: JSONObject): JSONObject {
      when (action) {
        "dismiss" -> finish()
        "save" -> tap(SelectionBarRules.Action.Save)
        "translate" -> tap(SelectionBarRules.Action.Translate)
        "ask" -> tap(SelectionBarRules.Action.Ask)
        "copy" -> copyTranslation()
        "saveTranslation" -> saveTranslation()
        "expand" -> expandTranslation()
        else -> throw org.agentos.agent.home.assistant.AssistantException("INVALID_ARGUMENT", "Unknown entry action $action")
      }
      return JSONObject().put("accepted", action)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    overridePendingTransition(0, 0)
    val picked = SelectionBarRules.intake(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT),
      intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false))
    if (picked == null || getSystemService(KeyguardManager::class.java).isKeyguardLocked) { finish(); return }
    selection = picked
    sourcePackage = referrer?.takeIf { it.scheme == "android-app" }?.host?.takeIf { it != packageName }
    sourceLabel = sourcePackage?.let { pkg ->
      runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
    } ?: getString(R.string.fusion_entry_unknown_app)
    barWindow()
    val reduced = reducedMotion()
    val labels = mapOf(
      SelectionBarRules.Action.Save to getString(R.string.fusion_entry_save),
      SelectionBarRules.Action.Translate to getString(R.string.fusion_entry_translate),
      SelectionBarRules.Action.Ask to getString(R.string.fusion_entry_ask),
    )
    val dark = EntryColors.resolve(this).dark
    val maxCard = (resources.displayMetrics.heightPixels / resources.displayMetrics.density / 3f).dp
    // R1: the bar (and the card that replaces it) is drawn inside this window only for the user's text-menu tap.
    FusionSurfaces.show(FusionSurfaces.Surface.SelectionBar, Cause.UserSelectionMenu) {
      setContent {
        val translation = card.value
        val dismiss = remember { MutableInteractionSource() }
        if (translation == null) {
          // A tap on the shadow margin (inside the window, off the bar) closes, like a tap outside the window.
          Box(Modifier.clickable(interactionSource = dismiss, indication = null) { finish() }
            .padding(start = SHADOW_SIDE, end = SHADOW_SIDE, top = SHADOW_TOP, bottom = SHADOW_BOTTOM)) {
            SelectionBarView(labels, busy.value, ticked.value, dark, reduced, ::tap)
          }
        } else {
          Box(Modifier.padding(top = 8.dp, bottom = 8.dp)) {
            TranslationCard(getString(R.string.fusion_entry_translate_band), translation.ifEmpty { null },
              getString(R.string.fusion_entry_copy_translation), getString(R.string.fusion_entry_save),
              getString(R.string.fusion_entry_expand), maxCard, reduced, dark, cardSaved.value, cardNotice.value,
              busy.value != null, onCopy = ::copyTranslation, onSave = ::saveTranslation, onExpand = ::expandTranslation)
          }
        }
      }
    }
    EntrySurfaces.opened(surface)
    touched(SelectionBarRules.IDLE_MS)
  }

  /** Right edge, top at 35 % of the screen; not focusable, not touch-modal, told about outside touches. */
  private fun barWindow() {
    val d = resources.displayMetrics.density
    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    window.setWindowAnimations(0)
    window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
      WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
      WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    window.setFormat(PixelFormat.TRANSLUCENT)
    val screen = windowManager.currentWindowMetrics.bounds
    window.attributes = window.attributes.apply {
      gravity = Gravity.TOP or Gravity.END
      width = ViewGroup.LayoutParams.WRAP_CONTENT
      height = ViewGroup.LayoutParams.WRAP_CONTENT
      x = Math.round((5f - SHADOW_SIDE.value) * d)
      y = SelectionBarRules.barTop(screen.height()) - Math.round(SHADOW_TOP.value * d)
      layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
  }

  /** Full width at the top, for the translation card. Still not focusable: the app keeps its keyboard. */
  private fun cardWindow() {
    window.attributes = window.attributes.apply {
      gravity = Gravity.TOP
      width = ViewGroup.LayoutParams.MATCH_PARENT
      height = ViewGroup.LayoutParams.WRAP_CONTENT
      x = 0
      y = 0
    }
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    // Checked before the views see it: Compose may consume ACTION_OUTSIDE without reaching onTouchEvent.
    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) { finish(); return true }
    if (event.actionMasked == MotionEvent.ACTION_DOWN) touched(if (card.value == null) SelectionBarRules.IDLE_MS else SelectionBarRules.CARD_IDLE_MS)
    return super.dispatchTouchEvent(event)
  }

  @Deprecated("Back closes the bar")
  override fun onBackPressed() { finish() }

  private fun touched(ms: Long) {
    main.removeCallbacks(idle)
    if (busy.value == null) main.postDelayed(idle, ms)
  }

  private fun tap(action: SelectionBarRules.Action) {
    val picked = selection ?: return
    if (busy.value != null || isFinishing) return
    busy.value = action
    main.removeCallbacks(idle)
    when (action) {
      SelectionBarRules.Action.Save -> worker.execute {
        val outcome = runCatching { EntryDestinations.saveSelection(picked.text, picked.cut, sourcePackage, sourceLabel) }
        main.post {
          val error = outcome.exceptionOrNull()
          if (error == null) {
            hint(getString(R.string.fusion_entry_saved_hint))
            // The bar's own tick only until FM-1's notch can say it; then the hint alone.
            if (SelectionBarRules.ownTick(notchState())) {
              busy.value = null
              ticked.value = SelectionBarRules.Action.Save
              main.postDelayed({ finish() }, SelectionBarRules.SAVED_TICK_MS)
            } else finish()
          } else {
            hint(saveFailureText(error), plain = true)
            finish()
          }
        }
      }
      SelectionBarRules.Action.Translate -> {
        val request = "tr-" + UUID.randomUUID().toString().take(12)
        translateRequest = request
        // R1: the reply card (here, in this window) for the user's own text-menu request.
        FusionSurfaces.show(FusionSurfaces.Surface.ReplyCard, Cause.UserSelectionMenu) {
          card.value = ""
          cardWindow()
        }
        val prompt = runCatching { FusionHost.policy.params(FusionPolicy.ENTRY_PARAMS).text("translatePrompt") }.getOrNull()
        worker.execute {
          val outcome = runCatching { EntryDestinations.translate(picked.text, prompt, request) }
          main.post {
            if (isFinishing || isDestroyed) return@post
            translateRequest = null
            busy.value = null
            outcome.onSuccess { card.value = it; touched(SelectionBarRules.CARD_IDLE_MS) }
              .onFailure {
                if (EntryDestinations.code(it) != "ENTRY_CANCELLED") hint(getString(R.string.fusion_entry_translate_failed_hint), plain = true)
                finish()
              }
          }
        }
      }
      SelectionBarRules.Action.Ask -> ask(picked.text, quoteTitle(picked))
    }
  }

  private fun quoteTitle(picked: SelectionBarRules.Selection): String {
    val title = getString(R.string.fusion_entry_selection_title, sourceLabel)
    return if (picked.quoteCut) "$title · ${getString(R.string.fusion_entry_selection_cut)}" else title
  }

  /** 问 Taku: the selection (or the original with its translation) as this message's quote, then the text entry. */
  private fun ask(quote: String, title: String) {
    val picked = selection ?: return
    val target = FusionTarget.Selection(sourceLabel, picked.text, picked.readOnly)
    val app = applicationContext
    worker.execute {
      val outcome = runCatching {
        EntryDestinations.ask(app, EntryDestinations.Quote(quote, title), emptyList(), null, target, Cause.UserSelectionMenu)
      }
      main.post {
        outcome.exceptionOrNull()?.let { hint(getString(R.string.fusion_entry_ask_failed_hint), plain = true) }
        finish()
      }
    }
  }

  private fun copyTranslation() {
    val text = card.value?.takeIf { it.isNotEmpty() } ?: return
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.fusion_entry_translate), text))
    hint(getString(R.string.fusion_entry_copied_hint))
    finish()
  }

  private fun saveTranslation() {
    val text = card.value?.takeIf { it.isNotEmpty() } ?: return
    val original = selection?.text.orEmpty()
    if (busy.value != null || cardSaved.value) return
    busy.value = SelectionBarRules.Action.Save
    cardNotice.value = null
    main.removeCallbacks(idle)
    worker.execute {
      // The translation first (title, preview), the original after it: both searchable, nothing in the short note.
      val outcome = runCatching {
        EntryDestinations.call("saved/add", JSONObject().put("kind", "text").put("text", "$text\n\n— $original".take(20_000))
          .put("sourceLabel", sourceLabel).apply { sourcePackage?.let { put("sourcePackage", it) } })
      }
      main.post {
        if (isFinishing || isDestroyed) return@post
        val error = outcome.exceptionOrNull()
        busy.value = null
        if (error == null) {
          hint(getString(R.string.fusion_entry_saved_hint))
          if (SelectionBarRules.ownTick(notchState())) {
            cardSaved.value = true
            main.postDelayed({ finish() }, SelectionBarRules.SAVED_TICK_MS)
          } else finish()
        } else {
          // The card stays with the reason under its chips; copy, save again or 展开 still work.
          cardNotice.value = getString(R.string.fusion_entry_failed_retry, saveFailureText(error))
          touched(SelectionBarRules.CARD_IDLE_MS)
        }
      }
    }
  }

  /** 展开: only now does it become a conversation draft: the original and the translation as the quote. */
  private fun expandTranslation() {
    val text = card.value?.takeIf { it.isNotEmpty() } ?: return
    val picked = selection ?: return
    if (busy.value != null) return
    busy.value = SelectionBarRules.Action.Ask
    ask(picked.text + "\n\n" + text, getString(R.string.fusion_entry_translate_band))
  }

  private fun saveFailureText(error: Throwable): String = getString(when (SelectionBarRules.saveFailure(EntryDestinations.code(error))) {
    SelectionBarRules.SaveFailure.Full -> R.string.fusion_entry_saved_full_hint
    SelectionBarRules.SaveFailure.TooLarge -> R.string.fusion_entry_saved_too_large_hint
    SelectionBarRules.SaveFailure.Other -> R.string.fusion_entry_save_failed_hint
  })

  private fun notchState(): JSONObject? = try { FusionNotch.state() } catch (_: Exception) { null }

  private fun hint(text: String, plain: Boolean = false) {
    try { FusionNotch.hint(text, Cause.UserActionResult, plain = plain) } catch (_: Exception) {}
  }

  private fun reducedMotion(): Boolean {
    val scale = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    return org.agentos.agent.home.fusion.core.FusionMotion.reduced(scale, ValueAnimator.areAnimatorsEnabled())
  }

  override fun onStop() {
    super.onStop()
    // Leaving (home, recents, another app on top) closes the bar: it never waits in the background.
    if (!isChangingConfigurations) finish()
  }

  override fun onDestroy() {
    main.removeCallbacksAndMessages(null)
    translateRequest?.let { request -> Thread { EntryDestinations.cancelTranslate(request) }.apply { isDaemon = true }.start() }
    EntrySurfaces.closed(surface)
    worker.shutdown()
    super.onDestroy()
  }

  override fun finish() {
    super.finish()
    overridePendingTransition(0, 0)
  }

  private companion object {
    val SHADOW_SIDE = 8.dp
    val SHADOW_TOP = 4.dp
    val SHADOW_BOTTOM = 24.dp
  }
}
