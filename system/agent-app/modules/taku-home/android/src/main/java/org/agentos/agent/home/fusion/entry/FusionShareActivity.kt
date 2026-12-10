// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import java.io.InputStream
import java.util.concurrent.Executors
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionSurfaces.Cause
import org.json.JSONObject

/**
 * The share-sheet entry (`ACTION_SEND` / `SEND_MULTIPLE`, FM-4, contract §3.5): the half-height card over the app the
 * user shared from, with three destinations. It is a translucent task of its own above that app; once a destination
 * is done the card closes and they are back where they were. If it fails, the card stays with the reason on its
 * notice line and the staged copies kept, so the user can try again (a retry skips what already went through).
 * Closing it any other way does nothing at all.
 *
 * Streams are copied in at once ([ShareIntake]), because the sender's read grant lasts only while this Activity lives;
 * the copies are handed to the broker (收藏) or the composer (问 Taku), and the staging directory is removed when the
 * card closes.
 */
class FusionShareActivity : ComponentActivity() {
  private val main = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "fusion-entry-share").apply { isDaemon = true } }
  private val model = mutableStateOf<ShareCardModel?>(null)
  private val note = mutableStateOf("")
  private val busy = mutableStateOf(false)
  /** Why the last destination failed (the card stays, its staged copies too, so the user can try again). */
  private val failure = mutableStateOf<String?>(null)
  /** 收藏 shows its tick before the card goes (only while FM-1's notch is absent). */
  private val saved = mutableStateOf(false)
  /** Items already in Saved and 问 Taku's progress: a retry does not redo them. Touched on [worker] only. */
  private val savedItems = mutableSetOf<Int>()
  private val askProgress = EntryDestinations.AskProgress()
  @Volatile private var result: ShareIntake.Result? = null
  private var sourcePackage: String? = null
  private var sourceLabel = ""
  private val surface = object : EntrySurface {
    override fun state(): JSONObject {
      val m = model.value
      return JSONObject().put("surface", "shareCard").put("reading", m?.reading != false).put("title", m?.title ?: "")
        .put("subtitle", m?.subtitle ?: "").put("kind", result?.target?.kind ?: JSONObject.NULL).put("count", result?.items?.size ?: 0)
        .put("notice", m?.notice ?: JSONObject.NULL).put("mac", m?.showMac == true).put("busy", busy.value)
        .put("failure", failure.value ?: JSONObject.NULL).put("saved", saved.value)
    }

    override fun act(action: String, args: JSONObject): JSONObject {
      when (action) {
        "dismiss" -> dismiss()
        "destination" -> {
          (args.opt("note") as? String)?.let { note.value = it.take(NOTE_MAX) }
          when (args.opt("to")) {
            "saved" -> save()
            "ask" -> ask()
            "mac" -> if (model.value?.showMac == true) mac() else throw org.agentos.agent.home.assistant.AssistantException("UNAVAILABLE", "Hand to Mac is not offered")
            else -> throw org.agentos.agent.home.assistant.AssistantException("INVALID_ARGUMENT", "to must be saved, ask or mac")
          }
        }
        else -> throw org.agentos.agent.home.assistant.AssistantException("INVALID_ARGUMENT", "Unknown entry action $action")
      }
      return JSONObject().put("accepted", action)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge(SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT), SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
    super.onCreate(savedInstanceState)
    window.isNavigationBarContrastEnforced = false
    // Locked: not offered. (Recreated after a rotation: the same intent and grant come back, and the streams are read
    // again; the first instance removed its staged copies in onDestroy.)
    if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) { finish(); return }
    sourcePackage = referrer?.takeIf { it.scheme == "android-app" }?.host?.takeIf { it != packageName }
    sourceLabel = sourcePackage?.let { pkg ->
      runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
    } ?: getString(R.string.fusion_entry_unknown_app)
    val input = readIntent(intent)
    model.value = ShareCardModel(EntryIcon.File, getString(R.string.fusion_entry_share_reading), sourceLabel, null, reading = true,
      canSave = false, showMac = false)
    val colors = EntryColors.resolve(this)
    val labels = ShareCardLabels(getString(R.string.fusion_entry_share_what), getString(R.string.fusion_entry_share_save),
      getString(R.string.fusion_entry_share_ask), getString(R.string.fusion_entry_share_mac), getString(R.string.fusion_entry_share_default))
    val scale = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    val reduced = FusionMotion.reduced(scale, ValueAnimator.areAnimatorsEnabled())
    // R1: the card appears only for the user's tap on Taku in the share sheet.
    FusionSurfaces.show(FusionSurfaces.Surface.ShareCard, Cause.UserShare) {
      setContent {
        BackHandler { dismiss() }
        model.value?.let { m ->
          ShareCardView(m, labels, colors, note.value, busy.value, reduced, failure.value, saved.value, onNote = { note.value = it.take(NOTE_MAX) },
            onSave = ::save, onAsk = ::ask, onMac = ::mac, onDismiss = ::dismiss)
        }
      }
    }
    EntrySurfaces.opened(surface)
    val app = applicationContext
    worker.execute {
      val read = ShareIntake.intake(input, app.cacheDir, ResolverOpener(app.contentResolver), sourceLabel)
      main.post {
        if (isDestroyed) { read.stage?.deleteRecursively(); return@post }
        result = read
        model.value = present(read)
      }
    }
  }

  private fun present(read: ShareIntake.Result): ShareCardModel {
    val target = read.target
    val icon = when (target.kind) {
      "link" -> EntryIcon.Link
      "text" -> EntryIcon.Text
      "image", "images" -> EntryIcon.Image
      else -> EntryIcon.File
    }
    val title = when (target.kind) {
      "images" -> getString(R.string.fusion_entry_share_images, target.count)
      "files" -> getString(R.string.fusion_entry_share_files, target.count)
      else -> target.title.ifEmpty { sourceLabel }
    }
    val notices = buildList {
      if (read.dropped > 0) add(getString(R.string.fusion_entry_share_first_ten))
      if (read.tooLarge > 0) add(getString(R.string.fusion_entry_share_skipped_large, read.tooLarge))
      if (read.unreadable > 0) add(getString(R.string.fusion_entry_share_skipped_unreadable, read.unreadable))
      if (read.empty) add(getString(R.string.fusion_entry_share_nothing))
    }
    val words = read.items.any { it !is ShareIntake.Item.File }
    return ShareCardModel(icon, title, target.subtitle, notices.joinToString(" · ").ifEmpty { null }, reading = false,
      canSave = !read.empty, showMac = words && EntryDestinations.macReady())
  }

  private fun save() {
    val read = result ?: return
    if (busy.value || read.empty) return
    busy.value = true
    failure.value = null
    val words = note.value
    worker.execute {
      val outcome = runCatching { EntryDestinations.saveShare(read.items, read.target.title.ifEmpty { null }, words, sourcePackage, sourceLabel, savedItems) }
      main.post {
        outcome.onSuccess { n ->
          hint(if (n > 1) getString(R.string.fusion_entry_saved_many_hint, n) else getString(R.string.fusion_entry_saved_hint))
          if (SelectionBarRules.ownTick(notchState())) {
            // busy stays true: the card ignores taps and onStop while the tick shows.
            saved.value = true
            main.postDelayed({ close() }, SelectionBarRules.SAVED_TICK_MS)
          } else close()
        }.onFailure { failed(saveFailureText(it)) }
      }
    }
  }

  private fun ask() {
    val read = result ?: return
    if (busy.value || read.empty) return
    busy.value = true
    failure.value = null
    val words = note.value
    val app = applicationContext
    worker.execute {
      val outcome = runCatching {
        val quote = read.items.firstNotNullOfOrNull {
          when (it) {
            is ShareIntake.Item.Link -> listOfNotNull(it.title, it.text ?: it.url).joinToString("\n")
            is ShareIntake.Item.Text -> it.text
            is ShareIntake.Item.File -> null
          }
        }?.let { EntryDestinations.Quote(it, "$sourceLabel · ${read.target.title}".take(120)) }
        EntryDestinations.ask(app, quote, read.items.filterIsInstance<ShareIntake.Item.File>(), words, read.target, Cause.UserShare, askProgress)
      }
      main.post {
        if (outcome.isSuccess) close() else failed(getString(R.string.fusion_entry_ask_failed_hint))
      }
    }
  }

  private fun mac() {
    val read = result ?: return
    if (busy.value || read.empty || model.value?.showMac != true) return
    busy.value = true
    failure.value = null
    val prompt = buildList {
      note.value.trim().takeIf { it.isNotEmpty() }?.let(::add)
      for (item in read.items) when (item) {
        is ShareIntake.Item.Link -> add(listOfNotNull(item.title, item.url).joinToString("\n"))
        is ShareIntake.Item.Text -> add(item.text)
        is ShareIntake.Item.File -> Unit
      }
    }.joinToString("\n\n")
    worker.execute {
      val outcome = runCatching { EntryDestinations.handToMac(prompt) }
      main.post {
        if (outcome.isSuccess) { hint(getString(R.string.fusion_entry_mac_hint)); close() }
        else failed(getString(R.string.fusion_entry_mac_failed_hint))
      }
    }
  }

  /** A destination failed: the card stays with the reason on its notice line, nothing is removed, the user may retry. */
  private fun failed(reason: String) {
    if (isFinishing || isDestroyed) return
    busy.value = false
    failure.value = getString(R.string.fusion_entry_failed_retry, reason)
  }

  private fun saveFailureText(error: Throwable): String = getString(when (SelectionBarRules.saveFailure(EntryDestinations.code(error))) {
    SelectionBarRules.SaveFailure.Full -> R.string.fusion_entry_saved_full_hint
    SelectionBarRules.SaveFailure.TooLarge -> R.string.fusion_entry_saved_too_large_hint
    SelectionBarRules.SaveFailure.Other -> R.string.fusion_entry_save_failed_hint
  })

  private fun notchState(): JSONObject? = try { FusionNotch.state() } catch (_: Exception) { null }

  /** Closing is not saving: nothing is kept, the staged copies go. Ignored while a destination is running. */
  private fun dismiss() {
    if (!busy.value) close()
  }

  private fun close() {
    if (!isFinishing) finish()
  }

  private fun hint(text: String, plain: Boolean = false) {
    try { FusionNotch.hint(text, Cause.UserActionResult, plain = plain) } catch (_: Exception) {}
  }

  override fun onStop() {
    super.onStop()
    // The card never waits behind other apps; a running destination finishes on its own thread first.
    if (!isChangingConfigurations && !busy.value) close()
  }

  override fun onDestroy() {
    EntrySurfaces.closed(surface)
    main.removeCallbacksAndMessages(null)
    val stage = result?.stage
    // After the destination's call returned (worker is single-threaded and runs it before this cleanup).
    worker.execute { stage?.deleteRecursively() }
    worker.shutdown()
    super.onDestroy()
  }

  private companion object {
    /** 「要它做什么」 is a short line (the store keeps notes ≤ 500 chars). */
    const val NOTE_MAX = 500
  }

  /** The intent as plain values for [ShareIntake]. */
  private fun readIntent(intent: Intent): ShareIntake.Input {
    val streams = ArrayList<ShareIntake.Stream>()
    val type = intent.type
    when (intent.action) {
      Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { streams += ShareIntake.Stream(it.toString(), type) }
      Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.forEach { streams += ShareIntake.Stream(it.toString(), type) }
    }
    if (streams.isEmpty()) intent.clipData?.let { clip ->
      for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { streams += ShareIntake.Stream(it.toString(), type) }
    }
    return ShareIntake.Input(intent.action.orEmpty(), type, intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
      intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: intent.getStringExtra(Intent.EXTRA_TITLE), streams)
  }

  /** [ShareIntake.Opener] over the ContentResolver; only `content:` URIs (a `file:` URI from another app is refused). */
  private class ResolverOpener(private val resolver: android.content.ContentResolver) : ShareIntake.Opener {
    override fun meta(uri: String): ShareIntake.Meta {
      val parsed = Uri.parse(uri)
      if (parsed.scheme != "content") return ShareIntake.Meta(null, null, null)
      var name: String? = null
      var size: Long? = null
      resolver.query(parsed, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
          val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          val s = c.getColumnIndex(OpenableColumns.SIZE)
          if (n >= 0 && !c.isNull(n)) name = c.getString(n)
          if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
        }
      }
      return ShareIntake.Meta(name, size, resolver.getType(parsed))
    }

    override fun open(uri: String): InputStream? {
      val parsed = Uri.parse(uri)
      if (parsed.scheme != "content") return null
      return resolver.openInputStream(parsed)
    }
  }
}
