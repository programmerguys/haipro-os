// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.policy

import android.app.Application
import org.agentos.agent.bridge.liveos.LiveOsHost

/** Loaded by name from [LiveOsHost.INSTALLERS] at process start: turns on hot policy tables ([LivePolicy]). */
object PolicyInstaller : LiveOsHost.Installer {
  override fun install(application: Application) = LivePolicy.install(application)
}
