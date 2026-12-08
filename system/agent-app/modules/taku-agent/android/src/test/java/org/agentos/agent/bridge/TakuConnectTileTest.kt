package org.agentos.agent.bridge

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuConnectTileTest {
  @Test fun countsReadyAndOnlineNodesFromRemoteNodesEnvelope() {
    val macMini = """{"id":"mac-mini","label":"Mac mini","transport":"connect","secretReady":true,""" +
      """"connect":{"registered":true,"accountTokenReady":true,"session":{"active":true}},"poll":{"ok":true}}"""
    val xiaomiTv = """{"id":"xiaomi-tv","label":"客厅小米电视","platform":"AndroidTV","transport":"connect","secretReady":true,""" +
      """"connect":{"registered":true,"accountTokenReady":true,"session":{"active":true}}}"""
    val standbyLaptop = """{"id":"macbook-air","label":"MacBook Air","transport":"connect","secretReady":true,""" +
      """"connect":{"registered":true,"accountTokenReady":true,"session":{"active":false}}}"""
    val unconfigured = """{"id":"linux-box","label":"Linux","transport":"direct","secretReady":false}"""
    val tokenMissing = """{"id":"unpaired","label":"Unpaired","transport":"connect","secretReady":true,""" +
      """"connect":{"registered":false,"accountTokenReady":false,"session":{"active":false}}}"""
    val envelope = """{"ok":true,"result":{"configured":true,"nodes":[$macMini,$xiaomiTv,$standbyLaptop,$unconfigured,$tokenMissing]}}"""

    val display = TakuConnectTile.display(envelope)
    assertEquals(3, display.readyDevices)
    assertEquals(2, display.onlineDevices)
    assertTrue(display.active)
  }

  @Test fun anEmptyListIsZeroDevicesNotAFailure() {
    val display = TakuConnectTile.display("""{"ok":true,"result":{"configured":false,"nodes":[]}}""")
    assertEquals(0, display.readyDevices)
    assertEquals(0, display.onlineDevices)
    assertFalse(display.active)
  }

  @Test fun aGatewayErrorDegradesToThePlainTitle() {
    val display = TakuConnectTile.display("""{"ok":false,"error":{"code":"GATEWAY_UNAVAILABLE"}}""")
    assertNull(display.readyDevices)
    assertNull(display.onlineDevices)
    assertFalse(display.active)
  }

  @Test fun anUnreadableResponseDegradesToThePlainTitle() {
    assertNull(TakuConnectTile.display(null).readyDevices)
    assertNull(TakuConnectTile.display("not json").readyDevices)
    assertNull(TakuConnectTile.display("""{"ok":true,"result":{}}""").readyDevices)
    assertNull(TakuConnectTile.display("""{"result":{"nodes":[{"id":"a"}]}}""").readyDevices)
    assertNull(TakuConnectTile.display("""{"ok":true,"result":{"nodes":{"id":"a"}}}""").readyDevices)
  }

  @Test fun malformedAndDisabledEntriesAreSkipped() {
    val nodes = """[{"id":"disabled","enabled":false,"secretReady":true},{"id":""},null,"x",[true],{"id":"ok","poll":{"ok":true}}]"""
    val display = TakuConnectTile.display("""{"ok":true,"result":{"nodes":$nodes}}""")
    assertEquals(1, display.readyDevices)
    assertEquals(1, display.onlineDevices)
  }

  @Test fun clickOpensTheConnectOrbitInThisApp() {
    val launch = TakuConnectTile.launch("org.agentos.agent")
    assertEquals(Intent.ACTION_VIEW, launch.action)
    assertEquals("taku-agent://connect", launch.uri)
    assertEquals("org.agentos.agent", launch.packageName)
    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, launch.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP, launch.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)
  }
}
