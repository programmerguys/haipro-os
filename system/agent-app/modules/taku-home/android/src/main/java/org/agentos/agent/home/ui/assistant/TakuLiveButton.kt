package org.agentos.agent.home.ui.assistant

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuIcons

/** The hardware overlay opens the panel, and only the panel starts a session. During one, the same long press ends it. */
internal object TakuLiveEntry {
  fun visible(open: Boolean, quickDispatch: Boolean, dictating: Boolean) = open && quickDispatch && !dictating

  /** Leave the input and its draft alone on a refusal. */
  fun openPanel(open: () -> String?, onOpened: () -> Unit): Int? = when (open()) {
    null -> { onOpened(); null }
    "DEVICE_LOCKED" -> R.string.assistant_taku_live_locked
    "VOICE_BUSY" -> R.string.assistant_taku_live_busy
    else -> R.string.assistant_taku_live_unavailable
  }
}

@Composable
internal fun TakuLiveButton(enabled: Boolean, onOpened: () -> Unit) {
  val context = LocalContext.current
  val description = stringResource(R.string.assistant_taku_live_open_a11y)
  TakuButton(
    label = stringResource(R.string.assistant_taku_live_open),
    onClick = {
      val error = TakuLiveEntry.openPanel({ SystemTakuLive.open(context) }, onOpened)
      if (error != null) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
    },
    modifier = Modifier.semantics { contentDescription = description },
    style = ButtonStyle.Primary,
    icon = TakuIcons.Sparkle,
    enabled = enabled,
  )
}
