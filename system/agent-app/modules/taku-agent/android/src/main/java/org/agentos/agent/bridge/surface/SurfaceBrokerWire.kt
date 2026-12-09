package org.agentos.agent.bridge.surface

/**
 * Provider-side copy of the `TakuSurfaceBroker` wire constants. The single definition is
 * `modules/taku-home/surface-broker.contract.json`; `SurfaceBrokerWireTest` pins these values to it
 * (taku-home pins its own copy the same way), so the two modules cannot drift apart silently.
 */
object SurfaceBrokerWire {
  const val DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceBroker"
  const val CLIENT_DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceClient"
  const val VERSION = 1
  const val COMPONENT = "MinusOneFeed"
  const val MIN_SDK = 35

  const val ATTACH = 1
  const val UPDATE_VIEWPORT = 2
  const val SET_VISIBILITY = 3
  const val DETACH = 4
  const val IME_STATE = 5

  const val ON_SURFACE = 1
  const val ON_ERROR = 2
  const val ON_IME_REQUEST = 3

  const val ERR_UNSUPPORTED_SDK = 1
  const val ERR_NO_REACT_HOST = 2
  const val ERR_SURFACE_CREATE_FAILED = 3
  const val ERR_BAD_VIEWPORT = 4
  const val ERR_VERSION_MISMATCH = 5
  const val ERR_EVICTED = 6
}

data class Viewport(val widthPx: Int, val heightPx: Int, val densityDpi: Int, val imeBottomPx: Int) {
  val valid: Boolean get() = widthPx > 0 && heightPx > 0 && densityDpi > 0 && imeBottomPx >= 0
}
