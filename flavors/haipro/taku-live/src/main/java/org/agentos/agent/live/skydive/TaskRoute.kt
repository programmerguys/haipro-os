package org.agentos.agent.live.skydive

/** Who is asked to do an `@taku task`. Who really gets it can differ: see [org.agentos.agent.home.assistant.TakuLiveTasks]. */
enum class TaskRoute {
    /** The agent on this phone. */
    PHONE,

    /** The agent on this phone, working in an app on a background screen. */
    SCREEN,

    /** Codex on one of the user's computers. */
    CODEX,
    ;

    companion object {
        private val PREFIX = Regex("^(codex|screen|后台屏)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)

        private const val POLITE = "^(?:请你?|麻烦你?|你|帮我|帮忙|直接|现在|去|please |can you |could you |now )*"

        /** "让 Codex 修一下登录": an order to Codex. What follows must be work, not a question about Codex. */
        private val TO_CODEX =
            Regex(
                POLITE + "(?:(?:让|叫|请|用|找)\\s*codex\\s*(?:去|来|帮我|帮忙)*[\\s，,：:]*(?!是|有|能|会|可以|行|好|贵|要|怎么|多少|为什么|和|跟)(?=\\S{2})" +
                    "|(?:ask|tell|get|use) codex to )",
                RegexOption.IGNORE_CASE,
            )

        /** "把这个构建失败派给 Codex". */
        private val HANDED_TO_CODEX =
            Regex(
                POLITE + "(?:把.{2,}?(?:派给|交给|发给|丢给|转给)\\s*codex|(?:send|give|hand|assign|delegate) .{2,}? to codex)" +
                    "(?:\\s*(?:去|来)?(?:做|处理|干|修|写|查|弄|解决)?(?:一下)?吧?)?[\\s。.!！]*$",
                RegexOption.IGNORE_CASE,
            )

        private val ON_SCREEN =
            Regex(
                "(?<!不)(?<!别)(?<!不要)(?:去|在|到|用|开个?|放到?|切到)\\s*(?:一个|个|手机的?)?后台(?:的)?屏幕?|\\b(?:on|in|using|use|to) (?:a|the|your|my) background (?:screen|display)\\b",
                RegexOption.IGNORE_CASE,
            )

        private val QUESTION = Regex("[?？吗呢]\\s*$|是什么|什么意思|怎么用")

        /**
         * The route of a task and its text without the prefix. The prefix that the model writes always decides. Without
         * one, only words that plainly give the work to Codex or to the background screen do: naming them is not enough.
         */
        fun of(text: String): Pair<TaskRoute, String> {
            val task = text.trim()
            PREFIX.find(task)?.let { prefix ->
                val route = if (prefix.groupValues[1].equals("codex", ignoreCase = true)) CODEX else SCREEN
                return route to task.substring(prefix.range.last + 1).trim()
            }
            TO_CODEX.find(task)?.let { return CODEX to task.substring(it.range.last + 1).trim() }
            return when {
                HANDED_TO_CODEX.containsMatchIn(task) -> CODEX to task
                ON_SCREEN.containsMatchIn(task) && !QUESTION.containsMatchIn(task) -> SCREEN to task
                else -> PHONE to task
            }
        }
    }
}
