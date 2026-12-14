package org.agentos.agent.home.ui

internal object SingleHomePress {
  const val HOLD_MS = 400L
  fun cancel(armed: Boolean, upwardDp: Float) = !upwardDp.isFinite() || if (armed) upwardDp > 48f else upwardDp >= 64f
}
