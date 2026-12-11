package org.agentos.agent.bridge.liveshell.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickSwitchboardTest {
  /** Stands in for CameraAccessException / Settings.SettingNotFoundException: AndroidException extends java.lang.Exception. */
  private class FakeCheckedException : Exception("checked")

  /** A platform whose switches settle only when [settle] says so, and whose fields can be made to throw. */
  private class FakePlatform : QuickPlatform {
    val switches = mutableMapOf(
      QuickKey.WIFI to false, QuickKey.BLUETOOTH to true, QuickKey.FLASHLIGHT to false,
      QuickKey.DND to false, QuickKey.AIRPLANE to false,
    )
    val requested = mutableMapOf<QuickKey, Boolean>()
    /** Keys whose writes apply at once; the rest wait for [settle]. */
    val immediate = mutableSetOf(QuickKey.FLASHLIGHT, QuickKey.DND)
    val throwing = mutableSetOf<String>()
    /** Fields that throw a checked exception (AndroidException-style), not a RuntimeException. */
    val throwingChecked = mutableSetOf<String>()
    val outcomes = mutableMapOf<QuickKey, WriteOutcome>()
    var brightness = 0.5
    var volumes = mutableMapOf(VolumeStream.MEDIA to 0.3, VolumeStream.RING to 0.7)
    var writeBrightness: () -> WriteOutcome = { WriteOutcome.Applied }

    fun settle(key: QuickKey) { requested[key]?.let { switches[key] = it } }

    private fun check(field: String) {
      if (field in throwing) throw SecurityException("no")
      if (field in throwingChecked) throw FakeCheckedException()
    }

    override fun readSwitch(key: QuickKey): Boolean { check(key.wire); return switches.getValue(key) }
    override fun writeSwitch(key: QuickKey, on: Boolean): WriteOutcome {
      outcomes[key]?.let { return it }
      requested[key] = on
      if (key in immediate) switches[key] = on
      return WriteOutcome.Applied
    }
    override fun readBrightness(): Double { check("brightness"); return brightness }
    override fun readAutoBrightness(): Boolean { check("autoBrightness"); return false }
    override fun writeBrightness(value: Double): WriteOutcome { brightness = value; return writeBrightness() }
    override fun readVolume(stream: VolumeStream): Double { check("volume.${stream.wire}"); return volumes.getValue(stream) }
    override fun writeVolume(stream: VolumeStream, value: Double): WriteOutcome {
      if (stream == VolumeStream.RING && "ringWrite" in throwing) throw SecurityException("dnd")
      volumes[stream] = value; return WriteOutcome.Applied
    }
    override fun readBattery(): Battery { check("battery"); return Battery(0.42, true) }
  }

  private var now = 1_000L
  private val platform = FakePlatform()
  private val board = QuickSwitchboard(platform, clock = { now }, pendingTimeoutMs = 5_000)

  @Test fun `the snapshot has every field in the JS shape`() {
    val map = board.snapshot().toMap()
    assertEquals(false, map["wifi"]); assertEquals(true, map["bluetooth"]); assertEquals(false, map["airplane"])
    assertEquals(0.5, map["brightness"])
    assertEquals(mapOf("media" to 0.3, "ring" to 0.7), map["volume"])
    assertEquals(mapOf("level" to 0.42, "charging" to true), map["battery"])
    assertEquals(emptyList<String>(), map["pending"])
    assertEquals(emptyList<String>(), map["degraded"])
  }

  @Test fun `a field that throws reads null and is listed as degraded while the rest still answer`() {
    platform.throwing += listOf("bluetooth", "battery", "volume.ring")
    val state = board.snapshot()
    assertNull(state.switches[QuickKey.BLUETOOTH])
    assertNull(state.battery)
    assertNull(state.volumes[VolumeStream.RING])
    assertEquals(0.3, state.volumes[VolumeStream.MEDIA])
    assertEquals(false, state.switches[QuickKey.WIFI])
    assertEquals(listOf("bluetooth:SecurityException", "volume.ring:SecurityException", "battery:SecurityException"), state.degraded)
  }

  @Test fun `an immediate switch answers applied and is never pending`() {
    val result = board.toggle("flashlight", true)
    assertEquals(ToggleResult.APPLIED, result.status)
    assertTrue(result.ok)
    assertEquals(true, board.snapshot().switches[QuickKey.FLASHLIGHT])
    assertTrue(board.snapshot().pending.isEmpty())
  }

  @Test fun `an async switch stays pending at its target until the platform shows it`() {
    val result = board.toggle("wifi", true)
    assertEquals(ToggleResult.PENDING, result.status)
    var state = board.snapshot()
    assertEquals(true, state.switches[QuickKey.WIFI])
    assertEquals(setOf(QuickKey.WIFI), state.pending)
    assertEquals(6_000L, board.nextDeadline())
    platform.settle(QuickKey.WIFI)
    state = board.snapshot()
    assertEquals(true, state.switches[QuickKey.WIFI])
    assertTrue(state.pending.isEmpty())
    assertNull(board.nextDeadline())
  }

  @Test fun `a pending switch that never settles falls back to the real value and reports the timeout once`() {
    board.toggle("wifi", true)
    now += 5_000
    val state = board.snapshot()
    assertEquals(false, state.switches[QuickKey.WIFI])
    assertEquals(setOf(QuickKey.WIFI), state.timedOut)
    assertTrue(board.snapshot().timedOut.isEmpty())
  }

  @Test fun `a toggle without a value flips the current value, or the pending target`() {
    assertEquals(true, board.toggle("wifi", null).value)
    // Still pending at true: a second tap flips the target, not the stale platform value.
    assertEquals(false, board.toggle("wifi", null).value)
  }

  @Test fun `a toggle without a value on an unreadable switch is invalid, not a guess`() {
    platform.throwing += "airplane"
    val result = board.toggle("airplane", null)
    assertEquals(ToggleResult.INVALID, result.status)
    assertEquals("currentUnknown", result.reason)
  }

  @Test fun `unknown keys and streams and non-finite values are invalid and never reach the platform`() {
    assertEquals(ToggleResult.INVALID, board.toggle("nfc", true).status)
    assertEquals(ToggleResult.INVALID, board.toggle(null, true).status)
    assertEquals(ToggleResult.INVALID, board.setVolume("alarm", 0.5).status)
    assertEquals(ToggleResult.INVALID, board.setBrightness(Double.NaN).status)
    assertEquals(ToggleResult.INVALID, board.setVolume("media", Double.POSITIVE_INFINITY).status)
    assertEquals(0.5, platform.brightness, 0.0)
  }

  @Test fun `a refused write answers needsUser with the settings screen and clears any pending target`() {
    board.toggle("wifi", true)
    platform.outcomes[QuickKey.WIFI] = WriteOutcome.NeedsUser("android.settings.panel.action.WIFI", "platformRefused")
    val result = board.toggle("wifi", false)
    assertEquals(ToggleResult.NEEDS_USER, result.status)
    assertFalse(result.ok)
    assertEquals("android.settings.panel.action.WIFI", result.settingsAction)
    assertTrue(board.snapshot().pending.isEmpty())
  }

  @Test fun `a write that throws answers denied or unsupported instead of crashing`() {
    platform.throwing += "ringWrite"
    assertEquals(ToggleResult.DENIED, board.setVolume("ring", 0.2).status)
    platform.writeBrightness = { throw IllegalStateException("oem") }
    val result = board.setBrightness(0.9)
    assertEquals(ToggleResult.UNSUPPORTED, result.status)
    assertEquals("IllegalStateException", result.reason)
  }

  @Test fun `a checked exception on read or write degrades instead of escaping`() {
    platform.throwingChecked += listOf("wifi", "brightness")
    val state = board.snapshot()
    assertNull(state.switches[QuickKey.WIFI])
    assertNull(state.brightness)
    assertEquals(listOf("wifi:FakeCheckedException", "brightness:FakeCheckedException"), state.degraded)
    platform.writeBrightness = { throw FakeCheckedException() }
    val result = board.setBrightness(0.4)
    assertEquals(ToggleResult.UNSUPPORTED, result.status)
    assertEquals("FakeCheckedException", result.reason)
  }

  @Test fun `brightness and volume are clamped to 0-1`() {
    assertEquals(1.0, board.setBrightness(3.0).value)
    assertEquals(0.0, board.setVolume("media", -1.0).value)
    platform.brightness = Double.NaN
    assertEquals(0.0, board.snapshot().brightness)
  }

  @Test fun `changed answers only when something visible changed`() {
    assertTrue(board.changed() != null)
    assertNull(board.changed())
    platform.brightness = 0.8
    assertEquals(0.8, board.changed()?.brightness)
    assertNull(board.changed())
  }
}
