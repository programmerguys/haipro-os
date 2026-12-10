// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.app.Activity
import android.os.Bundle

/**
 * Stub (FM-0) for the share-sheet entry (`ACTION_SEND` / `SEND_MULTIPLE`). Declared disabled in the manifest; FM-4
 * owns this file and shows the share card. Until then it does nothing.
 */
class FusionShareActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    finish()
  }
}
