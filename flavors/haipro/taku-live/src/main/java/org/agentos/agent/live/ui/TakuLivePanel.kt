package org.agentos.agent.live.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.assistant.WorkingDots
import org.agentos.agent.live.SessionUiState
import org.agentos.agent.live.auth.ChatGptAccount
import org.agentos.agent.live.auth.SignInState
import org.agentos.agent.live.data.LiveBackend
import org.agentos.agent.live.data.SettingsSnapshot
import org.agentos.agent.live.data.SpeechVoice
import org.agentos.agent.live.data.ThemeMode
import org.agentos.agent.live.recording.RecordingState
import org.agentos.agent.live.skydive.SessionPhase

internal data class PanelState(
    val session: SessionUiState = SessionUiState(),
    val settings: SettingsSnapshot = SettingsSnapshot(),
    val account: ChatGptAccount? = null,
    val signIn: SignInState = SignInState.Idle,
    val screenReady: Boolean = false,
    val settingsOpen: Boolean = false,
    /** Asking for the consent that a start needs. */
    val confirming: Boolean = false,
    /** Agreed; waiting out a second tap. */
    val starting: Boolean = false,
    val previewing: Boolean = false,
    val recording: RecordingState = RecordingState.Off,
) {
    /** The chosen backend has what it bills, if it bills anything. */
    val hasAccount get() =
        when (settings.backend) {
            LiveBackend.SKYDIVE -> account != null
            LiveBackend.QWEN -> settings.qwenKeySavedAt != 0L
            LiveBackend.LOCAL -> true
        }
}

internal interface PanelActions {
    /** Null starts by voice. During a session, text is a follow-up. */
    fun submit(text: String?)

    fun agree(alwaysOnLongPress: Boolean)

    fun decline()

    fun dictate()

    fun resume()

    fun end()

    fun dismissError()

    fun openSettings()

    fun closeSettings()

    fun openScreenAccess()

    fun startSignIn()

    fun cancelSignIn()

    fun signOut()

    fun setLiveMic(on: Boolean)

    fun setLongPressStart(on: Boolean)

    fun setSpeech(on: Boolean)

    fun setSpeechVoice(voice: SpeechVoice)

    fun setSpeechSpeed(speed: Float)

    /** Null removes the key. False when this cannot be a key. */
    fun setFishKey(key: String?): Boolean

    fun setBackend(backend: LiveBackend)

    /** Null removes the key. False when this cannot be a key. */
    fun setQwenKey(key: String?): Boolean

    /** An ID or an address that contains it. False when there is none. */
    fun setQwenWorkspace(text: String): Boolean

    /** Blank for the usual one. False when it does not lead into the user's own network. */
    fun setLocalUrl(text: String): Boolean

    /** In yuan, 0 for none. */
    fun setDailyLimit(yuan: Int)

    fun setRecordSession(on: Boolean)

    fun setApproveInAdvance(on: Boolean)

    fun setFishWhole(on: Boolean)

    fun togglePreview()

    fun setEffort(effort: String)

    fun setThemeMode(mode: ThemeMode)
}

@Composable
internal fun TakuLivePanel(
    state: PanelState,
    actions: PanelActions,
) {
    Box(Modifier.fillMaxSize().background(PanelColors.page)) {
        Column(
            modifier =
                Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 560.dp)
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding()
                    .padding(horizontal = TakuSpacing.lg),
        ) {
            Row(Modifier.fillMaxWidth().padding(vertical = TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                PanelText("Taku Live", TakuTheme.type.headingLg, Modifier.weight(1f).padding(start = TakuSpacing.sm))
                GlyphButton(TakuIcons.Sliders, "设置", actions::openSettings, size = 24.dp)
            }
            state.session.errorBanner?.let { Problem(it, actions::dismissError) }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .heightIn(min = maxHeight)
                            .padding(vertical = TakuSpacing.lg),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when {
                        state.session.active -> Running(state, actions)
                        !state.hasAccount || !state.screenReady -> Setup(state, actions)
                        else -> Ready(state, actions)
                    }
                }
            }
            if (state.session.active || (state.hasAccount && state.screenReady)) Composer(state, actions)
        }

        AnimatedVisibility(
            visible = state.settingsOpen,
            enter = slideInHorizontally { it / 4 } + fadeIn(),
            exit = slideOutHorizontally { it / 4 } + fadeOut(),
        ) {
            BackHandler(onBack = actions::closeSettings)
            TakuLiveSettings(state, actions)
        }
        AnimatedVisibility(visible = state.confirming, enter = fadeIn(), exit = fadeOut()) {
            BackHandler(onBack = actions::decline)
            StartConsent(state, actions)
        }
    }
}

@Composable
private fun Ready(
    state: PanelState,
    actions: PanelActions,
) {
    val mic = state.settings.liveMic
    StartOrb(
        mode = if (mic) OrbMode.READY else OrbMode.OFF,
        label = if (mic) "开始语音会话" else "麦克风已关闭，打开设置",
        onClick = { if (mic) actions.submit(null) else actions.openSettings() },
    )
    Headline(
        title = if (mic) "点一下，开始说话" else "麦克风已关闭",
        detail =
            when {
                !mic -> "可以在下方打字，或在设置里打开麦克风"
                state.settings.longPressStart -> "在任何应用里，长按电源键也可以"
                else -> "看得见屏幕，也能帮你操作"
            },
    )
    Outcome(state.session)
    // One message at a time: the banner above already says why nothing is running.
    state.session.lastResult?.summary?.takeIf { state.session.errorBanner == null }?.let {
        PanelText(it, TakuTheme.type.bodySm, Modifier.padding(top = TakuSpacing.lg), TakuTheme.colors.textTertiary, TextAlign.Center)
    }
}

@Composable
private fun Running(
    state: PanelState,
    actions: PanelActions,
) {
    val session = state.session
    val connecting = session.phase == SessionPhase.CONNECTING
    StartOrb(
        mode = if (connecting) OrbMode.BUSY else OrbMode.PAUSED,
        label = if (connecting) "正在连接" else "继续共享",
        onClick = actions::resume,
    )
    Headline(
        title = if (connecting) "正在连接" else "已暂停",
        detail = if (connecting) "连震两下后就可以说话" else "点一下回到应用，继续共享画面和声音",
    )
    (state.recording as? RecordingState.Running)?.let { Filming(it.since) }
    Spacer(Modifier.size(TakuSpacing.xl))
    PanelButton("结束会话", actions::end, style = PanelButtonStyle.QUIET)
    Outcome(session)
}

/** The session is being filmed, and for how long. */
@Composable
private fun Filming(since: Long) {
    val seconds by produceState(0L, since) {
        while (true) {
            value = maxOf(0, System.currentTimeMillis() - since) / 1_000
            delay(1_000)
        }
    }
    Row(
        Modifier.padding(top = TakuSpacing.lg),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(TakuTheme.colors.accentDestructive))
        PanelText("录屏中 ${DateUtils.formatElapsedTime(seconds)}", TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary)
    }
}

@Composable
private fun Headline(
    title: String,
    detail: String,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
        PanelText(title, TakuTheme.type.headingLg, align = TextAlign.Center)
        PanelText(detail, TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary, align = TextAlign.Center)
    }
}

/** The last reply and what was done, while there is either. */
@Composable
private fun Outcome(session: SessionUiState) {
    val reply = session.latestReply?.takeIf { it.isNotBlank() }
    if (reply == null && session.steps.isEmpty()) return
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    Spacer(Modifier.size(TakuSpacing.xl))
    Group {
        if (reply != null) {
            Row(Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.xs), verticalAlignment = Alignment.Top) {
                SelectionContainer(Modifier.weight(1f).padding(vertical = TakuSpacing.lg)) {
                    PanelText(reply, TakuTheme.type.bodyMd, color = TakuTheme.colors.textSecondary)
                }
                GlyphButton(TakuIcons.Copy, "复制回复", { copyText(context, reply, "回复") }, tint = TakuTheme.colors.textTertiary, size = 16.dp)
            }
        }
        if (session.steps.isEmpty()) return@Group
        if (reply != null) Hairline()
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }.heightIn(min = 48.dp).padding(horizontal = TakuSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PanelText("做了 ${session.steps.size} 步", TakuTheme.type.bodyMd, Modifier.weight(1f), TakuTheme.colors.textTertiary)
            Disclosure(open)
        }
        if (open) {
            Column(
                Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.lg, bottom = TakuSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
            ) {
                session.steps.takeLast(SHOWN_STEPS).forEach { step ->
                    val status =
                        when (step.status) {
                            "ok" -> ""
                            "not_dispatched" -> "（未执行）"
                            "outcome_unknown" -> "（结果未知）"
                            else -> "（${step.status}）"
                        }
                    PanelText("${step.number}　${step.detail}$status", TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary)
                }
            }
        }
    }
}

@Composable
internal fun Disclosure(open: Boolean) =
    TakuIcon(TakuIcons.Chevron, 16.dp, Modifier.graphicsLayer(rotationZ = if (open) 90f else 0f), TakuTheme.colors.textTertiary)

/** What is missing before the first session, in the order the user does it. */
@Composable
private fun Setup(
    state: PanelState,
    actions: PanelActions,
) {
    val signIn = state.signIn
    Headline("还差一点就能用", "Taku Live 看得见屏幕，听得到你说话，也能帮你操作手机")
    Spacer(Modifier.size(TakuSpacing.xl))
    val backend = state.settings.backend
    val qwen = backend == LiveBackend.QWEN
    Group(
        footnote =
            when (backend) {
                LiveBackend.SKYDIVE -> "会话使用你的 ChatGPT 账号和额度，能否连接取决于账号权限。也可以在设置里换用国内直连的阿里云 Qwen。"
                LiveBackend.QWEN -> "会话直连阿里云百炼，按用量从你的账户计费。可以在设置里换回默认的实时大脑。"
                LiveBackend.LOCAL -> "会话由你自己的电脑回答，${backend.cost}可以在设置里换用其他实时大脑。"
            },
    ) {
        val account =
            when (backend) {
                LiveBackend.SKYDIVE -> "登录 ChatGPT"
                LiveBackend.QWEN -> "填写百炼 API Key"
                LiveBackend.LOCAL -> "局域网模型，不需要账号"
            }
        if (state.hasAccount) {
            PanelRow(account, ink = TakuTheme.colors.textTertiary) { TakuIcon(TakuIcons.Check, 18.dp) }
        } else if (qwen) {
            PanelRow(account, detail = "加密保存在这台手机上") {
                TakuButton("去填写", actions::openSettings, style = ButtonStyle.Primary)
            }
        } else {
            PanelRow("登录 ChatGPT", detail = "在浏览器里输入一次设备码") {
                if (signIn == SignInState.Requesting) {
                    WorkingDots(ink = TakuTheme.colors.icon)
                } else {
                    TakuButton("登录", actions::startSignIn, style = ButtonStyle.Primary)
                }
            }
        }
        Hairline()
        if (state.screenReady) {
            PanelRow("允许操作屏幕", ink = TakuTheme.colors.textTertiary) { TakuIcon(TakuIcons.Check, 18.dp) }
        } else {
            PanelRow("允许操作屏幕", detail = "在无障碍设置里打开 Taku Live") {
                // One step at a time is the loud one.
                TakuButton("去打开", actions::openScreenAccess, style = if (state.hasAccount) ButtonStyle.Primary else ButtonStyle.Secondary)
            }
        }
    }
    // The device code stays out of the mirrored activity, even for the first frame after a configuration change or a
    // trip to the browser: it only ever exists in this secure window.
    if (state.account == null && (signIn is SignInState.Waiting || signIn is SignInState.Failed)) {
        Dialog(
            onDismissRequest = actions::cancelSignIn,
            properties =
                DialogProperties(
                    securePolicy = SecureFlagPolicy.SecureOn,
                    dismissOnClickOutside = false,
                    usePlatformDefaultWidth = false,
                ),
        ) { Sheet { SignIn(signIn, actions) } }
    }
}

@Composable
private fun SignIn(
    signIn: SignInState,
    actions: PanelActions,
) {
    val context = LocalContext.current
    when (signIn) {
        is SignInState.Waiting -> {
            PanelText("登录 ChatGPT", TakuTheme.type.headingLg)
            SelectionContainer(Modifier.fillMaxWidth()) {
                PanelText(
                    signIn.userCode,
                    TakuTheme.type.heading2xl.copy(letterSpacing = 0.08.em),
                    Modifier.fillMaxWidth().padding(vertical = TakuSpacing.lg),
                    align = TextAlign.Center,
                )
            }
            PanelText(
                "核对网页是 OpenAI 的，再输入设备码。不要把它告诉别人。",
                TakuTheme.type.bodyMd,
                color = TakuTheme.colors.textTertiary,
            )
            PanelButton(
                "复制并打开浏览器",
                {
                    copyText(context, signIn.userCode, "设备码")
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, signIn.verificationUrl.toUri())) }
                },
                Modifier.fillMaxWidth(),
            )
            PanelButton("取消", actions::cancelSignIn, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
        }

        is SignInState.Failed -> {
            PanelText("没有登录成功", TakuTheme.type.headingLg)
            PanelText(signIn.message, TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary)
            PanelButton("重新登录", actions::startSignIn, Modifier.fillMaxWidth())
            PanelButton("取消", actions::cancelSignIn, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
        }

        else -> {
            Unit
        }
    }
}

/** Everything the user agrees to before the screen and the microphone are shared. */
@Composable
private fun StartConsent(
    state: PanelState,
    actions: PanelActions,
) {
    val mic = state.settings.liveMic
    var always by rememberSaveable { mutableStateOf(false) }
    Box(
        Modifier.fillMaxSize().background(TakuTheme.colors.scrim).clickable(enabled = !state.starting, onClick = actions::decline).systemBarsPadding().imePadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Sheet {
            PanelText("开始共享屏幕？", TakuTheme.type.headingLg)
            val backend = state.settings.backend
            Term(
                "会发送给${backend.spacedRecipient}",
                listOf(
                    if (mic) {
                        "主屏画面和${backend.voice}，包括屏幕上显示的、你说出的密码和验证码"
                    } else {
                        "主屏画面，包括屏幕上显示的密码和验证码"
                    },
                    backend.caution,
                ).filter { it.isNotEmpty() }.joinToString("。"),
            )
            Term("助手可以", ABILITIES)
            Term("随时结束", "$ENDING。共享时屏幕边缘会亮起光环。${backend.cost}")
            // A long press always talks, so a session without the microphone does not offer it.
            if (mic) {
                Column(Modifier.clip(RoundedCornerShape(TakuRadius.card)).background(TakuTheme.colors.fillSubtle)) {
                    SwitchRow("以后$LONG_PRESS_TITLE", always, { always = it }, detail = longPressNotice(backend).takeIf { always })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
                PanelButton("取消", actions::decline, Modifier.weight(1f), PanelButtonStyle.QUIET, enabled = !state.starting)
                PanelButton(
                    if (state.starting) "正在开始" else "同意并开始",
                    { actions.agree(always && mic) },
                    Modifier.weight(1f),
                    enabled = !state.starting,
                )
            }
        }
    }
}

@Composable
private fun Term(
    title: String,
    text: String,
) = Column(verticalArrangement = Arrangement.spacedBy(TakuSpacing.xxs)) {
    PanelText(title, TakuTheme.type.bodyMdMedium)
    PanelText(text, TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary)
}

@Composable
private fun Sheet(content: @Composable () -> Unit) {
    // Opaque: the cards' own tone is translucent and the page would show through.
    val fill = TakuTheme.colors.run { if (isDark) surfaceMuted else surfaceIcon }
    Column(
        modifier =
            Modifier
                .padding(TakuSpacing.md)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(TakuRadius.dialog))
                .background(fill)
                // Taps between the controls are not taps outside the sheet.
                .clickable(interactionSource = null, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(TakuSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
    ) { content() }
}

@Composable
private fun Problem(
    message: String,
    onDismiss: () -> Unit,
) {
    Group {
        Row(Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
            PanelText(
                message,
                TakuTheme.type.bodyMd,
                Modifier.weight(1f).padding(vertical = TakuSpacing.md),
                TakuTheme.colors.accentDestructive,
            )
            GlyphButton(TakuIcons.Close, "关闭提示", onDismiss, tint = TakuTheme.colors.textTertiary, size = 16.dp)
        }
    }
}

@Composable
private fun Composer(
    state: PanelState,
    actions: PanelActions,
) {
    val colors = TakuTheme.colors
    val active = state.session.active
    val hint = if (active) "补充要求" else "或者打字，比如「打开计算器」"
    val focus = LocalFocusManager.current
    var draft by rememberSaveable { mutableStateOf("") }

    fun send() {
        val text = draft.trim()
        if (text.isEmpty()) return
        draft = ""
        focus.clearFocus()
        actions.submit(text)
    }
    Column(
        Modifier.fillMaxWidth().padding(bottom = TakuSpacing.md),
        verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(PanelColors.card).padding(TakuSpacing.xs),
            verticalAlignment = Alignment.Bottom,
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                textStyle = TakuTheme.type.bodyLg.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                decorationBox = { field ->
                    Box(
                        Modifier.heightIn(min = 48.dp).padding(start = TakuSpacing.lg, top = TakuSpacing.md, bottom = TakuSpacing.md),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (draft.isEmpty()) PanelText(hint, TakuTheme.type.bodyLg, color = colors.textPlaceholder, maxLines = 1)
                        field()
                    }
                },
            )
            if (draft.isBlank()) {
                GlyphButton(TakuIcons.Mic, "系统听写，识别后自动发送", actions::dictate, tint = colors.textPlaceholder)
            } else {
                GlyphButton(TakuIcons.ArrowUp, "发送", ::send, fill = colors.accentSend)
            }
        }
        if (!active) {
            PanelText(
                state.settings.backend.let { (if (state.settings.liveMic) "开始后，主屏画面和${it.voice}会发送给" else "开始后，主屏画面会发送给") + it.spacedRecipient },
                TakuTheme.type.bodySm,
                color = colors.textPlaceholder,
                align = TextAlign.Center,
            )
        }
    }
}

private fun copyText(
    context: Context,
    value: String,
    label: String,
) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}

private const val SHOWN_STEPS = 30
internal const val ABILITIES = "点按、滑动、缩放、打字（包括密码框）、使用剪贴板、打开应用和系统设置、在屏幕上标注，也可以把任务交给手机上的后台 Agent"
internal const val ENDING = "再次长按电源键、锁屏，或点通知里的「结束」"
