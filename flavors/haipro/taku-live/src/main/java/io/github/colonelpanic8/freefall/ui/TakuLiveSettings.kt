package io.github.colonelpanic8.freefall.ui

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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.colonelpanic8.freefall.data.FreefallSettings
import io.github.colonelpanic8.freefall.data.SettingsSnapshot
import io.github.colonelpanic8.freefall.data.SpeechVoice
import io.github.colonelpanic8.freefall.data.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import java.io.IOException

internal const val LONG_PRESS_TITLE = "长按电源键直接开始"

/** What the user agrees to. It is the consent for every later start, so it names what is shared, the cost and what it replaces. */
internal const val LONG_PRESS_NOTICE =
    "长按后立即把主屏画面和麦克风声音发送给 OpenAI，并消耗账号额度，不再逐次确认，也不再打开助手浮层（手势导航下双击底部导航条仍可打开）。" +
        "要关闭时，从 Android 无障碍设置的「Taku Live」或会话通知回到这里。"

private const val CLIENT_NOTICE = "基于 Freefall 0.4.2 的非官方客户端，非 OpenAI 出品。"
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
                Group("开始", footnote = LONG_PRESS_NOTICE + if (settings.liveMic) "" else "需要先打开麦克风。") {
                    SwitchRow("麦克风", settings.liveMic, actions::setLiveMic, detail = if (settings.liveMic) null else "关闭时仍可打字，或用系统听写")
                    Hairline()
                    SwitchRow(LONG_PRESS_TITLE, settings.longPressStart, actions::setLongPressStart)
                }
                Voice(state, actions)
                Group("助手", footnote = "下次会话生效。") {
                    ChoiceRow("思考深度", FreefallSettings.EFFORTS.map { it to EFFORT_LABELS.getValue(it) }, settings.effort, actions::setEffort)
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
            ChoiceRow("语速", FreefallSettings.SPEECH_SPEEDS.map { it to "$it×" }, settings.speechSpeed, actions::setSpeechSpeed)
            Hairline()
        }
        PanelRow(if (state.previewing) "停止试听" else "试听", onClick = actions::togglePreview) {
            TakuIcon(if (state.previewing) TakuIcons.Stop else TakuIcons.PlaySmall, 16.dp)
        }
    }
    if (!local) FishKey(settings, actions)
}

/** The key is only ever typed here: no Agent and no shell command can hand one over, and nothing shows it again. */
@Composable
private fun FishKey(
    settings: SettingsSnapshot,
    actions: PanelActions,
) {
    val colors = TakuTheme.colors
    val saved = settings.fishKeySavedAt != 0L
    // Not saveable: saved state is written to disk.
    var draft by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf(false) }
    val hint = if (saved) "已保存，可粘贴新的 Key" else "粘贴 API Key"

    fun save() {
        if (draft.isBlank()) return
        rejected = !actions.setFishKey(draft)
        if (!rejected) draft = ""
    }
    Group(
        "Fish Audio API Key",
        footnote = if (rejected) "这不像一个 API Key，请重新粘贴。" else "加密保存在这台手机上，保存后不再显示。",
        footnoteColor = if (rejected) colors.accentDestructive else colors.textTertiary,
    ) {
        Row(Modifier.padding(start = TakuSpacing.lg, end = TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    rejected = false
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                textStyle = TakuTheme.type.bodyLg.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
                decorationBox = { field ->
                    Box(Modifier.heightIn(min = 56.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) PanelText(hint, TakuTheme.type.bodyLg, color = colors.textPlaceholder, maxLines = 1)
                        field()
                    }
                },
            )
            if (draft.isNotBlank()) GlyphButton(TakuIcons.Check, "保存 API Key", ::save, size = 18.dp)
        }
        if (saved) {
            Hairline()
            PanelRow("移除已保存的 Key", ink = colors.accentDestructive, onClick = { actions.setFishKey(null) })
        }
    }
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
    Group("关于", footnote = "$CLIENT_NOTICE\nMIT License · Copyright (c) 2026 Ivan Malison") {
        PanelRow("开源许可", onClick = { open = !open }) { Disclosure(open) }
        if (open) {
            val assets = LocalContext.current.assets
            val text by produceState("正在读取…", assets) {
                value =
                    withContext(Dispatchers.IO) {
                        try {
                            assets.open("FREEFALL-LICENSE.txt").bufferedReader().use { it.readText() }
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
