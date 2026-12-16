package org.agentos.agent.home.rig

import android.Manifest
import android.app.UiAutomation
import androidx.test.platform.app.InstrumentationRegistry
import io.github.colonelpanic8.freefall.control.ScreenPoint
import org.agentos.agent.home.assistant.SystemTakuLive
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

internal class InterruptionTest {
  @get:Rule val rig = TakuLiveRig()

  @Test fun aPermissionDialogPausesAndTheAnswerResumes() {
    val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    // Android stops asking after the second refusal.
    rig.shell("pm clear-permission-flags ${rig.activity.packageName} ${Manifest.permission.RECORD_AUDIO} user-set user-fixed")
    rig.main { rig.activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
    rig.until("the session to pause", 15_000) { SystemTakuLive.permit() == null }
    Thread.sleep(2_000)
    rig.shot("paused")
    assertTrue("The session must survive", rig.main { SystemTakuLive.acceptingInput() })
    assertNull(rig.main { SystemTakuLive.permit() })
    // The button has another name once the user has refused before.
    val root = checkNotNull(automation.rootInActiveWindow)
    val deny = listOf("permission_deny_button", "permission_deny_and_dont_ask_again_button")
      .flatMap { root.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/$it") }.single()
    deny.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
    rig.until("the session to resume") { SystemTakuLive.permit() != null }
    rig.frame()
    assertTrue(rig.sharing)
  }

  @Test fun androidSettingsCanBeOpenedReadAndChanged() {
    rig.untilAppsAreKnown()
    assertNull(rig.open("设置"))
    rig.untilFront("com.android.settings")
    Thread.sleep(1_500)
    rig.frame()
    rig.shot("settings")
    assertTrue(rig.sharing)
    rig.scroll(ScreenPoint(540, 1400), -0.3)
    Thread.sleep(500)
    rig.shell("am start -W -a android.settings.DISPLAY_SETTINGS")
    Thread.sleep(1_500)
    rig.frame()
    rig.shot("display")
    assertTrue(rig.sharing)
  }
}
