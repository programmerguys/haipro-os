// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONObject

/** An immutable, service-owned input version. No View, ReactHost or activity is required. */
internal data class InputFrame(val epoch: Long, val facts: JSONObject, val children: Map<String, InputFrame> = emptyMap())

/** Shared signed lifecycle. Request programs never publish a cached result as a service decision. */
internal sealed interface ProgramOwner {
  val name: String
  fun capture(): InputFrame
  fun validate(frame: InputFrame, output: JSONObject): JSONObject
  fun listen(changed: () -> Unit): () -> Unit
  fun reset()
}

/** An invocation takes a fresh, private argument. capture() supplies only a public ABI check. */
internal interface RequestBinding : ProgramOwner {
  val listening: Boolean
  fun request(facts: JSONObject): InputFrame
  override fun reset() = Unit
}

/**
 * The host owns the data and permitted effects. A program computes a candidate off the service
 * thread. This contract is also used by Android-free owner tests.
 *
 * publish must reject a stale frame without invoking accept. Under the owner's lock it calls
 * accept once and installs the precomputed result iff accepted. Queries already holding a
 * snapshot keep it; new queries observe the complete replacement. No JS or disk access in accept.
 * A null result restores the built-in implementation. reset is unconditional and idempotent.
 * Only source changes, never publishing the result, should request another evaluation.
 */
internal interface SystemBinding : ProgramOwner {
  fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean
  /** Read the owner's actual decision at this epoch. Do not return input payloads or user text. */
  fun effective(frame: InputFrame): JSONObject?
  /** The binding chooses its canonical shape. An input-only acknowledgement is insufficient. */
  fun agrees(expected: JSONObject, actual: JSONObject): Boolean = expected.toString() == actual.toString()
}
