// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * The `taku.island.v2` payloads of the notch (contract §3.2 "岛通知"), as a pure function. Only fields the shipped
 * SystemUI validator accepts (`IslandPayload.java`, identical at v1.4.3, v1.4.4 and HEAD; an unknown field rejects
 * the whole activity): top level `version compact expanded tap timeoutS`, the `assistant` template (Taku Agent only).
 * Two checks keep it that way: `FusionIslandPayloadTest` compares the output with `spec/fusion/fixtures/island/`, and
 * `test-fusion-island-payload-host.sh` feeds those goldens to the real validator, accepted from Taku Agent and
 * rejected from a third party.
 *
 * - [needs]: the needs-you card: band "where · who", the source's own words (R11), its options as buttons (or only
 *   "view" when it cannot be answered here); a tap anywhere else opens, never answers.
 * - [reply] with `capsule = true`: while the line is lit, an icon-only capsule (group A icon, no group B text) the
 *   user taps to open the reply; `capsule = false`: the same card once opened, without the capsule's short life.
 *   Its one chip is "view full reply".
 */
object FusionIslandPayloads {
  /** User-facing words, from `fusion_notch_strings.xml` on the phone and fixed in the goldens. */
  data class Copy(
    val needs: String = "Needs you",
    val done: String = "Done",
    val failed: String = "Didn't finish",
    val view: String = "View",
    val viewFull: String = "View full reply",
    val taku: String = "Taku",
  )

  const val OPEN = "open"
  const val NEEDS_HEIGHT_DP = 220
  const val REPLY_HEIGHT_DP = 300
  /** A needs card lives an hour at most (SystemUI drops it then even if Home died). */
  const val NEEDS_TIMEOUT_S = 3_600
  /** A reply card (and its capsule). */
  const val CARD_TIMEOUT_S = 600
  private const val MAX_BYTES = 8_192
  /** SystemUI counts title and body in UTF-16 chars: title ≤ 80, body ≤ 2000. */
  private const val MAX_TITLE_CHARS = 80
  private const val MAX_BODY_CHARS = 2_000

  /** The island token of [taskId]'s activity (how Home finds its own key in SystemUI's state). */
  fun token(taskId: String): String = "fusion:$taskId"

  /** "Mac mini · Claude", or the agent alone, or Taku. */
  fun band(task: FusionSnapshot.Task, copy: Copy): String {
    val where = task.origin.nodeLabel.trim()
    val who = task.origin.agent.trim().ifEmpty { copy.taku }
    return if (where.isEmpty() || task.source == "task" || task.source == "event") who else "$where · $who"
  }

  /**
   * The needs card. Stock SystemUI runs `tapAction ?: primaryAction` for a tap on the body, the corner glyph and the
   * accessibility click (`IslandNativeCard.cardTap`), so both are always [OPEN], never an option: only a chip answers.
   * [OPEN] opens the conversation, or TAKU itself for a task with none ([FusionIslandPublisher] handles both).
   * Chips (`assistant.suggestions`, the only buttons the stock card draws): the options, or "view" alone when the
   * ask cannot be answered here.
   */
  fun needs(task: FusionSnapshot.Task, copy: Copy): JSONObject {
    val needs = requireNotNull(task.needs) { "not a needs task" }
    val actions = JSONArray()
    val suggestions = JSONArray()
    if (needs.answerable) needs.options.take(3).forEach { option ->
      actions.put(option.id)
      suggestions.put(option.id)
    }
    actions.put(OPEN)
    if (!needs.answerable) suggestions.put(OPEN)
    val expanded = JSONObject().put("template", "assistant")
      .put("title", title("${band(task, copy)} · ${copy.needs}"))
      .put("body", chars(codePoints(needs.text, 600), MAX_BODY_CHARS))
      .put("actions", actions)
      .put("primaryAction", OPEN)
      .put("tapAction", OPEN)
      .put("assistant", JSONObject().put("token", token(task.id)).put("phase", "message").put("suggestions", suggestions)
        .put("heightDp", NEEDS_HEIGHT_DP))
    return JSONObject().put("version", 2).put("timeoutS", NEEDS_TIMEOUT_S).put("expanded", expanded)
  }

  /**
   * The reply card; [capsule] adds the icon-only capsule (tap expands it) shown while the line is lit. Home takes the
   * capsule away itself when the line goes out; the activity's own timeout only matters for a card the user opened
   * (it must outlive the lit line) and as a fail-safe if Home dies (a restarted Home cancels what it did not restore).
   */
  fun reply(task: FusionSnapshot.Task, copy: Copy, capsule: Boolean): JSONObject {
    val state = if (task.state == FusionSnapshot.State.Failed) copy.failed else copy.done
    val body = task.resultText?.takeIf { it.isNotBlank() } ?: task.title
    val expanded = JSONObject().put("template", "assistant")
      .put("title", title("${band(task, copy)} · $state"))
      .put("body", chars(codePoints(body, 1_200), MAX_BODY_CHARS))
      .put("actions", JSONArray().put(OPEN))
      .put("primaryAction", OPEN)
      .put("tapAction", OPEN)
      .put("assistant", JSONObject().put("token", token(task.id)).put("phase", "message").put("suggestions", JSONArray().put(OPEN))
        .put("heightDp", REPLY_HEIGHT_DP))
    val payload = JSONObject().put("version", 2)
    if (capsule) {
      payload.put("compact", JSONObject().put("a", JSONObject().put("type", "icon").put("pic", "taku").put("tint", true)))
      payload.put("tap", "expand")
    }
    payload.put("timeoutS", CARD_TIMEOUT_S)
    payload.put("expanded", expanded)
    // UTF-8 bytes, not chars: halve the body until it fits SystemUI's 8 KiB (CJK and emoji are 3–4 bytes).
    while (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
      val text = expanded.getString("body")
      if (text.isEmpty()) break
      expanded.put("body", codePoints(text, text.codePointCount(0, text.length) / 2))
    }
    return payload
  }

  /** Labels of the card's buttons, by action id (the notification's actions bundle). */
  fun labels(task: FusionSnapshot.Task, copy: Copy, kind: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    if (kind == "needs") {
      val needs = task.needs ?: return out
      if (needs.answerable) needs.options.take(3).forEach { out[it.id] = it.label }
      out[OPEN] = copy.view
    } else {
      out[OPEN] = copy.viewFull
    }
    return out
  }

  private fun title(text: String): String = chars(text.trim().ifEmpty { "Taku" }, MAX_TITLE_CHARS)

  /** At most [max] UTF-16 chars, never splitting a surrogate pair. */
  private fun chars(text: String, max: Int): String {
    if (text.length <= max) return text
    val end = if (Character.isHighSurrogate(text[max - 1])) max - 1 else max
    return text.substring(0, end)
  }

  private fun codePoints(text: String, max: Int): String {
    val count = text.codePointCount(0, text.length)
    return if (count <= max) text else text.substring(0, text.offsetByCodePoints(0, max))
  }
}
