// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

/**
 * Android may start the app for a provider long before either the broker or React is running.
 * Keep one retry only for that gap. No manager, loading hook or key is ever replaced.
 */
internal class DelegatedTrustStartup {
  var started: Boolean = false
    private set
  private var pending: ((Boolean) -> Unit)? = null

  @Synchronized
  fun start(
    fixed: TrustAnchors,
    delegated: Boolean,
    disabled: () -> Boolean,
    read: () -> TrustAnchors?,
    install: (TrustAnchors) -> Unit,
  ) {
    if (started) return
    started = true
    if (!delegated) return install(fixed)
    // A delegated build may have healthy slots signed by the absent device key. Fixed
    // system keys alone would make the manager reject those slots and persist a rollback.
    // Empty trust launches the APK without opening the slot transaction for this process.
    if (disabled()) return install(TrustAnchors.EMPTY)
    val device = read()
    if (device != null) return install(TrustAnchors.merge(device, fixed))
    pending = { mayRetry ->
      val retried = if (mayRetry && !disabled()) read() else null
      install(if (retried == null) TrustAnchors.EMPTY else TrustAnchors.merge(retried, fixed))
    }
  }

  /** Expo can allocate the host while native Home is still running without JS. Installing a
   * lazy loader must not spend the single broker retry, select a slot or arm a launch. */
  @Synchronized
  fun loaderEligible(debug: Boolean, enabled: () -> Boolean): Boolean =
    !debug && (pending != null || enabled())

  @Synchronized
  fun beforeLoad(mayRetry: Boolean) {
    val finish = pending ?: return
    pending = null // consume before invoking callbacks, including a failing or reentrant one
    finish(mayRetry)
  }
}
