// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

/** The island admits only reorderable ordinary entries. These elapsed realtime stamps
 * cannot identify a package, conversation or notification. All effects stay in SystemUI. */
internal class IslandOrder : RemoteOrderBinding(
  listOf("triggeredAtMs"), listOf("ongoing", "hasProgress"),
  "ISLAND_NOT_READY", "INVALID_ISLAND_ORDER", minimum = 2,
) {
  override val name = TARGET
  companion object {
    const val TARGET = "systemui.islandOrder"
  }
}
