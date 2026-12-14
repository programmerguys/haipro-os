package org.agentos.agent.home.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.design.TakuTheme
import org.json.JSONObject

/** The former Panel pager has gone. Retain just enough identity to reopen its original thread. */
internal data class SavedPanelLink(val id: String, val thread: String, val matter: String, val title: String)

internal object SavedPanelLinks {
  private val uuid = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
  private val matterKey = Regex("[a-z0-9-]{1,64}")

  private fun parse(item: JSONObject): SavedPanelLink? {
    val id = item.opt("panelId") as? String ?: return null
    val thread = item.opt("originThreadId") as? String ?: return null
    val matter = item.opt("matterId") as? String ?: return null
    val title = (item.opt("title") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (!uuid.matches(id) || !uuid.matches(thread) || matter.substringBefore('/') != thread ||
      !matterKey.matches(matter.substringAfter('/', "")) || title.codePointCount(0, title.length) > 120) return null
    return SavedPanelLink(id, thread, matter, title)
  }

  /** Preserve the registry's ordering and its opaque continuation. Never merge by display text. */
  fun append(old: List<SavedPanelLink>, reply: JSONObject): List<SavedPanelLink> {
    val items = reply.getJSONArray("items")
    return (old + List(items.length()) { i -> items.optJSONObject(i)?.let(::parse) }.filterNotNull()).distinctBy { it.id }
  }

  fun canOpen(previous: SavedPanelLink, detail: JSONObject): Boolean {
    val fresh = detail.optJSONObject("panel")?.let(::parse) ?: return false
    val caps = detail.optJSONObject("capabilities") ?: return false
    return fresh.id == previous.id && fresh.thread == previous.thread && fresh.matter == previous.matter &&
      detail.optJSONObject("sourceState")?.optString("state") == "current" &&
      caps.optBoolean("canOpen") && caps.optBoolean("canContinue")
  }
}

private fun Context.canReadSavedPanels() = ScreenState.usable(this) &&
  checkSelfPermission("org.agentos.permission.AGENT_CLIENT") == PackageManager.PERMISSION_GRANTED

/** Only composed inside the visible Saved drawer. No local record, observer or background polling. */
@Composable
internal fun SingleHomePanels(zh: Boolean, row: @Composable (String, String, () -> Unit) -> Unit) {
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val state by lifecycle.currentStateAsState()
  if (state != Lifecycle.State.RESUMED || !context.canReadSavedPanels()) return
  val gateway = remember(context) { AgentGateway(context.contentResolver) }
  var entries by remember { mutableStateOf(emptyList<SavedPanelLink>()) }
  var cursor by remember { mutableStateOf<String?>(null) }
  var next by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()
  fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
  fun query(operation: String, args: JSONObject) = gateway.call("panels", JSONObject().put("operation", operation).put("args", args))
  LaunchedEffect(gateway, cursor) {
    val page = cursor
    try {
      val answer = withContext(Dispatchers.IO) { query("list", JSONObject().put("limit", 50).put("cursor", page)) }
      if (!context.canReadSavedPanels()) return@LaunchedEffect
      entries = SavedPanelLinks.append(if (page == null) emptyList() else entries, answer)
      next = (answer.opt("nextCursor") as? String)?.takeIf { it.isNotBlank() && it != page }
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (failure: Exception) {
      entries = emptyList()
      next = null
      if (page != null && (failure as? GatewayException)?.code == "LIST_CHANGED") cursor = null
      else if (page != null) message(if (zh) "未能加载更多项目" else "Couldn’t load more items")
    }
  }
  if (entries.isEmpty()) return
  BasicText(if (zh) "已固定项目 · 原会话" else "Pinned items · Original chats",
    style = TakuTheme.type.bodyMdMedium.copy(color = TakuTheme.colors.textSecondary),
    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() })
  for (link in entries) key(link.id) {
    val subtitle = if (busy == link.id) {
      if (zh) "正在核对原会话…" else "Checking original chat…"
    } else if (zh) "打开原会话" else "Open original chat"
    row(link.title, subtitle) {
      if (busy == null && context.canReadSavedPanels()) {
        busy = link.id
        scope.launch {
          try {
            val detail = withContext(Dispatchers.IO) { query("get", JSONObject().put("panelId", link.id)) }
            if (lifecycle.currentState != Lifecycle.State.RESUMED || !context.canReadSavedPanels()) return@launch
            if (SavedPanelLinks.canOpen(link, detail)) {
              context.startActivity(Intent().setClassName(context.packageName, "org.agentos.agent.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("threadId", link.thread))
            } else if (detail.optJSONObject("sourceState")?.optString("state") == "offline") {
              message(if (zh) "暂时无法核对原会话，请稍后重试" else "Can’t verify this chat right now. Try again later.")
            } else {
              entries = entries.filterNot { it.id == link.id }
              message(if (zh) "原会话已不可用" else "Original chat unavailable")
            }
          } catch (cancel: CancellationException) {
            throw cancel
          } catch (failure: Exception) {
            if ((failure as? GatewayException)?.code == "PANEL_NOT_FOUND") entries = entries.filterNot { it.id == link.id }
            message(if (zh) "暂时无法打开原会话" else "Couldn’t open original chat")
          } finally { busy = null }
        }
      }
    }
  }
  val token = next
  if (token != null) row(if (zh) "加载更多" else "Load more", if (zh) "已固定项目" else "Pinned items") {
    next = null
    cursor = token
  }
}
