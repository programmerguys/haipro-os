package org.agentos.agent.home.vision

import android.content.Context
import android.widget.ImageView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The call sheet's camera thumbnail, drawn from [LiveVision.preview] in this process: the frames
 * the model sees, never sent through the JS bridge and never a second camera client. The front
 * lens is mirrored here only (what users expect of a selfie view); frames sent stay unmirrored.
 */
class LiveVisionPreviewView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val image = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
  }
  private var scope: CoroutineScope? = null
  private var watch: Job? = null

  init { addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    val next = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    scope = next
    watch = next.launch {
      LiveVision.preview.combine(LiveVision.state) { bitmap, state -> bitmap to (state.facing == "front") }
        .collect { (bitmap, front) ->
          image.scaleX = if (front) -1f else 1f
          image.setImageBitmap(bitmap)
        }
    }
  }

  override fun onDetachedFromWindow() {
    watch?.cancel(); watch = null
    scope?.cancel(); scope = null
    image.setImageBitmap(null)
    super.onDetachedFromWindow()
  }
}
