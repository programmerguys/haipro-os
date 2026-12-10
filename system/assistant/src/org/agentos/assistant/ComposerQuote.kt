package org.agentos.assistant

import java.io.IOException
import org.json.JSONObject

/**
 * The earlier item the next message replies to (long press → Quote): one of the user's own
 * messages, a Taku reply, a task card or a generated card. The native draft owns it beside the
 * attachments and plugins, so agents read and set it through the same composer calls as the GUI.
 * No Android access here.
 */
internal object ComposerQuote {
    /** `selection`: text the user selected in another app (Fusion text menu, FM-4); title is that app's name. */
    val KINDS = setOf("message", "reply", "task", "card", "selection")
    /** Longest quoted text kept; longer text is cut with an ellipsis (the model gets the same excerpt). */
    const val TEXT_LIMIT = 2_000
    private const val TITLE_LIMIT = 120
    private val ID = Regex("[A-Za-z0-9_.:/@-]{1,200}")

    /**
     * The stored `{id, kind, text, title?}` for a requested quote; anything malformed is
     * `INVALID_ARGUMENT`. Control characters become spaces (newlines kept in the text); then cleaned as the send cleans it.
     */
    @JvmStatic
    fun resolve(value: Any?): JSONObject {
        val quote = value as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
        for (key in quote.keys()) if (key !in setOf("id", "kind", "text", "title")) throw IOException("INVALID_ARGUMENT")
        val id = quote.opt("id") as? String ?: throw IOException("INVALID_ARGUMENT")
        val kind = quote.opt("kind") as? String ?: throw IOException("INVALID_ARGUMENT")
        val raw = quote.opt("text") as? String ?: throw IOException("INVALID_ARGUMENT")
        if (!ID.matches(id) || kind !in KINDS || raw.length > 48_000) throw IOException("INVALID_ARGUMENT")
        val text = cut(clean(raw, true).trim(), TEXT_LIMIT)
        if (text.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val result = JSONObject().put("id", id).put("kind", kind).put("text", text)
        if (quote.has("title")) {
            val title = cut(clean(quote.opt("title") as? String ?: throw IOException("INVALID_ARGUMENT"), false).trim(), TITLE_LIMIT)
            if (title.isNotEmpty()) result.put("title", title)
        }
        return result
    }

    @JvmStatic
    fun isId(value: String): Boolean = ID.matches(value)

    /**
     * Control characters become spaces (newlines kept in the text), then the send's own cleaning
     * (ComposerInput.clean, as appendQuote applies it) drops format controls and lone surrogates, so
     * what is stored is exactly what is sent, and a quote with nothing left is refused here, not at send.
     */
    private fun clean(value: String, newlines: Boolean): String = org.agentos.lab.ComposerInput.clean(buildString(value.length) {
        for (c in value) append(if (c == '\n' && newlines) '\n' else if (c.isISOControl() || c == '\u2028' || c == '\u2029') ' ' else c)
    }, newlines)


    private fun cut(text: String, limit: Int): String {
        if (text.codePointCount(0, text.length) <= limit) return text
        return text.substring(0, text.offsetByCodePoints(0, limit - 1)).trimEnd() + "…"
    }
}
