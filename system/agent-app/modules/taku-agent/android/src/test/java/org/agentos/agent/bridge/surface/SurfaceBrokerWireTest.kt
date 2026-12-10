package org.agentos.agent.bridge.surface

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pins the provider's wire constants to Home's `surface-broker.contract.json`. */
class SurfaceBrokerWireTest {
  private val contract = JSONObject(File("../../taku-home/surface-broker.contract.json").readText())
  private val sources = File("src/main/java/org/agentos/agent/bridge/surface")

  @Test fun identityMatchesTheContract() {
    assertEquals(contract.getString("descriptor"), SurfaceBrokerWire.DESCRIPTOR)
    assertEquals(contract.getString("clientDescriptor"), SurfaceBrokerWire.CLIENT_DESCRIPTOR)
    assertEquals(contract.getInt("version"), SurfaceBrokerWire.VERSION)
    assertEquals(contract.getString("component"), SurfaceBrokerWire.COMPONENT)
    assertEquals(contract.getInt("minSdk"), SurfaceBrokerWire.MIN_SDK)
    assertEquals(contract.getString("serviceClass"), TakuSurfaceBrokerService::class.java.name)
  }

  @Test fun codesMatchTheContract() {
    val broker = contract.getJSONObject("broker")
    assertEquals(
      listOf(broker.getInt("ATTACH"), broker.getInt("UPDATE_VIEWPORT"), broker.getInt("SET_VISIBILITY"), broker.getInt("DETACH"), broker.getInt("IME_STATE")),
      listOf(SurfaceBrokerWire.ATTACH, SurfaceBrokerWire.UPDATE_VIEWPORT, SurfaceBrokerWire.SET_VISIBILITY, SurfaceBrokerWire.DETACH, SurfaceBrokerWire.IME_STATE),
    )
    val client = contract.getJSONObject("client")
    assertEquals(
      listOf(client.getInt("ON_SURFACE"), client.getInt("ON_ERROR"), client.getInt("ON_IME_REQUEST")),
      listOf(SurfaceBrokerWire.ON_SURFACE, SurfaceBrokerWire.ON_ERROR, SurfaceBrokerWire.ON_IME_REQUEST),
    )
    val errors = contract.getJSONObject("errors")
    assertEquals(
      listOf("UNSUPPORTED_SDK", "NO_REACT_HOST", "SURFACE_CREATE_FAILED", "BAD_VIEWPORT", "VERSION_MISMATCH", "EVICTED").map { errors.getInt(it) },
      listOf(SurfaceBrokerWire.ERR_UNSUPPORTED_SDK, SurfaceBrokerWire.ERR_NO_REACT_HOST, SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED,
        SurfaceBrokerWire.ERR_BAD_VIEWPORT, SurfaceBrokerWire.ERR_VERSION_MISMATCH, SurfaceBrokerWire.ERR_EVICTED),
    )
  }

  /** Red line 1: the broker adds surfaces to the one application ReactHost; it never builds a host. */
  @Test fun providerNeverCreatesAReactHost() {
    val forbidden = listOf("ReactHostImpl(", "DefaultReactHost", "getDefaultReactHost", "ReactNativeHost(", "ReactInstanceManager", "TakuReactHost(")
    val files = sources.listFiles { f -> f.extension == "kt" }!!.toList()
    assertTrue(files.size >= 4)
    for (file in files) {
      val text = file.readText()
      for (word in forbidden) assertFalse("${file.name} must not use $word", text.contains(word))
    }
    val service = File(sources, "TakuSurfaceBrokerService.kt").readText()
    assertTrue(service.contains("(context.applicationContext as? ReactApplication)?.reactHost"))
  }

  /** The broker does not touch the hot-bundle core (M1.x owns those files). */
  @Test fun providerDoesNotReachIntoHotBundle() {
    for (file in sources.listFiles { f -> f.extension == "kt" }!!) {
      assertFalse(file.name, file.readText().contains("bridge.hotbundle"))
    }
  }

  @Test fun callbacksToHomeAreOneWay() {
    val service = File(sources, "TakuSurfaceBrokerService.kt").readText()
    val transacts = Regex("""\.transact\(([^)]*)\)""").findAll(service).map { it.groupValues[1] }.toList()
    assertEquals(1, transacts.size)
    assertTrue(transacts.single().endsWith("IBinder.FLAG_ONEWAY"))
  }

  @Test fun viewportValidity() {
    assertTrue(Viewport(1, 1, 1, 0).valid)
    assertFalse(Viewport(1, 1, 1, -1).valid)
    assertFalse(Viewport(0, 1, 1, 0).valid)
  }

  /** ON_IME_REQUEST writes show, then the embedded window's focus (contract clientPayloads), in that order. */
  @Test fun imeRequestAppendsTheEmbeddedWindowFocus() {
    assertTrue(contract.getJSONObject("clientPayloads").getString("ON_IME_REQUEST").contains("embeddedWindowFocused"))
    val service = File(sources, "TakuSurfaceBrokerService.kt").readText()
    val send = service.substringAfter("override fun onImeRequest(show: Boolean, windowFocused: Boolean)").substringBefore("}")
    assertTrue(send, send.indexOf("writeInt(if (show) 1 else 0)") in 0 until send.indexOf("writeInt(if (windowFocused) 1 else 0)"))
    assertTrue(service.contains("onImeRequest(editing, root.hasWindowFocus())"))
  }

  /** The release blocks refocus and detaches the keyboard (EmbeddedFieldRelease), never a bare clearFocus. */
  @Test fun clearInputFocusDetachesTheKeyboard() {
    val service = File(sources, "TakuSurfaceBrokerService.kt").readText()
    assertTrue(service.contains("override fun clearInputFocus() = EmbeddedFieldRelease.release("))
    assertTrue(service.contains("FOCUS_BLOCK_DESCENDANTS"))
    assertTrue(service.contains("hideSoftInputFromWindow(root.windowToken, 0)"))
    assertFalse(service.contains("override fun clearInputFocus() { root.findFocus()?.clearFocus() }"))
  }
}
