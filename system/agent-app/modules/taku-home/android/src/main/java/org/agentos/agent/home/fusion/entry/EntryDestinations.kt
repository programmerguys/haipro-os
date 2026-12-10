// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.AssistantOverlayActivity
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.HomeComposer
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONObject

/**
 * The three places a selection or a share can go (contract §3.5): 收藏 (`fusion/saved/add`), 问 Taku (the text
 * entry with a quote and attachments on the draft it will send), 交给 Mac (`fusion/fleet/handoff`, FM-6B's; only
 * offered while the snapshot says `fleet.ready`). Blocking calls: run them on a worker thread.
 */
object EntryDestinations {
  /** Swappable for JVM tests: one `fusion` operation through the gateway. */
  @Volatile internal var call: (String, JSONObject) -> JSONObject = { operation, args -> FusionHost.call(operation, args) }

  /** The broker's error code of a failed call (the gateway's message carries it), or null. */
  fun code(error: Throwable): String? = (error as? org.agentos.agent.home.assistant.GatewayException)?.code ?: error.message

  /** Saves selected text. Returns `{item, duplicate}`. */
  fun saveSelection(text: String, cut: Boolean, sourcePackage: String?, sourceLabel: String?): JSONObject {
    val args = JSONObject().put("kind", "text").put("text", text)
    if (cut) args.put("cut", true)
    sourcePackage?.let { args.put("sourcePackage", it) }
    sourceLabel?.let { args.put("sourceLabel", it) }
    return call("saved/add", args)
  }

  /** The `saved/add` arguments for one share item; [note] is what the user typed in 「要它做什么」. */
  fun saveArgs(item: ShareIntake.Item, title: String?, note: String?, sourcePackage: String?, sourceLabel: String?): JSONObject {
    val args = when (item) {
      is ShareIntake.Item.Text -> JSONObject().put("kind", "text").put("text", item.text)
      is ShareIntake.Item.Link -> JSONObject().put("kind", "link").put("url", item.url).apply {
        item.text?.let { put("text", it) }
        (item.title ?: title)?.let { put("title", it) }
      }
      is ShareIntake.Item.File -> JSONObject().put("kind", item.kind).put("path", item.path).put("mime", item.mime)
        .put("name", item.name.substringAfter('-'))
    }
    note?.trim()?.takeIf { it.isNotEmpty() }?.let { args.put("note", it.take(500)) }
    sourcePackage?.let { args.put("sourcePackage", it) }
    sourceLabel?.let { args.put("sourceLabel", it) }
    return args
  }

  /**
   * Saves every share item; returns how many were stored (duplicates count: they are in Saved). First error is thrown.
   * [done] holds the indices already stored: a retry after a failure skips them (their staged copies were consumed).
   */
  fun saveShare(items: List<ShareIntake.Item>, title: String?, note: String?, sourcePackage: String?, sourceLabel: String?,
    done: MutableSet<Int> = mutableSetOf()): Int {
    for ((index, item) in items.withIndex()) {
      if (index in done) continue
      call("saved/add", saveArgs(item, title, note, sourcePackage, sourceLabel))
      done += index
    }
    return done.size
  }

  /** How far a 问 Taku got, so a retry after a failure does not attach a file or append the note twice. */
  class AskProgress {
    var quoted = false
    val attached = mutableSetOf<Int>()
    var noted = false
  }

  /** One-shot translation of selected text (no conversation). [requestId] lets the bar cancel it when it closes. */
  fun translate(text: String, prompt: String?, requestId: String): String {
    val args = JSONObject().put("kind", "translate").put("text", text).put("requestId", requestId)
    prompt?.takeIf { it.isNotBlank() }?.let { args.put("prompt", it) }
    return call("entry/oneshot", args).getString("result")
  }

  fun cancelTranslate(requestId: String) {
    try { call("entry/oneshot", JSONObject().put("kind", "cancel").put("requestId", requestId)) } catch (_: Exception) {}
  }

  /** Whether 交给 Mac may be offered: the feed's `fleet.ready` (FM-6B). Absent fleet: false, so the button is not drawn. */
  fun macReady(): Boolean = (FusionHost.feed.value.raw["fleet"] as? JSONObject)?.optBoolean("ready") == true

  /** 交给 Mac: FM-6B's `fusion/fleet/handoff {prompt}`. */
  fun handToMac(prompt: String): JSONObject = call("fleet/handoff", JSONObject().put("prompt", prompt.take(8000)))

  /**
   * 问 Taku: puts [quote] (text the user selected, `kind: selection`) and [files] on the draft the text entry is
   * about to show, prefills [note], then opens the entry over the current app with [target] for its quote label.
   * The entry continues the conversation it would anyway (its own thread, else TAKU's main one), so nothing here
   * creates a conversation or sends anything: the user still presses send.
   */
  fun ask(context: Context, quote: Quote?, files: List<ShareIntake.Item.File>, note: String?, target: FusionTarget, cause: FusionSurfaces.Cause,
    progress: AskProgress = AskProgress()) {
    val gateway = AgentGateway(context.contentResolver)
    val session = AssistantSession.get(context)
    val thread = session.state.value.threadId ?: HomeComposer.mainThread(gateway) ?: ""
    var draft = gateway.call("composer/read", JSONObject().put("threadId", thread))
    if (quote != null && !progress.quoted) {
      draft = gateway.call("composer/quote/set", JSONObject().put("threadId", thread)
        .put("expectedRevision", draft.getString("revision"))
        .put("quote", JSONObject().put("id", "fusion-selection").put("kind", "selection").put("text", quote.text).put("title", quote.title)))
      progress.quoted = true
    }
    for ((index, file) in files.withIndex()) {
      if (index in progress.attached) continue
      val params = JSONObject().put("threadId", thread).put("expectedRevision", draft.getString("revision"))
        .put("name", file.name.substringAfter('-')).put("mime", file.mime)
      ParcelFileDescriptor.open(File(file.path), ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        draft = gateway.call("composer/attach", params, Bundle().apply { putParcelable("attachment", fd) })
      }
      progress.attached += index
    }
    val words = note?.trim().orEmpty()
    if (words.isNotEmpty() && !progress.noted) {
      val current = draft.optString("text")
      draft = gateway.call("composer/write", JSONObject().put("threadId", thread).put("revision", draft.getString("revision"))
        .put("text", if (current.isBlank()) words else "$current\n$words"))
      progress.noted = true
    }
    val intent = FusionTarget.write(Intent(context, AssistantOverlayActivity::class.java).putExtra("mode", "text")
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), target, cause)
    FusionSurfaces.startFusionActivity(context, intent, FusionSurfaces.Surface.AskBar, cause)
  }

  /** The quote 问 Taku puts on the draft: the text and the label's title (「Chrome · 选中的文字」). */
  data class Quote(val text: String, val title: String)
}
