package org.agentos.agent.live.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.live.data.LiveBackend
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.data.SettingsSnapshot
import org.agentos.agent.live.data.SpeechVoice
import org.agentos.agent.live.data.Spending
import org.agentos.agent.live.data.ThemeMode
import org.agentos.agent.live.local.LocalEndpoint
import org.agentos.agent.live.recording.RecordingFile
import org.agentos.agent.live.recording.RecordingState
import java.io.IOException
import java.time.LocalDate

internal const val LONG_PRESS_TITLE = "长按电源键直接开始"

/** What the user agrees to. It is the consent for every later start, so it names what is shared, the cost and what it replaces. */
internal fun longPressNotice(backend: LiveBackend) =
    "长按后立即把主屏画面和${backend.voice}发送给${backend.spacedRecipient}，${backend.cost.removeSuffix("。")}，不再逐次确认，也不再打开助手浮层（手势导航下双击底部导航条仍可打开）。" +
        "要关闭时，从 Android 无障碍设置的「Taku Live」或会话通知回到这里。"

private const val CLIENT_NOTICE = "非 OpenAI 或阿里云出品。"
private val EFFORT_LABELS = mapOf("none" to "关闭", "xlow" to "极低", "low" to "低", "medium" to "中", "high" to "高")
private val THEME_LABELS = mapOf(ThemeMode.SYSTEM to "跟随系统", ThemeMode.LIGHT to "浅色", ThemeMode.DARK to "深色")

@Composable
internal fun TakuLiveSettings(
    state: PanelState,
    actions: PanelActions,
) {
    val settings = state.settings
    Box(Modifier.fillMaxSize().background(PanelColors.page)) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 560.dp)
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = TakuSpacing.lg),
        ) {
            Row(Modifier.fillMaxWidth().padding(vertical = TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(TakuIcons.Back, "返回", actions::closeSettings, size = 24.dp)
                PanelText("设置", TakuTheme.type.headingLg, Modifier.padding(start = TakuSpacing.xs))
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = TakuSpacing.sm, bottom = TakuSpacing.xl),
                verticalArrangement = Arrangement.spacedBy(TakuSpacing.xl),
            ) {
                Backend(state, actions)
                Group("开始", footnote = longPressNotice(settings.backend) + if (settings.liveMic) "" else "需要先打开麦克风。") {
                    SwitchRow("麦克风", settings.liveMic, actions::setLiveMic, detail = if (settings.liveMic) null else "关闭时仍可打字，或用系统听写")
                    Hairline()
                    SwitchRow(LONG_PRESS_TITLE, settings.longPressStart, actions::setLongPressStart)
                }
                Voice(state, actions)
                Group("录屏", footnote = recordingStatus(state)) {
                    SwitchRow("会话自动录屏（含人声）", settings.recordSession, actions::setRecordSession)
                }
                if (settings.backend == LiveBackend.SKYDIVE) {
                    Group("助手", footnote = "下次会话生效。") {
                        ChoiceRow("思考深度", LiveSettings.EFFORTS.map { it to EFFORT_LABELS.getValue(it) }, settings.effort, actions::setEffort)
                    }
                    Group("OpenAI 安全检查", footnote = approvalNotice(settings.approveInAdvance)) {
                        SwitchRow("自动同意", settings.approveInAdvance, actions::setApproveInAdvance)
                    }
                }
                Group("外观") {
                    ChoiceRow("主题", ThemeMode.entries.map { it to THEME_LABELS.getValue(it) }, settings.themeMode, actions::setThemeMode)
                }
                Group("账号与权限", footnote = "会话期间，助手可以$ABILITIES。$ENDING，都会结束会话。") {
                    PanelRow(
                        "操作屏幕",
                        value = if (state.screenReady) "已允许" else "未允许",
                        onClick = actions::openScreenAccess,
                    ) { Disclosure(open = false) }
                    if (state.account != null) {
                        Hairline()
                        PanelRow("ChatGPT", value = state.account.plan?.replaceFirstChar(Char::uppercase) ?: "已登录")
                        Hairline()
                        PanelRow("退出登录", ink = TakuTheme.colors.accentDestructive, onClick = actions::signOut)
                    }
                }
                Licence()
            }
        }
    }
}

@Composable
private fun Voice(
    state: PanelState,
    actions: PanelActions,
) {
    val settings = state.settings
    val local = settings.speechVoice == SpeechVoice.PHONE
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (!settings.speech) {
        Group("声音", footnote = "助手不出声，只在屏幕上标注。") { SwitchRow("让助手开口", false, actions::setSpeech) }
        return
    }
    Group(
        "声音",
        footnote = speechVoiceStatus(settings),
        footnoteColor = TakuTheme.colors.run { if (settings.fishProblem != null && !local) accentDestructive else textTertiary },
    ) {
        SwitchRow("让助手开口", true, actions::setSpeech, detail = "只在提问或有必要时说话，标注不出声")
        Hairline()
        PanelRow("声音", value = settings.speechVoice.label, onClick = { choosing = !choosing }) { Disclosure(choosing) }
        if (choosing) {
            Column(Modifier.padding(start = TakuSpacing.lg).selectableGroup()) {
                SpeechVoice.entries.forEach { voice ->
                    OptionRow(voice.label, voice == settings.speechVoice) { actions.setSpeechVoice(voice) }
                }
            }
        }
        Hairline()
        if (local) {
            ChoiceRow("语速", LiveSettings.SPEECH_SPEEDS.map { it to "$it×" }, settings.speechSpeed, actions::setSpeechSpeed)
            Hairline()
        } else {
            SwitchRow("整句缓冲防卡顿", settings.fishWhole, actions::setFishWhole, detail = "收完整句再播放，开口会晚一点")
            Hairline()
        }
        PanelRow(if (state.previewing) "停止试听" else "试听", onClick = actions::togglePreview) {
            TakuIcon(if (state.previewing) TakuIcons.Stop else TakuIcons.PlaySmall, 16.dp)
        }
    }
    if (!local) {
        KeyGroup("Fish Audio API Key", settings.fishKeySavedAt != 0L, "加密保存在这台手机上，保存后不再显示。", actions::setFishKey)
    }
}

/** A key is only ever typed here: no Agent and no shell command can hand one over, and nothing shows it again. */
@Composable
private fun KeyGroup(
    title: String,
    saved: Boolean,
    footnote: String,
    onSave: (String?) -> Boolean,
    more: @Composable () -> Unit = {},
) {
    var rejected by remember { mutableStateOf(false) }
    Group(
        title,
        footnote = if (rejected) "这不像一个 API Key，请重新粘贴。" else footnote,
        footnoteColor = TakuTheme.colors.run { if (rejected) accentDestructive else textTertiary },
    ) {
        EntryRow(
            hint = if (saved) "已保存，可粘贴新的 Key" else "粘贴 API Key",
            saveLabel = "保存 API Key",
            secret = true,
            onEdit = { rejected = false },
            onSave = { onSave(it).also { saved -> rejected = !saved } },
        )
        more()
        if (saved) {
            Hairline()
            PanelRow("移除已保存的 Key", ink = TakuTheme.colors.accentDestructive, onClick = { onSave(null) })
        }
    }
}

/** One line to fill in, with a button once there is something to save. It goes back to [value] when [onSave] takes the text. */
@Composable
private fun EntryRow(
    hint: String,
    saveLabel: String,
    secret: Boolean,
    onEdit: () -> Unit,
    onSave: (String) -> Boolean,
    /** What is saved now. Only for what is not secret. */
    value: String = "",
) {
    val colors = TakuTheme.colors
    val focus = LocalFocusManager.current
    // Not saveable: saved state is written to disk.
    var draft by remember(value) { mutableStateOf(value) }
    val edited = draft != value && (draft.isNotBlank() || value.isNotEmpty())

    fun save() {
        if (edited && !onSave(draft)) return
        draft = value
        focus.clearFocus()
    }
    Row(Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = draft,
            onValueChange = {
                draft = it
                onEdit()
            },
            modifier = Modifier.weight(1f).semantics { contentDescription = hint },
            textStyle = TakuTheme.type.bodyLg.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.textPrimary),
            singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    // Also for what is not secret: Chinese keyboards turn the letters of an ID into words in any other kind of field.
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
            keyboardActions = KeyboardActions(onDone = { save() }),
            decorationBox = { field ->
                Box(Modifier.heightIn(min = 56.dp), contentAlignment = Alignment.CenterStart) {
                    if (draft.isEmpty()) PanelText(hint, TakuTheme.type.bodyLg, color = colors.textPlaceholder, maxLines = 1)
                    field()
                }
            },
        )
        if (edited) GlyphButton(TakuIcons.Check, saveLabel, ::save, size = 18.dp)
    }
}

/** Who does the thinking, which is also who receives the screen and the sound. */
@Composable
private fun Backend(
    state: PanelState,
    actions: PanelActions,
) {
    val settings = state.settings
    Group("实时大脑", footnote = backendStatus(state)) {
        Column(Modifier.selectableGroup()) {
            LiveBackend.entries.forEachIndexed { index, backend ->
                if (index > 0) Hairline()
                OptionRow(backend.label, backend == settings.backend, backend.detail) { actions.setBackend(backend) }
            }
        }
    }
    when (settings.backend) {
        LiveBackend.SKYDIVE -> Unit
        LiveBackend.QWEN -> ModelStudio(settings, actions)
        LiveBackend.LOCAL -> LocalServer(settings, actions)
    }
}

/** Where the user's own computer answers. */
@Composable
private fun LocalServer(
    settings: SettingsSnapshot,
    actions: PanelActions,
) {
    var rejected by remember { mutableStateOf(false) }
    Group(
        "局域网模型",
        footnote =
            if (rejected) {
                "只能填写局域网或 Tailscale 里的地址，例如 ${LocalEndpoint.DEFAULT}。"
            } else {
                "服务地址（Base URL）。在外面可以换成 Tailscale 地址，留空恢复默认。${settings.backend.caution}"
            },
        footnoteColor = TakuTheme.colors.run { if (rejected) accentDestructive else textTertiary },
    ) {
        EntryRow(
            hint = LocalEndpoint.DEFAULT,
            saveLabel = "保存服务地址",
            secret = false,
            onEdit = { rejected = false },
            onSave = { actions.setLocalUrl(it).also { saved -> rejected = !saved } },
            value = settings.localUrl,
        )
        Hairline()
        PanelRow("费用", value = "免费 · ¥0")
    }
}

@Composable
private fun ModelStudio(
    settings: SettingsSnapshot,
    actions: PanelActions,
) {
    var rejected by remember { mutableStateOf(false) }
    KeyGroup(
        "阿里云百炼",
        saved = settings.qwenKeySavedAt != 0L,
        footnote =
            if (rejected) {
                "这不像一个业务空间 ID。它在百炼控制台的业务空间管理里，也可以粘贴完整的接入地址。"
            } else {
                "API Key 加密保存在这台手机上，保存后不再显示。业务空间 ID 在百炼控制台查看，不填就用公共地址。"
            },
        onSave = actions::setQwenKey,
    ) {
        Hairline()
        EntryRow(
            hint = settings.qwenWorkspace.let { if (it.isEmpty()) "业务空间 ID（可选）" else "业务空间 $it" },
            saveLabel = "保存业务空间 ID",
            secret = false,
            onEdit = { rejected = false },
            onSave = { actions.setQwenWorkspace(it).also { saved -> rejected = !saved } },
        )
    }
    Group("费用", footnote = spendingStatus(settings, LocalDate.now())) {
        ChoiceRow("每日上限", Spending.LIMITS.map { it to if (it == 0) "不限" else "¥$it" }, settings.dailyLimit, actions::setDailyLimit)
    }
}

internal fun spendingStatus(
    settings: SettingsSnapshot,
    today: LocalDate,
): String {
    val limit = if (settings.dailyLimit == 0) "" else "到上限后会话自动结束，第二天恢复。"
    return "今天已花约 ${Spending.yuan(settings.spending.on(today))}。按官网单价估算，没有扣除免费额度，以账单为准。$limit"
}

internal fun backendStatus(state: PanelState): String {
    val backend = state.settings.backend
    val missing =
        when {
            state.hasAccount -> ""
            backend == LiveBackend.QWEN -> "还没有填写 API Key。"
            else -> "还没有登录 ChatGPT。"
        }
    val sent = if (state.settings.liveMic) "主屏画面和${backend.voice}" else "主屏画面"
    return "${missing}会话时，${sent}会发送给${backend.spacedRecipient}。切换后下次会话生效。"
}

internal fun approvalNotice(on: Boolean) =
    if (on) {
        "付款、发送和删除也会自动同意。操作被拦下时先倒数 3 秒，这期间可以点「不同意」。网页上的文字可能骗到助手，不用时建议关闭。"
    } else {
        "操作被拦下时，屏幕上会问你是否同意。30 秒内不点，就不执行。"
    }

internal fun recordingStatus(state: PanelState): String {
    val settings = state.settings
    val last = state.recording
    val problem =
        when {
            !settings.recordSession -> null
            last is RecordingState.Failed -> "上次没有录成：${last.reason}。会话不受影响。"
            last is RecordingState.Saved -> "上一段：${last.path.substringAfterLast('/')}。"
            else -> null
        }
    val voice = if (settings.backend == LiveBackend.LOCAL) "用局域网模型时，麦克风由系统语音引擎使用，录不到任何声音。" else ""
    return "${problem.orEmpty()}下次会话生效。每次开始时，系统会先问一次是否允许录屏，拒绝也不影响会话。录下整个屏幕、标注和你说的话，助手的声音只有麦克风收到的部分。结束后存到相册的 ${RecordingFile.DIRECTORY}，不会上传。$voice"
}

internal fun speechVoiceStatus(settings: SettingsSnapshot): String {
    val problem = settings.fishProblem
    return when {
        settings.speechVoice.fishId == null -> "由手机自己朗读，不联网。其他声音来自 Fish Audio，需要网络和 API Key。"
        settings.fishKeySavedAt == 0L -> "还没有 Fish Audio API Key，现在由手机自己朗读。"
        problem != null -> "上次联网朗读没有成功：${fishProblemText(problem)}。已改由手机自己朗读。"
        else -> "联网时，回复的文字会发送给 Fish Audio 朗读，并消耗你的 Fish Audio 额度。没有网络或出错时，由手机自己朗读。"
    }
}

private fun fishProblemText(code: String): String =
    when (code) {
        "HTTP_401" -> "API Key 无效"
        "HTTP_402" -> "Fish Audio 余额不足或达到消费上限"
        "HTTP_403" -> "这个 API Key 没有语音合成权限"
        "HTTP_429" -> "请求太频繁"
        "KEY_UNREADABLE" -> "无法读取已保存的 API Key，请重新填写"
        "NO_CONNECTION" -> "连不上 Fish Audio"
        "TIMEOUT" -> "等待太久"
        "STREAM_BROKEN" -> "声音传到一半断开了"
        "PLAYBACK_FAILED" -> "手机无法播放声音"
        else -> "Fish Audio 出错（$code）"
    }

@Composable
private fun Licence() {
    var open by rememberSaveable { mutableStateOf(false) }
    Group("关于", footnote = CLIENT_NOTICE) {
        PanelRow("开源许可", onClick = { open = !open }) { Disclosure(open) }
        if (open) {
            val assets = LocalContext.current.assets
            val text by produceState("正在读取…", assets) {
                value =
                    withContext(Dispatchers.IO) {
                        try {
                            assets.open("taku-live-LICENSES.txt").bufferedReader().use { it.readText() }
                        } catch (_: IOException) {
                            "暂时无法读取开源许可。"
                        }
                    }
            }
            SelectionContainer {
                PanelText(
                    text,
                    TakuTheme.type.bodySm,
                    Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.lg, bottom = TakuSpacing.lg),
                    TakuTheme.colors.textTertiary,
                )
            }
        }
    }
}
