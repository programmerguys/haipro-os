package org.agentos.agent.bridge.surface

/**
 * Provider-side copy of the `TakuSurfaceBroker` wire constants. The single definition is
 * `modules/taku-home/surface-broker.contract.json`; `SurfaceBrokerWireTest` pins these values to it
 * (taku-home pins its own copy the same way), so the two modules cannot drift apart silently.
 */
object SurfaceBrokerWire {
  const val DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceBroker"
  const val CLIENT_DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceClient"
  const val VERSION = 2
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

/**
 * The embedded surface's size and density, and how far the keyboard ([imeBottomPx]) and the
 * navigation bar ([navBottomPx]) cover its bottom edge. Home measures both against the SurfaceView's
 * own bottom; the keyboard's overlap already includes the navigation bar it sits over.
 */
data class Viewport(val widthPx: Int, val heightPx: Int, val densityDpi: Int, val imeBottomPx: Int, val navBottomPx: Int = 0) {
  val valid: Boolean get() = widthPx > 0 && heightPx > 0 && densityDpi > 0 && imeBottomPx >= 0 && navBottomPx >= 0

  /**
   * The chat clears the navigation bar itself ([navigationBarDp], its safe-area bottom), so the
   * embedded root is padded only by the part of the keyboard above that: keyboard shown, the composer
   * ends up right above the keyboard (padding + bar = keyboard); hidden, right above the bar. Padding
   * by the whole keyboard would stack the bar on top of it, a bar-high gap above the keyboard.
   */
  val rootPaddingPx: Int get() = (imeBottomPx - navBottomPx).coerceAtLeast(0)

  /** The navigation bar in dp, the chat's bottom safe-area inset (initial prop `navigationBarBottom`). */
  val navigationBarDp: Double get() = if (densityDpi > 0) navBottomPx * 160.0 / densityDpi else 0.0
}
