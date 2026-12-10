// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONObject

/**
 * Agent parity for the notch (repo AGENTS.md; contract §3.0 rule 10), served on
 * `content://org.agentos.agent.home-assistant` `fusion/state` (key `notch`) and `fusion/act {part: "notch", action}`.
 * The same data and checks as the surfaces: a hint goes through the R1 matrix, an answer through the broker's
 * answer-once rule. Documented in the skill's `references/notch.md`.
 *
 * | action | args | effect |
 * | --- | --- | --- |
 * | `hint` | `text`, `cause` (`UserActionResult` default, or `TaskFailureOutsideChat`), `plain`, `permission` | one line under the camera |
 * | `answer` | `taskId`, `askId`, `optionId` | presses that button of the needs card (or answers through the broker) |
 * | `dismiss` | — | the open card goes away, as a swipe |
 * | `open` | — | opens the reply of the lit line (as a tap on the capsule) |
 * | `refresh` | — | re-reduces now |
 */
internal class NotchAgentPort(private val controller: FusionNotchController) : FusionSeams.AgentPort {
  override fun state(): JSONObject = controller.describe()

  override fun act(args: JSONObject): JSONObject {
    when (val action = args.optString("action")) {
      "hint" -> {
        val text = args.optString("text").trim()
        if (text.isEmpty() || text.length > 200) throw AssistantException("INVALID_ARGUMENT", "text is required (at most 200 chars)")
        val cause = when (val name = args.optString("cause", "UserActionResult")) {
          "UserActionResult" -> FusionSurfaces.Cause.UserActionResult
          "TaskFailureOutsideChat" -> FusionSurfaces.Cause.TaskFailureOutsideChat
          else -> throw AssistantException("FUSION_SURFACE_CAUSE", "a hint may not appear for $name")
        }
        controller.hint(text, cause, args.optBoolean("plain"), args.optBoolean("permission"))
      }
      "answer" -> {
        val task = args.optString("taskId"); val ask = args.optString("askId"); val option = args.optString("optionId")
        if (task.isEmpty() || ask.isEmpty() || option.isEmpty()) throw AssistantException("INVALID_ARGUMENT", "taskId, askId and optionId are required")
        controller.answer(task, ask, option)
      }
      "dismiss" -> controller.dismiss()
      "open" -> controller.openLit()
      "refresh" -> controller.dispatch(NotchEvent.Context)
      else -> throw AssistantException("INVALID_ARGUMENT", "unknown notch action: $action")
    }
    return JSONObject().put("ok", true).put("notch", controller.describe())
  }
}
