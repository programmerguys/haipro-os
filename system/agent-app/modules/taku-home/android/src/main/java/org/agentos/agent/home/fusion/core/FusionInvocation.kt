// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

/**
 * The facts of one assistant invocation that Fusion reads from the page's AssistStructure (FM-2 fills them in its
 * [FusionSeams.assist] sink; FM-0 reads nothing). Plain data so the label and eligibility logic test on the JVM.
 */
object FusionInvocation {
  /** One focused editable node. `inputType` is the raw `InputType` bits; [idHint] the view id's entry name. */
  data class EditableNode(
    val label: String,
    val inputType: Int,
    val idHint: String,
    val password: Boolean,
    val webEditor: Boolean,
    val textLength: Int,
  )

  data class AssistFacts(
    val appName: String,
    val packageName: String,
    val windowTitle: String,
    /** Code points of visible text in the structure. */
    val visibleChars: Int,
    val assistBlocked: Boolean,
    val focusedEditable: EditableNode?,
  )

  /** FM-3: turns the facts into a write-back target (null: no field). Null until FM-3 installs it. */
  @Volatile var fieldResolver: ((AssistFacts) -> FusionTarget.Field?)? = null

  /** Unit tests only. */
  internal fun resetForTest() { fieldResolver = null }
}
