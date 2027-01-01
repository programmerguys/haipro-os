package org.agentos.agent.live.qwen

/**
 * What the user wanted, what was done about it and what was said, in few words. The service bills everything that the
 * conversation holds again with every answer, so [QwenDialog] removes older turns from it. This takes their place.
 *
 * Not thread-safe.
 */
internal class QwenMemory {
    /** [words] is null until the transcript is there. */
    class Request(
        var words: String?,
    ) {
        val steps = mutableListOf<String>()
        var said = ""
    }

    private val requests = mutableListOf<Request>()

    /** The last request, as far as its words are known. */
    val words get() = requests.lastOrNull()?.words.orEmpty()

    /** What was done about the last request. */
    val steps get() = requests.lastOrNull()?.steps?.takeLast(STEPS).orEmpty()

    /** The words of the request before the last one. */
    val earlier get() = requests.getOrNull(requests.size - 2)?.words?.take(LONGEST_TEXT)?.ifEmpty { null }

    /** The user asked for something else. */
    fun asked(words: String?): Request {
        if (requests.size > EARLIER) requests.removeAt(0)
        return Request(words).also(requests::add)
    }

    /** The transcript of a spoken request. Without words it was none: the one before goes on. */
    fun heard(
        request: Request,
        words: String,
    ) {
        request.words = words
        if (words.isNotEmpty()) return
        val index = requests.indexOf(request)
        if (index < 0) return
        requests.removeAt(index)
        requests.getOrNull(index - 1)?.let {
            it.steps += request.steps
            if (request.said.isNotEmpty()) it.said = request.said
        }
    }

    fun did(step: String) {
        requests.lastOrNull()?.let { it.steps += step }
    }

    fun said(text: String) {
        requests.lastOrNull()?.said = text.take(LONGEST_TEXT)
    }

    /** [news]: the user is asking for something else right now, so all of this is the past. */
    fun tell(news: Boolean): String {
        val current = if (news) null else requests.lastOrNull()
        val lines = requests.filter { it !== current }.map { "以前的要求：${it.describe(LONGEST_TEXT, EARLIER_STEPS)}" }
        return (lines + listOfNotNull(current?.let { "现在的要求：${it.describe(LONGEST_REQUEST, STEPS)}" })).joinToString("\n")
    }

    private fun Request.describe(
        longest: Int,
        most: Int,
    ) = buildString {
        append(words?.let { "“${it.take(longest)}”。" } ?: "用户刚才说的话。")
        if (steps.isNotEmpty()) append("已经做过：${steps.takeLast(most).joinToString("，")}。")
        if (said.isNotEmpty()) append("你对用户说过：“$said”。")
    }

    private companion object {
        /** Enough for "and now the other one" or "yes, send it". */
        const val EARLIER = 4
        const val EARLIER_STEPS = 8
        const val STEPS = 40
        const val LONGEST_REQUEST = 1_000
        const val LONGEST_TEXT = 120
    }
}
