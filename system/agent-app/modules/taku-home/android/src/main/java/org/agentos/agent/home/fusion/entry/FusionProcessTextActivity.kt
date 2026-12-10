// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.app.Activity
import android.os.Bundle

/**
 * Stub (FM-0) for the text-menu entry "Taku" (`ACTION_PROCESS_TEXT`). Declared disabled in the manifest; FM-4 owns
 * this file, enables the component from `fusion.entry.params` and opens the selection bar. Until then it does nothing.
 */
class FusionProcessTextActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    finish()
  }
}
