package org.agentos.agent.home.assistant

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.agentos.agent.home.TakuCallerAccess
import org.agentos.agent.home.island.TakuLiveTaskCheck
import org.agentos.agent.home.island.TakuLiveTaskIsland
import org.agentos.agent.home.snapshot
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.log.SessionLogFiles
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Agent access to the home AI entry and Dynamic Island:
 * `content call --uri content://org.agentos.agent.home-assistant --method assistant/get`.
 * Every method acts on the same [AssistantSession] the GUI renders.
 */
class HomeAssistantProvider : ContentProvider() {
  override fun onCreate(): Boolean {
    context?.let { app -> Thread({ TakuLiveTaskIsland.clearLeftovers(app) }, "TakuLiveLeftovers").start() }
    return true
  }

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val out = Bundle()
    val callerUid = Binder.getCallingUid()
    val appCtx = context
    // The scope is chosen and checked before any parsing for execution or clearing identity.
    val parsed = try { if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg) } catch (_: Exception) { null }
    val scope = HomeAssistantAccess.requiredScope(method, parsed)
    val allowed = appCtx != null && allowsHomeAssistantCall(method,
      systemGesture = { TakuCallerAccess.canDeliverSystemGesture(appCtx, callerUid, Binder.getCallingPid(), callingPackage) },
      permitted = {
        // They put an invented task on the island, or hand over one that the user never spoke. No app and no agent may do that.
        if (method == TakuLiveTaskCheck.METHOD || method == TakuLiveTaskCheck.SEND) TakuCallerAccess.isShell(callerUid) else TakuCallerAccess.isAllowed(appCtx, callerUid, scope)
      },
    )
    if (!allowed) {
      out.putString("result", JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Assistant access denied by App Permission Center").toString())
      return out
    }
    // No second check: trusted callers see everything, a third-party app only when it asked
    // for content and passed the taku.root check above.
    val showContent = scope == HomeAssistantAccess.ROOT || TakuCallerAccess.isTrusted(appCtx, callerUid)
    val identity = Binder.clearCallingIdentity()
    try {
      val ctx = context ?: throw AssistantException("UNAVAILABLE", "provider not attached")
      val p = parsed ?: JSONObject(arg)
      val onUiThread = Looper.myLooper() == Looper.getMainLooper()
      val writesDraft = method == "assistant/draft" || method == "assistant/release"
      // Fusion Mode's Agent parity (FM-0 seam): what Fusion shows and the actions a user could take on it, from the
      // same data the surfaces draw. Each part serves its own key: `fusion/state` merges them ({notch: …, wheel: …}),
      // `fusion/act` goes to the part named by `part`. UNAVAILABLE until one is installed.
      if (method == "fusion/state" || method == "fusion/act") {
        val seams = org.agentos.agent.home.fusion.core.FusionSeams
        val result = if (method == "fusion/state") seams.agentState() else seams.agentAct(p)
        out.putString("result", JSONObject().put("ok", true).put("result", result).toString())
        return out
      }
      // Taku Audio settings IPC blocks, so it runs here on the binder thread, never on the UI thread.
      if (method == "assistant/live-provider") {
        val result = LiveTalkSetup.provider(ctx, p.optionalString("profileId"))
        out.putString("result", JSONObject().put("ok", true).put("result", result).toString())
        return out
      }
      val result = if (writesDraft || (method == "assistant/get" && !onUiThread)) {
        if (onUiThread) throw AssistantException("BUSY", "Draft commands must be called off the UI thread")
        runBlocking {
          withContext(Dispatchers.Main.immediate) {
            val session = AssistantSession.get(ctx)
            when (method) {
              "assistant/draft" -> session.commitDraft(p.requiredString("text"))
              "assistant/release" -> session.releaseSubmission()
              else -> try { session.readDraftProjection() } catch (_: GatewayException) { }
            }
            session.toJson()
          }
        }
      } else onMain {
        if (method == TakuLiveTaskCheck.METHOD) return@onMain TakuLiveTaskCheck.call(ctx, p)
        if (method == TakuLiveTaskCheck.SEND) return@onMain TakuLiveTaskCheck.send(ctx, p)
        if (method.startsWith("assistant/taku-live-")) return@onMain SystemTakuLive.call(ctx, method, p)
        if (method.startsWith("assistant/chat-voice-") || method.startsWith("assistant/reply-")) {
          val chat = ChatVoiceSession.get(ctx)
          when (method) {
            "assistant/chat-voice-get" -> Unit
            "assistant/chat-voice-start" -> chat.start(p.threadId())
            "assistant/chat-voice-finish" -> chat.finish(p.operationId())
            "assistant/chat-voice-cancel" -> chat.cancel(p.operationId())
            "assistant/reply-speak" -> chat.speak(p.threadId(), p.requiredString("replyId"), p.requiredString("text"))
            "assistant/reply-stop" -> chat.stopSpeech(p.threadId(), p.requiredString("replyId"))
            else -> throw AssistantException("UNKNOWN_METHOD", "unknown method $method")
          }
          return@onMain JSONObject()
            .put("dictation", chat.dictation.value?.let { JSONObject(it.snapshot()) } ?: JSONObject.NULL)
            .put("speech", chat.speech.value?.let { JSONObject(it.snapshot()) } ?: JSONObject.NULL)
        }
        val session = AssistantSession.get(ctx)
        // The full chat hands a running turn to the island when the user leaves it, and takes it
        // back when it shows the conversation again (BUG-0027).
        when (method) {
          "assistant/handoff" -> return@onMain session.handoff(p.threadId(), p.optionalString("turnId"), p.optionalString("taskId"),
            IslandHandoff.knownTurns(p.optJSONArray("knownTurnIds")?.let { list -> List(list.length()) { list.opt(it) } }))
          "assistant/reclaim" -> return@onMain JSONObject().put("reclaimed", session.reclaim(p.threadId()))
        }
        when (method) {
          "assistant/get" -> {}
          "options/select" -> session.selectOption(p.requiredString("replyId"), p.requiredString("itemId"))
          "options/dismiss" -> session.dismissOptions(p.requiredString("replyId"))
          "options/open" -> session.showOptions(p.requiredString("replyId"))
          "options/share/open" -> session.openOptionShare(p.requiredString("replyId"))
          "options/share/cancel" -> session.cancelOptionShare(p.requiredString("replyId"))
          "options/share/set-poll" -> session.setOptionPoll(p.requiredString("replyId"), p.requiredString("question"))
          "options/share/pick-group" -> session.pickOptionPollRecipient(p.requiredString("replyId"))
          "options/share/send-poll" -> session.prepareOptionPoll(p.requiredString("replyId"))
          "options/share/continue-poll" -> session.retryPollSend(false)
          "options/share/check-poll" -> session.retryPollSend(true)
          "system/open" -> ctx.startActivity(SystemAssistantEntry.home(ctx).putExtra(SystemAssistantEntry.EXTRA_OPEN, true))
          "system/capture" -> SystemAssistantService.requestCapture(p.getString("token"), p.optBoolean("manual", false))
          "assistant/hint" -> session.setHint(p.getBoolean("expanded"))
          "gesture/event" -> session.gestureEvent(p)
          "gesture/activate" -> session.activateHold(p.getString("id"))
          "assistant/voice-continue" -> { session.requireVoiceAvailable(); session.keepTalking() }
          "assistant/live-start" -> session.startLiveTalk(
            p.optionalString("threadId").orEmpty(),
            LiveTalkHost.parseHost(p.optionalString("host")),
          )
          "assistant/live-stop" -> session.stopLiveTalk(p.optionalString("threadId"), p.optionalString("sessionId"))
          "assistant/live-toggle-mic" -> session.toggleLiveMic(p.optionalString("threadId"))
          "assistant/live-set-mic" -> session.setLiveMic(p.requiredString("sessionId"), p.opt("muted") as? Boolean
            ?: throw AssistantException("INVALID_ARGUMENT", "muted must be a boolean"))
          // What the owner shares with Gemini Live (`off`, `camera` + `facing`, `screen`); the snapshot's `vision`.
          "assistant/live-set-vision" -> liveTalk().setVision(p.requiredString("sessionId"), p.requiredString("mode"), p.optionalString("facing"))
          // One base64 JPEG for the shared source; `accepted:false` when it was dropped (rate, state). Small answer.
          "assistant/live-frame" -> return@onMain JSONObject().put("accepted",
            liveTalk().sendFrame(p.requiredString("sessionId"), p.requiredString("source"), p.requiredString("data")))
          "assistant/open" -> {
            val mode = when (p.optString("mode", "text")) {
              "text" -> EntryMode.Text
              "voice" -> EntryMode.Voice
              else -> throw AssistantException("INVALID_ARGUMENT", "mode must be text or voice")
            }
            // Voice opens held, as a press does: it records until assistant/voice-finish (the
            // release, which sends) or assistant/voice-cancel. A pause never sends.
            session.open(mode)
          }
          "assistant/close-input" -> session.closeEntry()
          "assistant/choose-prompt" -> session.choosePrompt(p.optString("text"))
          "assistant/app-build" -> session.setAppBuild(p.getString("threadId"), p.getString("turnId"), p.getBoolean("active"))
          "assistant/ask" -> session.send(p.optString("text"))
          "assistant/retry" -> {
            if (session.state.value.pollPreparation && !org.agentos.agent.home.TakuCallerAccess.isAllowed(ctx, callerUid, "taku.root")) {
              throw AssistantException("PERMISSION_DENIED", "Poll send access denied by App Permission Center")
            }
            session.retry()
          }
          "assistant/reply" -> session.reply(p.optString("suggestionId"))
          "assistant/stop" -> session.stop()
          "assistant/expand" -> session.expand(p.optBoolean("full", false))
          "assistant/collapse" -> session.collapseIsland()
          "assistant/dismiss" -> session.dismiss()
          "assistant/reset" -> session.reset()
          "assistant/open-conversation" -> session.openConversation()
          // The full chat's collapse button (2-1 → 1-1). home=false when the caller shows Home itself.
          "assistant/resume" -> {
            session.resume(p.optString("threadId"))
            if (p.optBoolean("home", true)) ctx.startActivity(Intent().setClassName(ctx.packageName, HOME_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
          }
          "assistant/voice-start" -> {
            session.requireVoiceAvailable()
            // Outside text entry: a press with no finger to lift; assistant/voice-finish releases and sends.
            if (session.state.value.entry != EntryMode.Text) session.open(EntryMode.Voice)
            else session.startDictation()
          }
          "assistant/voice-finish" -> if (session.voice.state.value.target == VoiceTarget.Dictation) session.stopDictation() else session.finishVoice()
          "assistant/voice-cancel" -> session.cancelVoice()
          "assistant/voice-to-text" -> session.voiceToText()
          else -> throw AssistantException("UNKNOWN_METHOD", "unknown method $method")
        }
        session.toJson()
      }
      val visible = if (showContent) result else HomeAssistantAccess.uiState(result)
      out.putString("result", JSONObject().put("ok", true).put("result", visible).toString())
    } catch (e: AssistantException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString())
    } catch (e: GatewayException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString())
    } catch (e: Exception) {
      out.putString("result", JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", e.message ?: e.javaClass.simpleName).toString())
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
    return out
  }

  private fun JSONObject.requiredString(key: String): String = opt(key) as? String
    ?: throw AssistantException("INVALID_ARGUMENT", "$key must be a string")

  private fun JSONObject.optionalString(key: String): String? = if (has(key)) requiredString(key) else null

  private fun JSONObject.threadId(): String = requiredString("threadId")

  private fun liveTalk(): LiveTalk = LiveTalk.current ?: throw AssistantException("SESSION_CHANGED", "Live Talk has not started")

  private fun JSONObject.operationId(): Long = when (val value = opt("operationId")) {
    is Long -> value
    is Int -> value.toLong()
    else -> throw AssistantException("INVALID_ARGUMENT", "operationId must be an integer")
  }

  /** Session and voice state are main-thread owned, as in the GUI. */
  private fun <T> onMain(block: () -> T) =
    org.agentos.agent.home.MainThread.call(onTimeout = { AssistantException("TIMEOUT", "home did not respond") }, block = block)

  /**
   * Taku Live's session logs, which hold what the user said: `content read --uri content://…/taku-live-logs` lists their
   * names, the newest first. `…/taku-live-logs/latest` and `…/taku-live-logs/<name>` are the files.
   */
  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val ctx = context ?: throw FileNotFoundException("UNAVAILABLE")
    if (!TakuCallerAccess.isAllowed(ctx, Binder.getCallingUid(), HomeAssistantAccess.ROOT))
      throw FileNotFoundException("PERMISSION_DENIED: denied by App Permission Center")
    val path = uri.pathSegments
    if (mode != "r" || path.firstOrNull() != SessionLogFiles.DIRECTORY || path.size > 2) throw FileNotFoundException("INVALID_ARGUMENT")
    val logs = TakuLiveHost.logs(ctx)
    val name = path.getOrNull(1)
    val file = if (name == null) null else logs.file(if (name == "latest") logs.names().firstOrNull().orEmpty() else name)
      ?: throw FileNotFoundException("NOT_FOUND: no such log")
    // Through a pipe: the caller may not open this app's files, not even handed to it.
    return openPipeHelper(uri, "application/x-ndjson", null, file) { out, _, _, _, source ->
      try {
        ParcelFileDescriptor.AutoCloseOutputStream(out).use { stream ->
          if (source == null) stream.write(logs.names().joinToString("") { "$it\n" }.toByteArray()) else source.inputStream().use { it.copyTo(stream) }
        }
      } catch (_: IOException) { /* The reader has left. */ }
    }
  }

  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

  private companion object {
    const val HOME_ACTIVITY = "org.agentos.agent.home.HomeActivity"
  }
}

internal fun allowsHomeAssistantCall(method: String, systemGesture: () -> Boolean, permitted: () -> Boolean): Boolean =
  method == "gesture/event" && systemGesture() || permitted()
