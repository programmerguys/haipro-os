package org.agentos.agent.home.rig

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.agentos.agent.home.assistant.TakuLiveApps

/**
 * Opens an app from a process that nothing instruments. Android lets an instrumented process start
 * activities from the background, so only this path shows what the accessibility service may do.
 *
 * adb shell am broadcast -n <test package>/org.agentos.agent.home.rig.RigReceiver --es open <name>
 */
internal class RigReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val name = intent.getStringExtra("open") ?: return
    resultData = TakuLiveApps.open(context.applicationContext, name) ?: "launched"
  }
}
