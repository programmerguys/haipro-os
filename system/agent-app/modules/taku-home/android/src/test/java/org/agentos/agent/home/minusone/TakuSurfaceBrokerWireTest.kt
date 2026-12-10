package org.agentos.agent.home.minusone

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pins Home's wire constants to `surface-broker.contract.json`; taku-agent pins its copy too. */
class TakuSurfaceBrokerWireTest {
  private val contract = JSONObject(File("../surface-broker.contract.json").readText())

  @Test fun identityMatchesTheContract() {
    assertEquals(contract.getString("descriptor"), TakuSurfaceBrokerWire.DESCRIPTOR)
    assertEquals(contract.getString("clientDescriptor"), TakuSurfaceBrokerWire.CLIENT_DESCRIPTOR)
    assertEquals(contract.getInt("version"), TakuSurfaceBrokerWire.VERSION)
    assertEquals(contract.getString("serviceClass"), TakuSurfaceBrokerWire.SERVICE_CLASS)
    assertEquals(contract.getString("component"), TakuSurfaceBrokerWire.COMPONENT)
    assertEquals(contract.getInt("minSdk"), TakuSurfaceBrokerWire.MIN_SDK)
    assertEquals(contract.getInt("blurRadiusPx").toFloat(), MinusOneMotion.BLUR_RADIUS_PX, 0f)
  }

  @Test fun transactionCodesMatchTheContract() {
    val broker = contract.getJSONObject("broker")
    assertEquals(broker.getInt("ATTACH"), TakuSurfaceBrokerWire.ATTACH)
    assertEquals(broker.getInt("UPDATE_VIEWPORT"), TakuSurfaceBrokerWire.UPDATE_VIEWPORT)
    assertEquals(broker.getInt("SET_VISIBILITY"), TakuSurfaceBrokerWire.SET_VISIBILITY)
    assertEquals(broker.getInt("DETACH"), TakuSurfaceBrokerWire.DETACH)
    assertEquals(broker.getInt("IME_STATE"), TakuSurfaceBrokerWire.IME_STATE)
    assertEquals(5, broker.length())
    val client = contract.getJSONObject("client")
    assertEquals(client.getInt("ON_SURFACE"), TakuSurfaceBrokerWire.ON_SURFACE)
    assertEquals(client.getInt("ON_ERROR"), TakuSurfaceBrokerWire.ON_ERROR)
    assertEquals(client.getInt("ON_IME_REQUEST"), TakuSurfaceBrokerWire.ON_IME_REQUEST)
    assertEquals(3, client.length())
  }

  @Test fun errorCodesMatchTheContract() {
    val errors = contract.getJSONObject("errors")
    assertEquals(errors.getInt("UNSUPPORTED_SDK"), TakuSurfaceBrokerWire.ERR_UNSUPPORTED_SDK)
    assertEquals(errors.getInt("NO_REACT_HOST"), TakuSurfaceBrokerWire.ERR_NO_REACT_HOST)
    assertEquals(errors.getInt("SURFACE_CREATE_FAILED"), TakuSurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED)
    assertEquals(errors.getInt("BAD_VIEWPORT"), TakuSurfaceBrokerWire.ERR_BAD_VIEWPORT)
    assertEquals(errors.getInt("VERSION_MISMATCH"), TakuSurfaceBrokerWire.ERR_VERSION_MISMATCH)
    assertEquals(errors.getInt("EVICTED"), TakuSurfaceBrokerWire.ERR_EVICTED)
    assertEquals(6, errors.length())
  }

  @Test fun onlySdkAndVersionErrorsArePermanent() {
    val permanent = (0..10).filter { TakuSurfaceBrokerWire.isPermanent(it) }
    assertEquals(listOf(TakuSurfaceBrokerWire.ERR_UNSUPPORTED_SDK, TakuSurfaceBrokerWire.ERR_VERSION_MISMATCH), permanent)
  }

  @Test fun everyHomeToBrokerCallIsOneWay() {
    val source = File("src/main/java/org/agentos/agent/home/minusone/TakuSurfaceBrokerClient.kt").readText()
    val transacts = Regex("""\.transact\(([^)]*)\)""").findAll(source).map { it.groupValues[1] }.toList()
    assertEquals(1, transacts.size)
    assertTrue(transacts.single(), transacts.single().endsWith("IBinder.FLAG_ONEWAY"))
  }

  @Test fun viewportValidity() {
    assertTrue(SurfaceViewport(1, 1, 1).valid)
    assertFalse(SurfaceViewport(0, 1, 1).valid)
    assertFalse(SurfaceViewport(1, 0, 1).valid)
    assertFalse(SurfaceViewport(1, 1, 0).valid)
    assertFalse(SurfaceViewport(1, 1, 1, imeBottomPx = -1).valid)
  }

  /**
   * ON_IME_REQUEST carries the embedded window's focus as an appended int (the -1 Backspace fix). Home must read it
   * only when present, so a provider from before the flag still works within version 2.
   */
  @Test fun imeRequestReadsTheAppendedWindowFocusOnlyWhenPresent() {
    assertTrue(contract.getJSONObject("clientPayloads").getString("ON_IME_REQUEST").contains("embeddedWindowFocused"))
    val client = File("src/main/java/org/agentos/agent/home/minusone/TakuSurfaceBrokerClient.kt").readText()
    assertTrue(client.contains("data.dataAvail() >= 4 && data.readInt() != 0"))
    assertTrue(client.contains("listener.onImeRequest(show, embeddedFocused)"))
  }
}
