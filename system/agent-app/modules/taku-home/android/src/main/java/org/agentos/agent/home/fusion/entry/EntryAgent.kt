// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.fusion.core.FusionSeams
import org.json.JSONObject

/**
 * The surface a user has open right now (the selection bar or the share card) as the Agent sees it. The open
 * Activity registers itself while it is alive; the Agent's `fusion/act` runs the same code its buttons run.
 */
interface EntrySurface {
  /** `{surface, …}` without the user's text beyond what the surface shows. Main thread. */
  fun state(): JSONObject
  /** One action, as a tap would do it. Main thread; returns at once (the work continues on its own thread). */
  fun act(action: String, args: JSONObject): JSONObject
}

/** The one open entry surface (at most one: each Activity replaces the previous one). */
object EntrySurfaces {
  private val open = AtomicReference<EntrySurface?>(null)
  fun opened(surface: EntrySurface) { open.set(surface) }
  fun closed(surface: EntrySurface) { open.compareAndSet(surface, null) }
  fun current(): EntrySurface? = open.get()
}

/**
 * `content://org.agentos.agent.home-assistant` `fusion/state` → `entry`, and `fusion/act {part: "entry", action}`
 * (Agent parity, skill reference `references/entry.md`):
 *
 * - state: `{processText, share}` (the components as the system has them now) and `open` (the open surface, or null).
 * - `apply`: re-applies `fusion.entry.params` now.
 * - `dismiss`: closes the open surface; nothing is saved (closing is not saving).
 * - on the selection bar: `save`, `translate`, `ask`, and on its translation card `copy`, `saveTranslation`, `expand`.
 * - on the share card: `destination` with `to` = `saved` | `ask` | `mac` and an optional `note`.
 *
 * Saved items themselves are the broker's `fusion/saved/…` actions (reference `references/saved.md`).
 */
class EntryAgent(private val toggle: EntryToggle) : FusionSeams.AgentPort {
  private val main = Handler(Looper.getMainLooper())

  override fun state(): JSONObject {
    val current = toggle.current()
    val open = onMain { EntrySurfaces.current()?.state() }
    return JSONObject().put("processText", current.processText).put("share", current.share).put("open", open ?: JSONObject.NULL)
  }

  override fun act(args: JSONObject): JSONObject {
    return when (val action = args.opt("action") as? String ?: throw AssistantException("INVALID_ARGUMENT", "action is required")) {
      "apply" -> {
        val changed = toggle.apply()
        val now = toggle.current()
        JSONObject().put("processText", now.processText).put("share", now.share).put("changed", changed.size)
      }
      else -> onMain {
        val surface = EntrySurfaces.current() ?: throw AssistantException("NOT_OPEN", "No Fusion entry surface is open")
        surface.act(action, args)
      } ?: throw AssistantException("NOT_OPEN", "No Fusion entry surface is open")
    }
  }

  /** Runs [block] on the main thread and waits ≤ 2 s (binder threads call the Agent port). */
  private fun <T> onMain(block: () -> T?): T? {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val result = AtomicReference<Result<T?>>()
    val done = CountDownLatch(1)
    main.post { result.set(runCatching(block)); done.countDown() }
    if (!done.await(2, TimeUnit.SECONDS)) throw AssistantException("BUSY", "Home did not answer in time")
    return result.get().getOrThrow()
  }
}
