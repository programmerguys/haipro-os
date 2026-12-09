package org.agentos.agent.home.minusone

/**
 * The -1 page's side of the `TakuSurfaceBroker` Binder contract
 * (`modules/taku-home/surface-broker.contract.json` is the single wire definition).
 *
 * The broker lives next to the one hot React core (`ReactApplication.reactHost`) and hands Home a
 * `SurfaceControlViewHost.SurfacePackage` that draws the `MinusOneFeed` React surface. Home only
 * owns a `SurfaceView`, a fixed blur and an alpha; it never runs the feed's business logic.
 *
 * Every Home → broker call is one-way: the launcher's UI thread never waits on the provider, so a
 * slow or dead provider cannot stall a 120 Hz frame or take the desktop down with it.
 */
object TakuSurfaceBrokerWire {
  const val DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceBroker"
  const val CLIENT_DESCRIPTOR = "org.agentos.agent.surface.ITakuSurfaceClient"
  const val VERSION = 2
  /** Bound by class name: taku-home does not link against the provider module. */
  const val SERVICE_CLASS = "org.agentos.agent.bridge.surface.TakuSurfaceBrokerService"
  const val COMPONENT = "MinusOneFeed"
  /** `InputTransferToken` hosting and `WindowManager.transferTouchGesture` (the swipe hand-off) need API 35. */
  const val MIN_SDK = 35

  // Home → broker (all FLAG_ONEWAY). Every transaction starts with the interface token and the
  // caller's client binder, which keys the caller's session on the provider side.
  const val ATTACH = 1          // client, host InputTransferToken (parcelable), displayId, viewport, version
  const val UPDATE_VIEWPORT = 2 // client, viewport
  const val SET_VISIBILITY = 3  // client, visible (int), progress (float)
  const val DETACH = 4          // client
  const val IME_STATE = 5       // client, shown (int)

  // Broker → Home client (all FLAG_ONEWAY).
  const val ON_SURFACE = 1      // sessionId (long), SurfacePackage (presence int + parcelable)
  const val ON_ERROR = 2        // code (int)
  const val ON_IME_REQUEST = 3  // show (int)

  const val ERR_UNSUPPORTED_SDK = 1
  const val ERR_NO_REACT_HOST = 2
  const val ERR_SURFACE_CREATE_FAILED = 3
  const val ERR_BAD_VIEWPORT = 4
  const val ERR_VERSION_MISMATCH = 5
  const val ERR_EVICTED = 6

  /** Errors that no retry can fix: the shell stays on its placeholder and stops reconnecting. */
  fun isPermanent(code: Int): Boolean = code == ERR_UNSUPPORTED_SDK || code == ERR_VERSION_MISMATCH
}

/**
 * What the embedded surface needs to lay out: its pixel size, density, and how far the keyboard
 * ([imeBottomPx]) and the navigation bar ([navBottomPx]) cover its bottom edge (MinusOneInsets).
 * The keyboard overlap already includes the navigation bar it sits over; the provider never adds the two.
 */
data class SurfaceViewport(val widthPx: Int, val heightPx: Int, val densityDpi: Int, val imeBottomPx: Int = 0, val navBottomPx: Int = 0) {
  val valid: Boolean get() = widthPx > 0 && heightPx > 0 && densityDpi > 0 && imeBottomPx >= 0 && navBottomPx >= 0
}

/**
 * Home → broker operations, Binder-free so the shell's state machine is testable on the JVM.
 * Implementations must not block; a thrown exception is treated as a dead broker.
 */
interface TakuSurfaceBroker {
  /** Starts (or restarts) binding; false when the system refused the bind outright. */
  fun bind(): Boolean
  fun unbind()
  fun attach(viewport: SurfaceViewport)
  fun updateViewport(viewport: SurfaceViewport)
  fun setVisibility(visible: Boolean, progress: Float)
  fun detach()
  fun imeState(shown: Boolean)
}
