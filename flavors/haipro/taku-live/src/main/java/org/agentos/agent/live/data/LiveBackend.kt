package org.agentos.agent.live.data

import org.agentos.agent.live.local.LocalEndpoint
import org.agentos.agent.live.log.Rates
import org.agentos.agent.live.qwen.QwenEndpoint
import org.agentos.agent.live.qwen.QwenPrices

/** Who sees the screen, hears the user and decides what to do. Only the user can choose, in the panel: it is where their data goes. */
enum class LiveBackend(
    val label: String,
    val detail: String,
    /** As the consent names it. */
    val recipient: String,
    val cost: String,
    /** For the log. */
    val model: String,
    /** Null when nobody publishes a price per token. */
    val rates: Rates?,
    /** What leaves the phone while the user talks. */
    val voice: String = "麦克风声音",
    /** What else the user should know before they agree. */
    val caution: String = "",
) {
    /** The service does not say which model it is. */
    SKYDIVE("默认", "OpenAI，用 ChatGPT 账号，网络要能访问 OpenAI", "OpenAI", "会话消耗账号额度。", "skydive", null),
    QWEN("阿里云 Qwen3.8 Omni", "国内直连，用百炼 API Key", "阿里云百炼", "会话按用量从你的百炼账户计费。", QwenEndpoint.MODEL, QwenPrices.RATES),

    /** A model on the user's own computer, see [LocalEndpoint]. It cannot hear, so the phone turns speech into text itself. */
    LOCAL(
        "本机局域网 Qwen3-VL-2B（免费）",
        "免费 · ¥0，画面只发到你自己的电脑，语音在手机上识别",
        "你在设置里填写的局域网电脑",
        "免费，不消耗任何额度。",
        LocalEndpoint.MODEL,
        Rates.FREE,
        voice = "你说的话（文字）",
        caution = "这条连接没有密码，用 http 时也不加密，请只在信得过的网络里使用。",
    ),
    ;

    /** After Chinese text: a Latin name takes a space before it. */
    val spacedRecipient get() = if (recipient.first().code < 128) " $recipient" else recipient

    /** Its answers cost the user money, token by token. */
    val bills get() = rates != null && rates !== Rates.FREE

    companion object {
        fun named(name: String?): LiveBackend? = entries.firstOrNull { it.name == name }
    }
}
