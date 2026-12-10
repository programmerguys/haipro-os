// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import android.content.res.Configuration
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.InvocationScreenshot
import org.agentos.agent.home.fusion.core.FusionAppearance
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * FM-2's [FusionSeams.ComposerAccessory]: the quote label floating 8 dp above the ask bar (frame a2), in place of the
 * screenshot chip inside it.
 *
 * When it shows (the same promise rule as today's chip, so the label never claims a screen the message will not carry):
 * - a side-key invocation: the bar is in quick dispatch and the gateway kept *this* invocation's screenshot;
 * - an entry part's target (FM-4): from the moment the bar opened with it.
 * After × it is gone for this message. It stays while dictating (frame a2 shows it over the waveform).
 */
internal class AskAccessory(
  private val targets: AskTargets,
  private val quickDispatch: StateFlow<Boolean>,
  private val attached: StateFlow<InvocationScreenshot.Attached<*>?>,
  private val onRemove: () -> Unit,
) : FusionSeams.ComposerAccessory {

  @Composable
  override fun active(): Boolean {
    val current by targets.state.collectAsState()
    val quick by quickDispatch.collectAsState()
    val shot by attached.collectAsState()
    return shows(current, quick, shot?.invocationId)
  }

  @Composable
  override fun Draw(scope: BoxScope, field: FusionSeams.ComposerField) {
    val current by targets.state.collectAsState()
    val label = RefLabels.label(current, words()) ?: return
    val dark = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val theme = FusionAppearance.resolve(FusionAppearance.Surface.OverApp, systemDark = dark, chatDark = false, policy = FusionHost.policy)
    val colors = if (theme == FusionAppearance.Theme.Dark) RefTagColors.Dark else RefTagColors.Light
    val gap = with(LocalDensity.current) { FusionTokens.Size.Ref.aboveBar.toPx() }
    FusionRefTag(
      label, colors, stringResource(R.string.fusion_ask_remove_reference), onRemove,
      Modifier
        // Bottom edge 8 dp above the field's top, left edge on the field's; never wider than the field.
        .layout { measurable, constraints ->
          val maxWidth = field.width.roundToInt().coerceAtLeast(0)
          val placeable = measurable.measure(Constraints(maxWidth = maxWidth, maxHeight = constraints.maxHeight))
          layout(placeable.width, placeable.height) {
            placeable.place(field.left.roundToInt(), (field.top - gap - placeable.height).roundToInt())
          }
        }
        .graphicsLayer { alpha = field.alpha },
    )
  }

  @Composable
  private fun words(): RefLabels.Words {
    val res = LocalContext.current.resources
    return RefLabels.Words(
      windowContent = { n -> res.getString(R.string.fusion_ask_window_content, n) },
      windowScreenshot = stringResource(R.string.fusion_ask_window_screenshot),
      currentScreen = stringResource(R.string.fusion_ask_current_screen),
      writable = stringResource(R.string.fusion_ask_writable),
      fieldAtCursor = stringResource(R.string.fusion_ask_field_at_cursor),
      selectionChars = { n -> res.getString(R.string.fusion_ask_selection_chars, n) },
      shareCount = { n -> res.getString(R.string.fusion_ask_share_count, n) },
    )
  }

  companion object {
    /** Whether the label shows for [current] (see the class comment). Pure. */
    fun shows(current: AskTargets.Current?, quickDispatch: Boolean, attachedInvocation: String?): Boolean = when {
      current == null || current.detached -> false
      current.source == AskTargets.Source.Intent -> current.target != null
      else -> quickDispatch && attachedInvocation != null && attachedInvocation == current.invocation
    }
  }
}
