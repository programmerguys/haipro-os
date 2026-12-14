// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

/** Assistant preserves thread content, timestamps, read markers and primary selection. */
internal class AssistantThreadOrder : RemoteOrderBinding(
  listOf("updatedAt", "createdAt"), listOf("unread", "active", "main"),
  "ASSISTANT_NOT_READY", "INVALID_THREAD_ORDER", timeLimit = 99_999_999_999L,
) {
  override val name = TARGET
  companion object {
    const val TARGET = "assistant.threadOrder"
  }
}
