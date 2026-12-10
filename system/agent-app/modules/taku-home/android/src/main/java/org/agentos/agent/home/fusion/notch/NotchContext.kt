// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.ChatVoiceSession
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.IslandMode

/**
 * What the broker cannot know and the reducer needs (contract §1.4): which conversations are on screen, whether the
 * screen is on and unlocked, immersive full screen, another card open, the user busy with Home's own input. Read on
 * the main thread (every source here is main-thread state or a cheap system call); no I/O.
 *
 * - On screen: the chat's focused thread (`ChatVoiceSession.visibleThread`, set while the full chat shows it) and
 *   the thread of Home's own conversation card while that card is up.
 * - Immersive: the status bar hidden, as the notch's probe window last saw it ([FusionNotchWindow.immersive],
 *   [NotchImmersive]); never the line window's own insets, which sit above the status bar and never see it.
 * - Another card: SystemUI's expanded card when it is not Fusion's ([FusionIslandPublisher.observed]).
 */
internal class NotchContext(
  private val context: Context,
  private val window: FusionNotchWindow,
  private val island: FusionIslandPublisher,
) {
  private val power = context.getSystemService(PowerManager::class.java)
  private val keyguard = context.getSystemService(KeyguardManager::class.java)

  fun snapshot(startWall: Long): NotchContextSnapshot {
    val assistant = runCatching { AssistantSession.get(context).state.value }.getOrNull()
    val visible = HashSet<String>()
    runCatching { ChatVoiceSession.get(context).visibleThread }.getOrNull()?.let { visible += it }
    if (assistant != null && assistant.island != IslandMode.Hidden) assistant.threadId?.let { visible += it }
    return NotchContextSnapshot(
      visibleThreads = visible,
      locked = keyguard?.isKeyguardLocked == true,
      interactive = power?.isInteractive != false,
      immersive = window.immersive,
      otherCardOpen = island.observed.otherCardOpen,
      userBusy = assistant != null && (assistant.entry != EntryMode.None || assistant.voiceContinuous),
      nowElapsed = SystemClock.elapsedRealtime(),
      nowWall = System.currentTimeMillis(),
      startWall = startWall,
    )
  }
}
