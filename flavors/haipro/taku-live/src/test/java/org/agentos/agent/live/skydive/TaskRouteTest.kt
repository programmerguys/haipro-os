package org.agentos.agent.live.skydive

import org.agentos.agent.live.skydive.TaskRoute.CODEX
import org.agentos.agent.live.skydive.TaskRoute.PHONE
import org.agentos.agent.live.skydive.TaskRoute.SCREEN
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskRouteTest {
    private fun check(
        route: TaskRoute,
        vararg tasks: Pair<String, String>,
    ) = tasks.forEach { (text, task) -> assertEquals(text, route to task, TaskRoute.of(text)) }

    private fun whole(
        route: TaskRoute,
        vararg tasks: String,
    ) = tasks.forEach { assertEquals(it, route to it, TaskRoute.of(it)) }

    @Test fun thePrefixAlwaysDecides() {
        check(
            CODEX,
            "codex: fix the login crash" to "fix the login crash",
            " Codex：修一下登录崩溃 " to "修一下登录崩溃",
            "codex: 在后台屏是什么意思？" to "在后台屏是什么意思？",
            "codex:" to "",
        )
        check(SCREEN, "screen: 查明天去东京的机票" to "查明天去东京的机票", "SCREEN：让 Codex 官网打开着" to "让 Codex 官网打开着", "后台屏：查机票" to "查机票")
    }

    @Test fun anOrderToCodexGoesToCodex() {
        check(
            CODEX,
            "让 Codex 修一下登录崩溃" to "修一下登录崩溃",
            "请让codex帮我看看为什么构建失败" to "看看为什么构建失败",
            "帮我叫 Codex 去写一个测试" to "写一个测试",
            "用 Codex 重构设置页" to "重构设置页",
            "ask Codex to fix the flaky test" to "fix the flaky test",
            "Please tell codex to update the docs" to "update the docs",
        )
        whole(CODEX, "把登录崩溃派给 Codex", "把这个任务交给 Codex 处理一下吧。", "send the failing build to Codex")
    }

    @Test fun namingCodexIsNoOrder() =
        whole(
            PHONE,
            "Codex 是什么",
            "查一下 Codex 和 Claude 哪个好",
            "用 Codex 要多少钱",
            "让 Codex 和 Claude 比一比的文章有哪些",
            "不要让 Codex 做，你来查",
            "别派给 Codex",
            "what can Codex do",
            "find out how to ask Codex to write tests",
            "查一下怎么把任务派给 Codex 而不用电脑",
        )

    @Test fun aWishForTheBackgroundScreenGoesThere() =
        whole(
            SCREEN,
            "去后台屏帮我查机票",
            "在后台屏操作携程，看看周五的酒店",
            "帮我在后台屏幕上打开大众点评找一家川菜馆",
            "look up flights on the background screen",
        )

    @Test fun namingTheBackgroundScreenIsNoWish() =
        whole(PHONE, "后台屏是什么", "在后台屏是什么意思", "后台屏怎么用", "不要在后台屏查，直接搜", "查一下后台播放怎么开", "查明天的天气")
}
