#!/usr/bin/env python3
"""Apply the Skydive interactive widget bridge patch to a build copy of haipro-skydive."""
from pathlib import Path
import shutil
import sys

HERE = Path(__file__).resolve().parent


def replace_once(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding='utf-8')
    if new in text:
        print(f'[skip] already patched: {path.name}')
        return
    count = text.count(old)
    if count != 1:
        raise RuntimeError(f'Expected 1 match in {path}, found {count}:\n{old[:180]}')
    path.write_text(text.replace(old, new, 1), encoding='utf-8')
    print(f'[ok] patched: {path.name}')


def main() -> int:
    if len(sys.argv) != 2:
        print('Usage: apply_widget_patch.py <skydive-build-root>', file=sys.stderr)
        return 2
    root = Path(sys.argv[1]).resolve()
    skydive = root / 'flavors/haipro/taku-live/src/main/java/org/agentos/agent/live/skydive'
    qwen = root / 'flavors/haipro/taku-live/src/main/java/org/agentos/agent/live/qwen'
    test_dir = root / 'flavors/haipro/taku-live/src/test/java/org/agentos/agent/live/skydive'
    agent_app = root / 'system/agent-app'

    for name in ('SkydiveWidget.kt', 'SkydiveWidgetBridge.kt'):
        shutil.copy2(HERE / name, skydive / name)
        print(f'[ok] copied {name}')
    shutil.copy2(HERE / 'SkydiveWidgetTest.kt', test_dir / 'SkydiveWidgetTest.kt')
    print('[ok] copied SkydiveWidgetTest.kt')

    # 1. SkydivePrompts.kt
    prompts = skydive / 'SkydivePrompts.kt'
    replace_once(
        prompts,
        '            "Every request gets a visible answer: a mark, or the finished action itself. Report only the result you " +',
        '            "When the user asks for an interactive widget, mini tool or floating card (工具卡/小工具/悬浮卡/互动卡片) on the current screen, " +\n'
        '            "use @taku widget instead of only circling or replying with plain text. " +\n'
        '            "Every request gets a visible answer: a mark, widget pill, or the finished action itself. Report only the result you " +',
    )
    replace_once(
        prompts,
        '            "@taku look x,y = the next frames show the area around image pixels x,y enlarged in a framed box, for small text. " +',
        '            "@taku widget {\\"label\\":\\"短标题\\",\\"x\\":X,\\"y\\":Y,\\"request\\":\\"完整可交互工具卡需求\\"} = place an interactive floating MDX tool card pill on the current screen " +\n'
        '            "(Xiaohongshu, WeChat, K-line, menu, pricing, comparison, calculator, etc.). x,y are image pixels (or normalized 0..1) near the relevant button/area; label is 2-6 Chinese chars; " +\n'
        '            "request describes the exact interactive slider/visual tool to build plus key numbers visible on screen. Use this whenever the user asks to put a widget/tool card on screen; do not only draw a circle or reply in text. " +\n'
        '            "After placing it, tell the user briefly to tap the black pill.\\n" +\n'
        '            "@taku look x,y = the next frames show the area around image pixels x,y enlarged in a framed box, for small text. " +',
    )

    # 2. SkydiveCommands.kt
    commands = skydive / 'SkydiveCommands.kt'
    replace_once(
        commands,
        '    /** Hand work to an agent in the background. */\n'
        '    data class Task(\n'
        '        val prompt: String,\n'
        '        val route: TaskRoute = TaskRoute.PHONE,\n'
        '    ) : ScreenCommand\n'
        '}',
        '    /** Hand work to an agent in the background. */\n'
        '    data class Task(\n'
        '        val prompt: String,\n'
        '        val route: TaskRoute = TaskRoute.PHONE,\n'
        '    ) : ScreenCommand\n\n'
        '    /** Place an interactive floating MDX widget pill via the Mac mini bridge. */\n'
        '    data class Widget(\n'
        '        val spec: SkydiveWidgetSpec,\n'
        '    ) : ScreenCommand\n'
        '}',
    )
    replace_once(
        commands,
        '    /** Speech is a reply, not an action: like ink, it does not depend on what happened to the commands before it. */\n'
        '    fun isSpeech(command: JsonObject): Boolean = localVerb(command) == "say"',
        '    /** Speech is a reply, not an action: like ink, it does not depend on what happened to the commands before it. */\n'
        '    fun isSpeech(command: JsonObject): Boolean = localVerb(command) == "say"\n\n'
        '    /** Placing a floating widget pill does not touch the underlying app, so animations must not block it. */\n'
        '    fun isWidget(command: JsonObject): Boolean = command.str("type") in WIDGET_TYPES || localVerb(command) in WIDGET_VERBS',
    )
    replace_once(
        commands,
        '                "computer.confirm" -> {\n'
        '                    // It may point at what it means.\n'
        '                    cursor = optionalPoint(this, cursor)\n'
        '                    val words = CONFIRM_WORDS.mapNotNull { str(it)?.trim()?.takeIf(String::isNotEmpty) }.distinctBy(String::lowercase)\n'
        '                    ScreenCommand.Confirm(words.firstOrNull(), words.drop(1).joinToString("\\n").ifEmpty { null }, this["ms"]?.number()?.takeIf { it.isFinite() && it > 0 }?.toLong())\n'
        '                }\n\n'
        '                else -> {',
        '                "computer.confirm" -> {\n'
        '                    // It may point at what it means.\n'
        '                    cursor = optionalPoint(this, cursor)\n'
        '                    val words = CONFIRM_WORDS.mapNotNull { str(it)?.trim()?.takeIf(String::isNotEmpty) }.distinctBy(String::lowercase)\n'
        '                    ScreenCommand.Confirm(words.firstOrNull(), words.drop(1).joinToString("\\n").ifEmpty { null }, this["ms"]?.number()?.takeIf { it.isFinite() && it > 0 }?.toLong())\n'
        '                }\n\n'
        '                in WIDGET_TYPES -> {\n'
        '                    ScreenCommand.Widget(SkydiveWidgetParser.fromJson(this, display))\n'
        '                }\n\n'
        '                else -> {',
    )
    replace_once(
        commands,
        '            "open" -> ScreenCommand.Open(argument(80, "@taku open needs an app name"))\n'
        '            "say" -> ScreenCommand.Say(argument(1_000, "@taku say needs the words to speak"))',
        '            "open" -> ScreenCommand.Open(argument(80, "@taku open needs an app name"))\n'
        '            "say" -> ScreenCommand.Say(argument(1_000, "@taku say needs the words to speak"))\n'
        '            in WIDGET_VERBS -> ScreenCommand.Widget(SkydiveWidgetParser.parse(rest, display))',
    )
    replace_once(
        commands,
        '        val POINTER_COMMANDS = setOf("computer.click", "computer.scroll", "computer.drag")',
        '        val POINTER_COMMANDS = setOf("computer.click", "computer.scroll", "computer.drag")\n'
        '        val WIDGET_TYPES = setOf("computer.widget", "place_widget", "mark_widget")\n'
        '        val WIDGET_VERBS = setOf("widget", "card", "place_widget", "mark_widget")',
    )
    replace_once(
        commands,
        '                "computer.confirm", "computer.confirm.cancel",\n'
        '            )',
        '                "computer.confirm", "computer.confirm.cancel",\n'
        '                "computer.widget", "place_widget", "mark_widget",\n'
        '            )',
    )

    # 3. SkydiveSession.kt
    session = skydive / 'SkydiveSession.kt'
    replace_once(
        session,
        '    /** Throws [SkydiveRejected] when the task was not handed over. Its answer arrives through [notices]. */\n'
        '    suspend fun startTask(\n'
        '        prompt: String,\n'
        '        route: TaskRoute,\n'
        '    ): Unit = throw SkydiveRejected("no background agent is available")',
        '    /** Throws [SkydiveRejected] when the task was not handed over. Its answer arrives through [notices]. */\n'
        '    suspend fun startTask(\n'
        '        prompt: String,\n'
        '        route: TaskRoute,\n'
        '    ): Unit = throw SkydiveRejected("no background agent is available")\n\n'
        '    /** Throws [SkydiveRejected] when the floating MDX widget pill could not be placed. */\n'
        '    suspend fun placeWidget(spec: SkydiveWidgetSpec): String = throw SkydiveRejected("floating widgets are unavailable")',
    )

    # 4. SkydiveAgent.kt
    agent = skydive / 'SkydiveAgent.kt'
    replace_once(
        agent,
        '                } else if (commands.isSpeech(command)) {\n'
        '                    true',
        '                } else if (commands.isSpeech(command) || commands.isWidget(command)) {\n'
        '                    true',
    )
    replace_once(
        agent,
        '            val held = asked != null && !drawing && !commands.isSpeech(command) && type !in WHILE_ASKING',
        '            val held = asked != null && !drawing && !commands.isSpeech(command) && !commands.isWidget(command) && type !in WHILE_ASKING',
    )
    replace_once(
        agent,
        '                        is ScreenCommand.Task -> {\n'
        '                            kind = "task"\n'
        '                            session.startTask(action.prompt, action.route)\n'
        '                            steps += PhoneActionStep(steps.size + 1, "task", action.prompt, "ok", backend = session.backend)\n'
        '                            session.note(passedOn(action.route))\n'
        '                        }',
        '                        is ScreenCommand.Task -> {\n'
        '                            kind = "task"\n'
        '                            session.startTask(action.prompt, action.route)\n'
        '                            steps += PhoneActionStep(steps.size + 1, "task", action.prompt, "ok", backend = session.backend)\n'
        '                            session.note(passedOn(action.route))\n'
        '                        }\n\n'
        '                        is ScreenCommand.Widget -> {\n'
        '                            kind = "widget"\n'
        '                            val note = session.placeWidget(action.spec)\n'
        '                            answers++\n'
        '                            latestReply = "已放置工具卡：${action.spec.label}"\n'
        '                            steps += PhoneActionStep(steps.size + 1, "widget", "${action.spec.label}: ${action.spec.request}", "ok", backend = session.backend)\n'
        '                            session.note(note)\n'
        '                            progress(SessionPhase.LISTENING, "已放置工具卡：${action.spec.label}，点胶囊展开")\n'
        '                        }',
    )

    # 5. AndroidSkydiveSession.kt
    android_session = skydive / 'AndroidSkydiveSession.kt'
    replace_once(
        android_session,
        '            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)\n'
        '        }\n'
        '    }',
        '            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)\n'
        '        }\n'
        '    }\n\n'
        '    override suspend fun placeWidget(spec: SkydiveWidgetSpec): String {\n'
        '        val note = SkydiveWidgetBridge.place(app, spec)\n'
        '        withContext(Dispatchers.Main.immediate) {\n'
        '            SessionNotice.show(app, "已放置悬浮工具卡：${spec.label}（点胶囊展开）", SessionNotice.LONG_MS)\n'
        '        }\n'
        '        return note\n'
        '    }',
    )

    # 6. QwenTools.kt (parity when user switches backend to Qwen)
    qwen_tools = qwen / 'QwenTools.kt'
    replace_once(
        qwen_tools,
        '            "run_task" -> local("task " + (str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")))',
        '            "run_task" -> local("task " + (str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")))\n'
        '            "place_widget" -> {\n'
        '                val label = str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")\n'
        '                val req = str("prompt")?.trim()?.takeIf { it.isNotEmpty() } ?: label\n'
        '                val spot = runCatching { point("point") }.getOrNull()\n'
        '                val payload = buildJsonObject {\n'
        '                    put("label", label.take(10))\n'
        '                    put("request", req)\n'
        '                    if (spot != null) {\n'
        '                        put("x", spot.x)\n'
        '                        put("y", spot.y)\n'
        '                    }\n'
        '                }.toString()\n'
        '                local("widget $payload", ends = true)\n'
        '            }',
    )
    replace_once(
        qwen_tools,
        '                "run_task" to "把不需要看屏幕的工作（联网搜索、调研、长任务）交给手机上的后台 Agent。text 是完整的任务说明，包含用户给的所有细节。" +',
        '                "place_widget" to "在当前屏幕放置可交互悬浮工具卡胶囊。text 是 2-6 字短标题，point 是位置 [x,y]，prompt 是完整可交互工具需求与屏幕关键数值。" +\n'
        '                    "用户要求放工具卡/小工具/悬浮卡时用这个，不要只画圈或口头描述。",\n'
        '                "run_task" to "把不需要看屏幕的工作（联网搜索、调研、长任务）交给手机上的后台 Agent。text 是完整的任务说明，包含用户给的所有细节。" +',
    )
    replace_once(
        qwen_tools,
        '                                putJsonObject("text") { put("type", "string") }',
        '                                putJsonObject("text") { put("type", "string") }\n'
        '                                putJsonObject("prompt") { put("type", "string") }',
    )

    # 7. Network security config (extend existing taku_network_security.xml to allow Mac mini 192.168.1.4)
    nsc = agent_app / 'modules/taku-agent/android/src/main/res/xml/taku_network_security.xml'
    replace_once(
        nsc,
        '    <domain includeSubdomains="false">127.0.0.1</domain>\n'
        '    <domain includeSubdomains="false">localhost</domain>',
        '    <domain includeSubdomains="false">127.0.0.1</domain>\n'
        '    <domain includeSubdomains="false">localhost</domain>\n'
        '    <domain includeSubdomains="false">192.168.1.4</domain>',
    )

    # 8. Bump versionCode 35 -> 36 and versionName so upgrade is obvious in dumpsys package
    app_json = agent_app / 'app.json'
    replace_once(
        app_json,
        '    "version": "0.5.23",\n',
        '    "version": "0.5.23-widget1",\n',
    )
    replace_once(
        app_json,
        '      "versionCode": 35,\n',
        '      "versionCode": 36,\n',
    )

    print('[done] All Skydive widget patches applied.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
