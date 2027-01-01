package org.agentos.agent.live.log

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/** What a log must not keep, although the user said it or the phone knows it. */
internal object Sensitive {
    const val HIDDEN = "[hidden]"

    private val TOPIC =
        Regex(
            "密码|口令|验证码|校验码|动态码|密钥|身份证|银行卡|信用卡|卡号|password|passcode|passwd|passphrase|\\bpin\\b|pin ?码|" +
                "verification code|\\botp\\b|\\bcvv\\b|api ?key|\\btoken\\b|\\bsecret\\b|card number",
            RegexOption.IGNORE_CASE,
        )

    /** Runs that can be a password or a code: typed, spoken digit by digit, or spoken in Chinese. */
    private val VALUE =
        Regex("[A-Za-z0-9](?:[\\s,，、.-]?[0-9]){3,}|[!-~]{4,}|[零〇一二三四五六七八九幺两](?:[\\s,，、]?[零〇一二三四五六七八九幺两]){3,}")

    /** Keys and tokens of any service, wherever they turn up. The last one must leave UUIDs alone. */
    private val KEY =
        Regex("(?:sk|pk|rk)-[A-Za-z0-9_-]{12,}|AIza[A-Za-z0-9_-]{30,}|eyJ[A-Za-z0-9_-]{8,}[A-Za-z0-9._-]*|(?<=Bearer )\\S+|(?<![A-Za-z0-9_])[A-Za-z0-9_]{32,}")

    fun mentionedIn(text: String) = TOPIC.containsMatchIn(text)

    /** For a text about a password or a code. It hides too much rather than too little. */
    fun mask(text: String) = VALUE.replace(text) { if (TOPIC.matches(it.value)) it.value else HIDDEN }

    /** The last step before anything is written. [secrets] are the phone's own. */
    fun scrub(
        element: JsonElement,
        secrets: Collection<String>,
    ): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(element.entries.associate { (key, value) -> scrub(key, secrets) to scrub(value, secrets) })
            is JsonArray -> JsonArray(element.map { scrub(it, secrets) })
            is JsonPrimitive -> if (element.isString) JsonPrimitive(scrub(element.content, secrets)) else element
        }

    private fun scrub(
        text: String,
        secrets: Collection<String>,
    ) = KEY.replace(secrets.fold(text) { left, secret -> if (secret.isEmpty()) left else left.replace(secret, HIDDEN) }, HIDDEN)

    /** The first 8 digits of SHA-256. Two sessions with the same one had the same prompt. */
    fun fingerprint(prompt: String): String =
        MessageDigest.getInstance("SHA-256").digest(prompt.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
}
