// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.assistant.VoiceGesture

/** What releasing on a key does. Every key maps to exactly one of these, and each does exactly one thing. */
sealed interface WheelAction {
  val key: WheelKey

  /** `ask` / `shot`: end the hold as a plain release does; what was said is sent once, naming this invocation. */
  data class Send(override val key: WheelKey) : WheelAction

  /** `rec`: send the shown item's instruction (and what was said, if anything) once, naming this invocation. */
  data class Item(val item: String) : WheelAction { override val key: WheelKey get() = WheelKey.Rec }

  /** `save`: stop the recording; nothing is sent. */
  data object Save : WheelAction { override val key: WheelKey get() = WheelKey.Save }

  /** `tr`: stop the recording and drop what was said; nothing is sent. */
  data object Translate : WheelAction { override val key: WheelKey get() = WheelKey.Translate }
}

/**
 * The five keys' actions (contract §3.7), as two pure steps so both test on the JVM:
 *
 * 1. [decide]: is this release the wheel's at all? Never while the finger is on an arc: Cancel (and Keep talking)
 *    win over whatever key the hold still remembers. Never for another gesture's key, nor a key the layout lacks.
 * 2. [run]: the one thing that key does, against a [Host] (the assistant session in the app, a recorder in tests).
 *
 * Today the page under a hold reaches the wheel only as "is it the desktop" (docs/fusion/status/FM-6A.md, open
 * seams): `ask` and `shot` therefore send exactly as a plain release does, and the gateway attaches this
 * invocation's screen by its own rule; `save` and `tr` have nothing to save or translate yet, so they stop the
 * recording, send nothing, and say so in one line.
 */
object WheelActions {
  /** What a key may do to the hold. One [run] calls exactly one of [sendSaid], [sendText] and [stop]. */
  interface Host {
    /** What was heard so far, as the hold page shows it. */
    fun said(): String
    /** Ends the hold as a plain release does: recognition finishes and its text is sent once. */
    fun sendSaid()
    /** Stops the recording without delivering it and sends [text] instead, once. False when it could not be sent. */
    fun sendText(text: String): Boolean
    /** Stops the recording; nothing is sent. */
    fun stop()
    /** One line on the notch (a no-op until the notch part is installed). */
    fun hint(text: String)
  }

  /** The words this build needs; Android resources in the app. */
  interface Words {
    /** The instruction an item sends, e.g. "Summarize this page". Null for an item this build does not know. */
    fun prompt(item: String): String?
    val saveUnavailable: String
    val translateUnavailable: String
    val sendFailed: String
  }

  /** Longest message a key sends, chars (`AssistantSession.MAX_TEXT`). */
  const val MAX_TEXT = 16_000

  /**
   * The action for a release that still remembers [holdKey], or null to leave the release to the arcs and the
   * plain send. [hold] is the wheel of the gesture [gestureId] names; [zone] is where the arcs say the finger is.
   */
  fun decide(holdKey: String?, hold: WheelHold?, gestureId: String, zone: VoiceGesture.Zone): WheelAction? {
    if (holdKey == null || hold == null || hold.gestureId != gestureId) return null
    if (zone != VoiceGesture.Zone.None) return null
    val key = hold.layout.keys.firstOrNull { it.id == holdKey } ?: return null
    return of(key, hold.slot)
  }

  /** The one action of [key]; the recommended key does what it shows now. */
  fun of(key: WheelKey, slot: RecSlot): WheelAction = when (key) {
    WheelKey.Ask, WheelKey.Shot -> WheelAction.Send(key)
    WheelKey.Rec -> WheelAction.Item(slot.item)
    WheelKey.Save -> WheelAction.Save
    WheelKey.Translate -> WheelAction.Translate
  }

  /** Does [action]. Returns what it did, for `fusion/state`: `sent`, `stopped` or `failed`. */
  fun run(action: WheelAction, host: Host, words: Words): String = when (action) {
    is WheelAction.Send -> { host.sendSaid(); "sent" }
    is WheelAction.Item -> {
      val prompt = words.prompt(action.item)
      if (prompt != null && host.sendText(message(prompt, host.said()))) "sent"
      else {
        // An item with no words (a newer table than this build), or a send the session refused: never a silent
        // nothing, and never the plain send the user did not ask for.
        if (prompt == null) host.stop()
        host.hint(words.sendFailed)
        "failed"
      }
    }
    WheelAction.Save -> { host.stop(); host.hint(words.saveUnavailable); "stopped" }
    WheelAction.Translate -> { host.stop(); host.hint(words.translateUnavailable); "stopped" }
  }

  /** The item's instruction, then what the user said while holding (if anything), cut to [MAX_TEXT]. */
  fun message(prompt: String, said: String): String {
    val words = said.trim()
    val text = if (words.isEmpty()) prompt else prompt + "\n" + words
    if (text.length <= MAX_TEXT) return text
    // Never end on half a surrogate pair.
    return text.substring(0, if (Character.isHighSurrogate(text[MAX_TEXT - 1])) MAX_TEXT - 1 else MAX_TEXT)
  }
}
