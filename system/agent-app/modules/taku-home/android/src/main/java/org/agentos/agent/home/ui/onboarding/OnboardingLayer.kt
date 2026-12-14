package org.agentos.agent.home.ui.onboarding

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.caverock.androidsvg.SVG
import kotlinx.coroutines.delay
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.onboarding.Connection
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingService
import org.agentos.agent.home.ui.assistant.WorkingDots

/** The repository controls visibility. Every visible step opens the same hot-reloadable surface. */
@Composable
fun BoxScope.OnboardingLayer(state: OnboardingRepository.State, repository: OnboardingRepository) {
  if (state.step == null) return
  val activity = LocalContext.current.findActivity()
  if (activity == null) {
    LaunchedEffect(repository) { repository.hideForSession() }
    return
  }
  HiddenStatusBar()
  LiveOnboardLayer(activity, repository)
}

/** The following native controls belong to [ServiceSetupActivity], opened independently of Home. */
internal interface ServiceActions {
  val busy: Boolean
  fun copy(label: String, text: String): Boolean
  fun saveKey(service: OnboardingService, key: String, onSaved: () -> Unit, onError: (String) -> Unit)
  /** Starts agy's Google sign-in; Google's page then arrives in the repository state. */
  fun startSignIn()
  /** Sends the code Google showed; a failure goes to [onError] so the field can say why in place. */
  fun submitCode(code: String, onError: (String) -> Unit)
  fun cancelSignIn()
}

/** Opens Google's sign-in page in the browser on this phone. */
internal fun openSignInPage(context: Context, url: String) {
  try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (e: ActivityNotFoundException) {
    Log.w("TakuOnboarding", "no browser for the sign-in page", e)
    Toast.makeText(context, "A browser is required to open this page.", Toast.LENGTH_SHORT).show()
  }
}

internal fun onboardingMessage(code: String) = when (code) {
  "INVALID_KEY" -> "That key doesn’t look right. Paste one complete fal API key."
  "INVALID_CODE" -> "That code doesn’t look right. Paste the code Google shows."
  "KEY_NOT_SAVED", "SETTINGS_WRITE_FAILED" -> "Couldn’t save the key. Try again."
  "AUDIO_UNAVAILABLE" -> "Taku Audio isn’t available right now."
  "TASK_RUNNING", "TASKS_RUNNING" -> "Taku is still finishing a task. Try again in a moment."
  "AI_NOT_CONNECTED", "AGY_SIGN_IN_REQUIRED" -> "Sign in to Gemini first."
  "AGY_NOT_INSTALLED" -> "The Antigravity CLI isn’t installed on this phone."
  "SIGN_IN_NOT_PENDING" -> "This sign-in has ended. Start it again."
  "AGY_STATUS_CHECKING" -> "Still checking your Gemini sign-in. Try again in a moment."
  "GATEWAY_UNAVAILABLE", "AGY_UNAVAILABLE", "AGY_OPERATION_FAILED", "AGY_BINARY_UNTRUSTED" ->
    "Gemini sign-in isn’t available right now. Try again."
  else -> if (code.startsWith("AGY_")) "Gemini sign-in isn’t available right now. Try again." else "Something went wrong. Try again."
}

/**
 * Puts [text] on the clipboard. Android 13+ confirms with its own clipboard preview, so the card
 * only marks the copied item; older releases get a short toast.
 */
internal fun copyText(context: Context, label: String, text: String): Boolean {
  val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
  return try {
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    true
  } catch (e: RuntimeException) {
    Log.w("TakuOnboarding", "could not copy $label", e)
    Toast.makeText(context, "Couldn’t copy. Try again.", Toast.LENGTH_SHORT).show()
    false
  }
}

/** The design shows no status bar while the card covers the top; a swipe still reveals it. */
@Composable
internal fun HiddenStatusBar() {
  val view = LocalView.current
  DisposableEffect(view) {
    val window = view.context.findActivity()?.window
    val controller = window?.let { WindowCompat.getInsetsController(it, view) }
    controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller?.hide(WindowInsetsCompat.Type.statusBars())
    onDispose { controller?.show(WindowInsetsCompat.Type.statusBars()) }
  }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}

private val OnboardingService.label: String get() = when (this) {
  OnboardingService.GEMINI -> "Gemini"
  OnboardingService.FAL -> "Fal"
}

/** The 32 dp back chevron at the top of each service page. */
@Composable
internal fun BackChevron(onBack: () -> Unit) {
  Box(
    Modifier
      .size(32.dp)
      .clip(CircleShape)
      .clickable(onClick = onBack)
      .semantics { role = Role.Button; contentDescription = "Back" },
    contentAlignment = Alignment.Center,
  ) {
    SvgAsset("onboarding/chevron-back.svg", 32.dp, 32.dp)
  }
}

/**
 * The service mark (or, once connected, the check in a solid white disc) and Heading/lg title,
 * over its Body/md line.
 */
@Composable
internal fun ServiceTitle(service: OnboardingService, connected: Boolean) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val subtitle = when (service) {
    OnboardingService.GEMINI -> "Answer questions, plan and get things done with your Google subscription"
    OnboardingService.FAL -> "Create images, video and audio"
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
      if (connected) ConnectedDisc() else ServiceMark(service)
      BasicText(
        if (connected) "${service.label} Connected" else "Connect ${service.label}",
        style = type.headingLg.copy(color = c.islandTextStrong),
        maxLines = 1,
      )
    }
    BasicText(subtitle, style = type.bodyMd.copy(color = c.islandText))
  }
}

/** Connected: the existing check in a solid white 20 dp disc (the primary button's colours). */
@Composable
private fun ConnectedDisc() {
  val c = TakuTheme.colors
  Box(Modifier.size(20.dp).background(c.islandAction, CircleShape), contentAlignment = Alignment.Center) {
    TakuIcon(TakuIcons.Check, 12.dp, tint = c.islandActionText)
  }
}

/** The title marks, 20 dp: Taku's AI sparkle for Gemini (no bundled Gemini mark), fal's mark. */
@Composable
private fun ServiceMark(service: OnboardingService) {
  when (service) {
    OnboardingService.GEMINI -> Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
      TakuIcon(TakuIcons.Sparkle, 16.dp, tint = TakuTheme.colors.islandInk)
    }
    OnboardingService.FAL -> SvgAsset("onboarding/fal-mark.svg", 20.dp, 20.dp)
  }
}

/**
 * Gemini sign-in through agy: open Google's page in the browser on this phone, sign in, then paste
 * the code Google shows. Before a sign-in runs the button starts one; while Google's page is
 * pending it takes the code; while agy starts or verifies it waits. The page turns into the
 * connected state when agy reports it is signed in. [onSkip] closes the standalone setup page.
 */
@Composable
internal fun GeminiPage(signIn: String?, connection: Connection, actions: ServiceActions, onSkip: () -> Unit) {
  val context = LocalContext.current
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val connecting = connection == Connection.CONNECTING
  // The code itself is never put in saved instance state.
  var draft by remember { mutableStateOf("") }
  var shown by rememberSaveable { mutableStateOf(true) }
  var error by remember { mutableStateOf<String?>(null) }
  var copied by remember(signIn) { mutableStateOf(false) }
  LaunchedEffect(copied) { if (copied) { delay(COPIED_MS); copied = false } }
  LaunchedEffect(signIn) { if (signIn == null) draft = "" }
  val keyboard = LocalSoftwareKeyboardController.current
  val awaitingCode = signIn != null
  val ready = awaitingCode && OnboardingRules.canSubmitCode(draft) && !actions.busy
  fun submit() {
    if (!ready) return
    error = null
    keyboard?.hide()
    actions.submitCode(draft, onError = { error = it })
  }

  ServiceTitle(OnboardingService.GEMINI, connected = false)
  Step(1, "Open Google’s sign-in page") {
    CopyWell("link", signIn?.removePrefix("https://"), type.bodyLg.copy(color = c.islandTextStrong), copied, waiting = connecting && !awaitingCode) {
      if (signIn != null && actions.copy("Link", signIn)) copied = true
    }
    if (signIn != null) Row(Modifier.fillMaxWidth()) {
      IslandButton("Open sign-in page", IslandButtonStyle.Secondary, enabled = true) { openSignInPage(context, signIn) }
    }
  }
  Step(2, "Sign in with your Google account")
  Step(3, "Paste the code Google shows") {
    BasicTextField(
      value = draft,
      onValueChange = { if (it.length <= 4096) { draft = it; error = null } },
      enabled = awaitingCode && !actions.busy,
      singleLine = true,
      textStyle = type.bodyLg.copy(color = c.islandText),
      cursorBrush = SolidColor(c.islandInk),
      visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { submit() }),
      modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Google authorization code" },
      decorationBox = { field ->
        Well(Modifier.height(48.dp)) {
          Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (draft.isEmpty()) BasicText("Authorization code", style = type.bodyLg.copy(color = c.islandPlaceholder), maxLines = 1)
            field()
          }
          EyeToggle(shown, what = "code") { shown = !shown }
        }
      },
    )
    error?.let {
      BasicText(it, style = type.bodyMd.copy(color = c.islandTextStrong), modifier = Modifier.padding(horizontal = 12.dp))
    }
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth()) {
      when {
        awaitingCode -> IslandButton("Submit code", IslandButtonStyle.Primary, enabled = ready) { submit() }
        connecting -> IslandButton("Connecting…", IslandButtonStyle.Primary, enabled = false) {}
        else -> IslandButton("Sign in with Google", IslandButtonStyle.Primary, enabled = !actions.busy) { actions.startSignIn() }
      }
    }
    if (connecting) TextAction("Cancel sign-in", enabled = !actions.busy) { actions.cancelSignIn() }
    else TextAction("Skip for now", enabled = !actions.busy, onClick = onSkip)
  }
}

/** The eye in a secret field: open while the value is shown (the default), slashed while masked. */
@Composable
private fun EyeToggle(shown: Boolean, what: String, onToggle: () -> Unit) {
  Box(
    Modifier
      .size(32.dp)
      .clip(CircleShape)
      .clickable(onClick = onToggle)
      .semantics { role = Role.Button; contentDescription = if (shown) "Hide $what" else "Show $what" },
    contentAlignment = Alignment.Center,
  ) {
    if (shown) SvgAsset("onboarding/eye.svg", 18.1495.dp, 18.dp) else SvgAsset("onboarding/eye-off.svg", 18.dp, 18.dp)
  }
}

/** A text action, 40 dp tall: Body/Medium/lg in Surface/800, no fill. */
@Composable
private fun TextAction(label: String, enabled: Boolean, onClick: () -> Unit) {
  Box(
    Modifier
      .fillMaxWidth()
      .height(40.dp)
      .clip(CircleShape)
      .clickable(enabled = enabled, onClick = onClick)
      .semantics { role = Role.Button; if (!enabled) disabled() },
    contentAlignment = Alignment.Center,
  ) {
    BasicText(label, style = TakuTheme.type.bodyLgMedium.copy(color = TakuTheme.colors.islandText), maxLines = 1)
  }
}

/**
 * 1379:2782 (fal): where to get a key, then the key itself. The key is shown by default and the
 * eye masks it. While it saves the field locks and Connect reads "Connecting…"; a failure is said
 * right under the field. "Skip for now" moves on unconnected.
 */
@Composable
internal fun KeyPage(service: OnboardingService, connection: Connection, actions: ServiceActions, onSkip: () -> Unit) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val who = "fal"
  val keysUrl = FAL_KEYS_URL
  // The key itself is never put in saved instance state.
  var draft by remember(service) { mutableStateOf("") }
  var shown by rememberSaveable(service) { mutableStateOf(true) }
  var error by remember(service) { mutableStateOf<String?>(null) }
  var copied by remember(service) { mutableStateOf(false) }
  LaunchedEffect(copied) { if (copied) { delay(COPIED_MS); copied = false } }
  val keyboard = LocalSoftwareKeyboardController.current
  val connecting = actions.busy || connection == Connection.CONNECTING
  val ready = OnboardingRules.canSaveKey(draft) && !connecting
  fun save() {
    if (!ready) return
    error = null
    keyboard?.hide()
    actions.saveKey(service, draft, onSaved = {}, onError = { error = it })
  }

  ServiceTitle(service, connected = false)
  Step(1, "Sign up or sign in to $who") {
    CopyWell("link", keysUrl, type.bodyLg.copy(color = c.islandTextStrong), copied, waiting = false) {
      if (actions.copy("Link", keysUrl)) copied = true
    }
  }
  Step(2, "Create and copy an API key")
  Step(3, "Paste the key below") {
    BasicTextField(
      value = draft,
      onValueChange = { if (it.length <= 4096) { draft = it; error = null } },
      enabled = !connecting,
      singleLine = true,
      textStyle = type.bodyLg.copy(color = c.islandText),
      cursorBrush = SolidColor(c.islandInk),
      visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { save() }),
      modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$who API key" },
      decorationBox = { field ->
        Well(Modifier.height(48.dp)) {
          Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (draft.isEmpty()) BasicText("API key", style = type.bodyLg.copy(color = c.islandPlaceholder), maxLines = 1)
            field()
          }
          EyeToggle(shown, what = "key") { shown = !shown }
        }
      },
    )
    error?.let {
      BasicText(it, style = type.bodyMd.copy(color = c.islandTextStrong), modifier = Modifier.padding(horizontal = 12.dp))
    }
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth()) {
      IslandButton(if (connecting) "Connecting…" else "Connect", IslandButtonStyle.Primary, enabled = ready) { save() }
    }
    TextAction("Skip for now", enabled = !actions.busy, onClick = onSkip)
  }
}

/** A numbered step: the number in a 28 dp Surface/200 ring, 8 dp, the instruction; then its well. */
@Composable
private fun Step(number: Int, text: String, content: (@Composable () -> Unit)? = null) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(28.dp).border(1.dp, c.islandChip, CircleShape), contentAlignment = Alignment.Center) {
        BasicText(number.toString(), style = type.bodyLgMedium.copy(color = c.islandTextStrong, textAlign = TextAlign.Center))
      }
      BasicText(text, style = type.bodyLg.copy(color = c.islandText))
    }
    content?.invoke()
  }
}

/** Surface/50 row, radius 24, 12 dp in at the start and 8 dp elsewhere, at least 48 dp tall. */
@Composable
private fun Well(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .clip(RoundedCornerShape(24.dp))
      .background(TakuTheme.colors.islandWell)
      .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    content = content,
  )
}

/**
 * A value to use on another device with its copy button (32 dp, Surface/200). Working dots stand
 * in until the value arrives; the button shows the white check disc for a moment once copied.
 */
@Composable
private fun CopyWell(what: String, value: String?, style: TextStyle, copied: Boolean, waiting: Boolean, onCopy: () -> Unit) {
  val c = TakuTheme.colors
  Well {
    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
      when {
        value != null -> BasicText(value, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        waiting -> WorkingDots(ink = c.islandInk)
        else -> BasicText("—", style = style.copy(color = c.islandPlaceholder), maxLines = 1)
      }
    }
    Box(
      Modifier
        .size(32.dp)
        .clip(CircleShape)
        .background(if (copied) c.islandAction else c.islandChip)
        .clickable(enabled = value != null, onClick = onCopy)
        .semantics { role = Role.Button; contentDescription = "Copy $what"; if (value == null) disabled() },
      contentAlignment = Alignment.Center,
    ) {
      if (copied) TakuIcon(TakuIcons.Check, 16.dp, tint = c.islandActionText)
      else SvgAsset("onboarding/copy.svg", 18.dp, 18.dp)
    }
  }
}

internal enum class IslandButtonStyle { Primary, Secondary }

/** Full-width pill action: 12/8 dp padding, Body/Medium/lg (Figma 1155:539, 1155:861, 1155:863). */
@Composable
internal fun RowScope.IslandButton(label: String, style: IslandButtonStyle, enabled: Boolean, onClick: () -> Unit) {
  val c = TakuTheme.colors
  val (fill, ink) = when {
    !enabled -> c.islandActionDisabled to c.islandActionDisabledText
    style == IslandButtonStyle.Primary -> c.islandAction to c.islandActionText
    else -> c.islandChip to c.islandChipText
  }
  Box(
    Modifier
      .weight(1f)
      .clip(CircleShape)
      .background(fill)
      .clickable(enabled = enabled, onClick = onClick)
      .semantics { role = Role.Button; if (!enabled) disabled() }
      .padding(horizontal = 12.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    BasicText(label, style = TakuTheme.type.bodyLgMedium.copy(color = ink), maxLines = 1)
  }
}

/** Rasterizes a bundled SVG at display density without changing its geometry; [tint] recolours it. */
@Composable
private fun SvgAsset(path: String, width: Dp, height: Dp, tint: Color? = null) {
  val context = LocalContext.current
  val density = LocalDensity.current
  val w = with(density) { width.roundToPx() }
  val h = with(density) { height.roundToPx() }
  val bitmap = remember(path, w, h) {
    runCatching {
      val svg = context.assets.open(path).use { SVG.getFromInputStream(it) }
      Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        canvas.scale(w / svg.documentWidth, h / svg.documentHeight)
        svg.renderToCanvas(canvas)
      }.asImageBitmap()
    }.onFailure { Log.w("TakuOnboarding", "could not draw $path", it) }.getOrNull()
  }
  if (bitmap != null) Image(bitmap, contentDescription = null, colorFilter = tint?.let { ColorFilter.tint(it) }, modifier = Modifier.size(width, height))
  else Spacer(Modifier.size(width, height))
}

internal val CARD_RADIUS = 40.dp
/** How long a copied link or code keeps its check mark. */
private const val COPIED_MS = 2_000L
/** Where fal API keys are made (Figma 1382:3245). */
private const val FAL_KEYS_URL = "https://fal.ai/dashboard/keys"
