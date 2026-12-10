// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import java.io.File
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.json.JSONArray
import org.json.JSONObject

/** Shared builders for the FM-1 notch tests. */
internal object NotchFixtures {
  const val WALL = 1_765_339_440_000L
  val policy: FusionPolicy by lazy { FusionPolicy.builtin() }
  val admit: (Map<String, Any>) -> String = { policy.decide(FusionPolicy.NOTCH_ADMISSION, it) }

  fun task(
    id: String,
    state: String,
    startedAt: Long = WALL - 60_000,
    updatedAt: Long = WALL,
    threadId: String? = "th-$id",
    needs: JSONObject? = null,
    result: String? = null,
    progress: Pair<Int, Int>? = null,
    ack: Boolean = false,
    tracked: Boolean = false,
    hidden: Boolean = false,
    source: String = "task",
    nodeLabel: String = "",
    agent: String = "Taku",
  ): JSONObject = JSONObject().put("id", id).put("source", source).put("state", state).put("title", "task $id")
    .put("origin", JSONObject().put("node", "phone").put("nodeLabel", nodeLabel).put("agent", agent))
    .put("threadId", threadId ?: JSONObject.NULL).put("startedAt", startedAt).put("updatedAt", updatedAt)
    .put("progress", progress?.let { JSONObject().put("done", it.first).put("total", it.second) } ?: JSONObject.NULL)
    .put("needs", if (state == "needs") needs ?: needsOf("ask-$id") else JSONObject.NULL)
    .put("result", result?.let { JSONObject().put("text", it) } ?: JSONObject.NULL)
    .put("ack", ack).put("tracked", tracked).put("hidden", hidden)

  fun needsOf(askId: String, text: String = "Push the fix?", answerable: Boolean = true): JSONObject = JSONObject().put("askId", askId).put("text", text)
    .put("options", JSONArray().put(JSONObject().put("id", "o0").put("label", "Yes").put("primary", true)).put(JSONObject().put("id", "o1").put("label", "No")))
    .put("answerable", answerable)

  fun snapshot(seq: Long, vararg tasks: JSONObject, hourUsed: Int = 0): FusionSnapshot =
    requireNotNull(FusionSnapshot.parse(JSONObject().put("schema", FusionSnapshot.SCHEMA).put("seq", seq).put("at", WALL).put("boot", "b1")
      .put("tasks", JSONArray(tasks.toList()))
      .put("budget", JSONObject().put("hourLimit", 2).put("hourUsed", hourUsed).put("dayGrown", 0).put("daySilenced", 0)).toString())) {
      "fixture snapshot does not parse"
    }

  fun context(
    elapsed: Long,
    wall: Long = WALL + elapsed,
    visible: Set<String> = emptySet(),
    locked: Boolean = false,
    interactive: Boolean = true,
    immersive: Boolean = false,
    otherCardOpen: Boolean = false,
    userBusy: Boolean = false,
    startWall: Long = WALL - 3_600_000,
  ) = NotchContextSnapshot(visible, locked, interactive, immersive, otherCardOpen, userBusy, elapsed, wall, startWall)

  /** The repository root (tests run in the module directory). */
  fun repo(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null && !File(dir, "spec/fusion/tokens.json").isFile) dir = dir.parentFile
    return requireNotNull(dir) { "repository root not found from ${System.getProperty("user.dir")}" }
  }
}
