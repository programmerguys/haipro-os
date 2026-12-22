// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.ui.onboarding

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.interfaces.fabric.ReactSurface
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.agentos.agent.home.livehome.HomeFrameHold
import org.agentos.agent.home.livehome.LiveHomeHost
import org.agentos.agent.home.onboarding.OnboardingRepository

/** HomeActivity owns the shared ReactHost lifecycle. This mount owns just its Fabric surface. */
internal class LiveOnboardMount {
  enum class Phase { STARTING, READY, FALLBACK }

  private val id = UUID.randomUUID().toString()
  val phase = MutableStateFlow(Phase.STARTING)
  private var reactHost: ReactHost? = null
  private var surface: ReactSurface? = null
  private var frameHold: HomeFrameHold? = null
  // ReactHost restarts the same attached surface on a bundle reload. Require a fresh ready signal.
  private val beforeReload: () -> Unit = { phase.compareAndSet(Phase.READY, Phase.STARTING) }

  fun isCurrent(): Boolean = synchronized(Companion) { current?.get() === this }

  fun start(activity: Activity, topInset: Double, bottomInset: Double): View {
    synchronized(Companion) {
      current?.get()?.phase?.value = Phase.FALLBACK
      current = WeakReference(this)
    }
    try {
      val host = checkNotNull((activity.application as? ReactApplication)?.reactHost)
      val props = Bundle().apply {
        putString("onboardId", id)
        putDouble("topInset", topInset)
        putDouble("bottomInset", bottomInset)
      }
      reactHost = host
      host.addBeforeDestroyListener(beforeReload)
      val created = host.createSurface(activity, LiveHomeHost.COMPONENT, props)
      surface = created
      val view = checkNotNull(created.view)
      val task = created.start()
      if (!task.isFaulted() && !task.isCancelled()) {
        frameHold = HomeFrameHold(activity, view,
          visible = { isCurrent() && phase.value != Phase.FALLBACK },
          ready = { phase.value == Phase.READY &&
            view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_AUTO })
        return view
      }
    } catch (_: RuntimeException) {
      // Home must remain usable even if its shared ReactHost cannot start.
    }
    phase.value = Phase.FALLBACK
    return FrameLayout(activity)
  }

  fun release() {
    synchronized(Companion) {
      if (current?.get() === this) current = null
    }
    frameHold?.dispose()
    frameHold = null
    reactHost?.removeBeforeDestroyListener(beforeReload)
    reactHost = null
    val old = surface ?: return
    surface = null
    runCatching { old.stop() }
  }

  companion object {
    private var current: WeakReference<LiveOnboardMount>? = null

    /** Expo calls this synchronously on the JS thread. Never touch a View on that thread. */
    @Synchronized fun signal(surfaceId: String, status: String): Boolean {
      val mount = current?.get()?.takeIf { it.id == surfaceId } ?: return false
      return when (status) {
        "ready" -> mount.phase.compareAndSet(Phase.STARTING, Phase.READY) || mount.phase.value == Phase.READY
        "fallback" -> mount.phase.compareAndSet(Phase.STARTING, Phase.FALLBACK) ||
          mount.phase.compareAndSet(Phase.READY, Phase.FALLBACK)
        else -> false
      }
    }
  }
}

/** A failed mount yields to Home for the session, without completing or clearing the user's flow. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LiveOnboardLayer(activity: Activity, repository: OnboardingRepository) {
  val mount = remember(activity) { LiveOnboardMount() }
  val phase by mount.phase.collectAsState()
  val ready = phase == LiveOnboardMount.Phase.READY
  val density = LocalDensity.current
  val top = WindowInsets.statusBarsIgnoringVisibility.getTop(density) / density.density.toDouble()
  val bottom = WindowInsets.navigationBars.getBottom(density) / density.density.toDouble()
  BackHandler {
    if (ready) (activity.application as? ReactApplication)?.reactHost?.onBackPressed()
  }
  if (phase == LiveOnboardMount.Phase.FALLBACK) {
    LaunchedEffect(mount, repository) {
      if (mount.isCurrent()) repository.hideForSession()
    }
  } else if (!ready) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(mount, lifecycle) {
      // A stopped Home can suspend the JS frame clock. Wait for a visible launch attempt.
      lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        delay(FIRST_FRAME_TIMEOUT_MS)
        mount.phase.compareAndSet(LiveOnboardMount.Phase.STARTING, LiveOnboardMount.Phase.FALLBACK)
      }
    }
  }
  key(mount) {
    AndroidView(
      // Keep Fabric attached and laid out so onLayout can acknowledge each new bundle.
      modifier = Modifier.fillMaxSize()
        .graphicsLayer { alpha = if (ready) 1f else 0f }
        .pointerInput(ready) {
          if (!ready) awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
          }
        },
      factory = { mount.start(activity, top, bottom) },
      onReset = null,
      update = {
        it.importantForAccessibility = if (ready) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      },
      onRelease = { mount.release() },
    )
  }
}

private const val FIRST_FRAME_TIMEOUT_MS = 8_000L
