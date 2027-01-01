package org.agentos.agent.live.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenOutline.Element
import org.agentos.agent.live.control.ScreenOutline.Kind
import org.agentos.agent.live.local.LocalAction.called
import org.agentos.agent.live.local.LocalAction.fits
import org.agentos.agent.live.local.LocalAction.leadingTo
import org.agentos.agent.live.local.LocalAction.named
import org.agentos.agent.live.local.LocalAction.plain
import org.agentos.agent.live.local.LocalAction.text
import org.agentos.agent.live.qwen.QwenDialog
import org.agentos.agent.live.qwen.QwenTools
import org.agentos.agent.live.skydive.TaskRoute
import kotlin.math.abs

/**
 * The common sense that a model of two billion parameters lacks. Of 60 requests on real screens it got 17 wrong, most of
 * them of a kind that needs no model at all: it did not go back when told to, did not find a button by its name, or went
 * on after it was done, fifteen times. So the phone
 *
 * - carries out by itself what leaves nothing to think about, such as "back" or "open X" with an X on the screen,
 * - gives the model one part of a longer request at a time,
 * - and keeps it from repeating itself, from giving up too early, and from what cannot be taken back.
 *
 * The log shows which answers are the phone's own (`by`) and what the model wanted instead (`instead_of`).
 *
 * Not thread-safe.
 */
internal class LocalJudge(
    private val tools: QwenTools,
    /** The phone has exactly one app of this name. */
    private val isApp: (String) -> Boolean,
    /** What was meant by words that the phone only heard, with the names on the screen. */
    private val mend: (String, List<String>) -> String = { heard, _ -> heard },
) {
    private var asked: QwenDialog.Question? = null
    private var parts = emptyList<String>()
    private var part = 0

    /** How many steps the parts before this one took. */
    private var taken = 0

    /** What was done last in this part came from [shortcut], and whether that was all there is to do. */
    private var ours = false
    private var enough = true

    /** What "it" is. */
    private var touched = ""

    /** Where the last tap went, and what else was on that page. */
    private var pressed: Pair<List<Int>, Set<String>>? = null

    /** [question], as far as the model has to know it. Call this first. [spoken]: the request was not typed. */
    fun part(
        question: QwenDialog.Question,
        spoken: Boolean = false,
    ): QwenDialog.Question {
        val names = question.picture.outline?.elements.orEmpty().map { it.name.substringBefore(' ') }

        fun meant(words: String): String {
            if (!spoken) return words
            // What is to be written down stays as it was heard.
            val content = CONTENT.find(words)?.range?.last?.plus(1) ?: words.length
            return mend(words.take(content), names) + words.drop(content)
        }
        // The next part is asked for with the same question.
        if (question !== asked && (question.steps.isEmpty() || question.request != asked?.request)) {
            parts = meant(question.request).let { if (TaskRoute.of(it).first == TaskRoute.PHONE) split(it) else listOf(it) }
            part = 0
            taken = 0
            ours = false
        }
        asked = question
        val earlier = if (part > 0) parts[part - 1] else question.earlier
        return QwenDialog.Question(question.picture, meant(parts[part]), question.steps.drop(taken), earlier, question.news)
    }

    /** After [answer], the next part is to be looked at on the same picture. */
    fun goesOn(
        answer: JsonObject,
        question: QwenDialog.Question,
    ): Boolean {
        if (answer.str("action") != "done" || part >= parts.lastIndex) return false
        part++
        taken = question.steps.size
        ours = false
        return true
    }

    /** What the phone can decide by itself, null when the model has to. */
    fun shortcut(question: QwenDialog.Question): JsonObject? {
        val last = question.steps.lastOrNull()
        val end = TO_THE_END.matchEntire(question.request.bare())
        val answer =
            when {
                end != null ->
                    if (last?.endsWith(QwenDialog.UNMOVED) == true || question.steps.size >= MOST_SWIPES) {
                        LocalAction.DONE
                    } else {
                        LocalAction.swipe(if (UPWARD.containsMatchIn(end.value)) "down" else "up")
                    }
                // The model opened the app, because the phone did not know the names of its apps yet.
                wish(question.request.bare())?.let { (verb, name) -> verb == "打开" && last == "open_app $name" } == true -> LocalAction.DONE
                !ours || last == null ->
                    // Scrolling may have brought up what it was looking for.
                    if (question.steps.all { it.startsWith("swipe") }) command(question.request, question.picture.outline) else null
                last.endsWith(QwenDialog.FAILED) ->
                    if (question.steps.size <= MOST_TRIES) command(question.request, question.picture.outline) else null
                last.endsWith(QwenDialog.UNMOVED) && last.startsWith("tap") -> null
                enough -> LocalAction.DONE
                else -> if (question.steps.size <= MOST_TRIES) command(question.request, question.picture.outline, last) else null
            }
        ours = answer != null
        return answer?.let { JsonObject(it + ("by" to JsonPrimitive("phone"))) }
    }

    /** [last]: the step that led here and was not all of it. */
    private fun command(
        request: String,
        outline: ScreenOutline?,
        last: String? = null,
    ): JsonObject? {
        val words = request.bare()
        enough = true
        FIXED.forEach { (form, call) -> if (form.matches(words)) return call }
        // The model does not know about the others who can work for the user.
        if (TaskRoute.of(request).first != TaskRoute.PHONE) return LocalAction.call("run_task") { text(request) }
        if (outline == null) return null
        TYPE.matchEntire(words)?.let { typed -> return LocalAction.call("type_text") { text(typed.groupValues[1].trim().trim('“', '”', '"')) }.takeIf { outline.cursor } }
        SEARCH.matchEntire(words)?.let { return search(it.groupValues[1].trim('“', '”', '"'), outline, last) }
        STATE.matchEntire(words)?.let { asked ->
            val switch = outline.named(asked.groupValues[1], switch = true)?.takeIf { it.kind == Kind.SWITCH } ?: return null
            return LocalAction.say("“${switch.name}”现在是${if (switch.on) "开" else "关"}着的。")
        }
        val (verb, said) = wish(words) ?: return null
        val name = if (said in IT) touched else said
        val off = verb[0] == '关' || verb == "取消"
        val on = verb[0] == '开' || verb == "打开" || verb == "启用"
        val target = outline.named(name, switch = on || off)
        if (target == null) {
            // The title of the page, or the tab that is open.
            if (!off && outline.elements.any { it.kind == Kind.WORDS && it.box.bottom < outline.height / 7 && it.name.called(name) }) return LocalAction.DONE
            if (verb == "打开" && isApp(name.plain())) return LocalAction.call("open_app") { text(name) }
            // A row that tells what is behind it. One such step is as far as this goes.
            val way = if (off || last != null) null else outline.leadingTo(name)
            return way?.let { LocalAction.tap(it, outline) }?.also { enough = false }
        }
        if (verb == "找到") return LocalAction.circle(target, outline)
        val switch = target.kind == Kind.SWITCH
        return when {
            off && !switch -> null
            switch && (on || off) && target.on == on -> LocalAction.say("“${target.name}”已经是${if (on) "开" else "关"}着的。")
            else -> LocalAction.tap(target, outline)
        }
    }

    private val Element.on get() = state.substringBefore('，') in ON

    /** Into the field for it, the words, and Enter. */
    private fun search(
        words: String,
        outline: ScreenOutline,
        last: String?,
    ): JsonObject? {
        enough = last?.startsWith("type_text") == true
        return when {
            enough -> key("enter")
            outline.cursor -> LocalAction.call("type_text") { text(words) }
            last == null -> outline.searchField()?.let { LocalAction.tap(it, outline) }
            else -> null
        }
    }

    private fun ScreenOutline.searchField() = elements.singleOrNull { it.kind == Kind.FIELD } ?: controls.singleOrNull { it.name.startsWith("搜索") }

    /** Without what only makes it polite. */
    private fun String.bare() = trim().trimEnd('。', '！', '!', '.', '，', '？', '?').replace(POLITE_START, "").replace(POLITE_END, "").trim()

    private val ScreenOutline.cursor get() = elements.any { it.kind == Kind.FIELD && "有光标" in it.state }

    /** What is to be done with which control. */
    private fun wish(words: String): Pair<String, String>? =
        TOUCH.matchEntire(words)?.let { it.groupValues[1] to it.groupValues[2] } ?: PUT.matchEntire(words)?.let { it.groupValues[2] to it.groupValues[1] }

    /** What the model wants, or something better. */
    fun check(
        answer: LocalAction.Aimed,
        question: QwenDialog.Question,
    ): JsonObject {
        val step = tools.outline(answer.name, answer.arguments.toString())
        val better = better(answer, step, question) ?: return answer.arguments
        return JsonObject(better + ("instead_of" to JsonPrimitive(step)))
    }

    /** For "it", and to notice a button that turned into its opposite. */
    fun remember(
        answer: JsonObject,
        outline: ScreenOutline?,
    ) {
        val action = answer.str("action")
        if (action in setOf("tap", "circle")) answer.str("text")?.takeIf { it.isNotEmpty() }?.let { touched = it.substringBefore(' ') }
        if (action == "tap") pressed = outline?.let { answer.point() to it.names() }
    }

    private fun JsonObject.point() = (this["point"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }

    private fun ScreenOutline.names() = elements.mapTo(mutableSetOf()) { it.name }

    /** "Start" became "Pause" on the same page. Pressing it again would undo what was asked for. */
    private fun undoes(
        answer: LocalAction.Aimed,
        question: QwenDialog.Question,
    ): Boolean {
        val (point, names) = pressed ?: return false
        val last = question.steps.lastOrNull() ?: return false
        val worked = last.startsWith("tap") && !last.endsWith(QwenDialog.UNMOVED) && !last.endsWith(QwenDialog.FAILED)
        val now = answer.arguments.point()
        val name = answer.target?.name?.substringBefore(' ').orEmpty()
        return worked && now.size == 2 && point.size == 2 && now.zip(point).all { (a, b) -> abs(a - b) <= SAME_SPOT } &&
            name.isNotEmpty() && name != touched && name !in question.request && times(question.request) == 1 &&
            !ENDLESS.containsMatchIn(question.request) && question.picture.outline?.names().orEmpty().count { it in names } * 2 >= names.size
    }

    private fun better(
        answer: LocalAction.Aimed,
        step: String,
        question: QwenDialog.Question,
    ): JsonObject? {
        val outline = question.picture.outline
        val called = answer.target?.name.orEmpty()
        if (answer.name != "circle") {
            val risk = RISKY.entries.firstOrNull { it.key in called }
            if (risk != null && risk.value !in question.request) return LocalAction.say("要点“$called”吗？要的话请说“${risk.key}”。")
        }
        return when (answer.name) {
            "say" -> {
                // Words are no answer to an order. What it did not find is further down.
                val order = wish(question.request.bare())?.takeIf { (verb, wanted) -> verb !in LOOKING && outline?.named(wanted) == null }
                // Nor is it one to say the question once more.
                val parrots = answer.arguments.str("text").orEmpty().asked() == question.request.asked()
                order?.let { furtherDown(question) } ?: LocalAction.say("这个我看不出来。").takeIf { parrots }
            }
            // It likes to search for what it does not see, with the first words that come to its mind.
            "tap" -> if (called.startsWith("搜索") && "搜" !in question.request && wish(question.request.bare()) != null) furtherDown(question) else again(answer, step, question) ?: LocalAction.DONE.takeIf { undoes(answer, question) }
            // Nor does it help to open an app that nobody spoke of.
            "open_app" -> if (answer.arguments.str("text").orEmpty() !in question.request && wish(question.request.bare()) != null) furtherDown(question) else again(answer, step, question)
            "type_text" ->
                if (outline == null || outline.cursor || repeats(step, question).isNotEmpty()) {
                    again(answer, step, question)
                } else {
                    outline.searchField()?.let { LocalAction.tap(it, outline) }
                }
            "circle" -> {
                // It points somewhere even if there is no such thing on the screen.
                val label = answer.arguments.str("text").orEmpty()
                if (answer.target == null || called.fits(label)) again(answer, step, question) else furtherDown(question) ?: LocalAction.say("这一页上没有找到“$label”。")
            }
            in REPEATED -> again(answer, step, question)
            else -> null
        }
    }

    private fun String.asked() = plain().trimEnd('？', '?', '。', '！')

    /** Null at the end of the page. */
    private fun furtherDown(question: QwenDialog.Question) =
        LocalAction.swipe("up").takeIf { question.picture.outline != null && question.steps.none { it.endsWith(QwenDialog.UNMOVED) } }

    /** The same step just before this one, with nothing else in between. */
    private fun repeats(
        step: String,
        question: QwenDialog.Question,
    ) = question.steps.takeLastWhile { it.removeSuffix(QwenDialog.UNMOVED) == step }

    private fun again(
        answer: LocalAction.Aimed,
        step: String,
        question: QwenDialog.Question,
    ): JsonObject? {
        if (step == "press_key backspace") return null
        val request = question.request
        val before = repeats(step, question)
        val scrolls = answer.name == "swipe" && SCROLLING.containsMatchIn(request)
        return when {
            before.isEmpty() -> LocalAction.say("我在同样的几步之间来回，先停在这里。").takeIf { question.steps.count { it == step } >= MOST_VISITS }
            before.last().endsWith(QwenDialog.UNMOVED) ->
                when {
                    scrolls || answer.name == "circle" -> LocalAction.DONE
                    answer.name == "swipe" -> LocalAction.say("已经到头了，没有找到。")
                    before.size > 1 && before.all { it.endsWith(QwenDialog.UNMOVED) } -> LocalAction.say("试了两次都没有反应，我先停在这里。")
                    else -> null
                }
            ENDLESS.containsMatchIn(request) -> null
            // A page with a clock on it looks new even at its end.
            answer.name == "swipe" && before.size >= MOST_SWIPES -> LocalAction.say("找了很久没有找到，我先停在这里。")
            before.size < times(request) -> null
            // It worked. A model that cannot tell when it is done would do it once more.
            answer.name == "swipe" -> LocalAction.DONE.takeIf { scrolls }
            answer.name == "tap" || answer.name == "long_press" -> LocalAction.DONE.takeIf { answer.target.meant(request) }
            else -> LocalAction.DONE
        }
    }

    /** "Next" may be there once more on the next page. A switch would go back. */
    private fun Element?.meant(request: String) = this != null && (kind == Kind.SWITCH || name.isNotEmpty() && name.substringBefore(' ') in request)

    /** "Back three times". */
    private fun times(request: String): Int {
        val number = TIMES.find(request)?.groupValues?.get(1) ?: return 1
        return number.toIntOrNull() ?: if (number == "两") 2 else NUMBERS.indexOf(number) + 1
    }

    private fun split(request: String): List<String> {
        val parts = mutableListOf<String>()
        var from = 0
        for (gap in NEXT.findAll(request)) {
            val part = request.substring(from, gap.range.first)
            // What follows may be part of the message that the user dictates.
            if (CONTENT.containsMatchIn(part)) break
            if (part.isBlank()) continue
            parts += part
            from = gap.range.last + 1
        }
        return parts + request.substring(from)
    }

    private companion object {
        const val MOST_TRIES = 3

        /** The same step this often, with others in between, is a circle. */
        const val MOST_VISITS = 4

        /** The longest pages of the system settings take six. */
        const val MOST_SWIPES = 10

        /** In thousandths of the screen. */
        const val SAME_SPOT = 25

        val POLITE_START = Regex("^(然后|接着|请|麻烦|帮我|帮忙|给我|现在|那就|那|再|好的?，?)+")
        val POLITE_END = Regex("(一下|吧|呗|哦|啊|，?谢谢)+$")
        val IT = setOf("它", "这个", "那个", "进去", "去")
        val TYPE = Regex("(?:输入|打字|键入)[:： ]?(.+)")

        /** "Search for X in Y" may first have to open Y. */
        val SEARCH = Regex("(?:搜索|搜一下|搜一搜|搜)(?:一下)?[:： ]?(.+)")
        val STATE = Regex("(.+?)(?:现在|目前)?是?(?:开着|打开|开|关着|关)(?:的|了)?(?:吗|没有?|没)")
        val TOUCH = Regex("(找到|打开|开启|启用|点一下|点击|点开|点按|点|进入|进到|进|切换到|切到|看一下|看看|看|选择|选中|选|按一下|按|回到|关掉|关闭|关上|关|取消)(.+)")

        /** "Look what he wrote" is a question. */
        val LOOKING = setOf("看一下", "看看", "看", "选择", "选中", "选", "回到")
        val PUT = Regex("把(.+?)(打开|开启|启用|开开|关掉|关闭|关上)")
        val ON = setOf("开", "开启", "已开启", "打开", "已打开", "已勾选", "已选中", "on", "checked")

        /** "往下滑" asks for what is further down, everywhere. "往上滑" may mean either, so the model has to find out. */
        val FIXED =
            listOf(
                Regex("(返回|后退|回退|返?回到?上一?[页层级步]|按?返回键?|退出(当前)?(页面|界面))") to key("back"),
                Regex("(返?回到?|去)?(手机)?(桌面|主屏幕?)|按主页键") to key("home"),
                Regex("按?回车键?|确认输入") to key("enter"),
                Regex("(继续|接着)?[往向]?下[翻滑滚划拉]动?(一?[页屏点下])?") to LocalAction.swipe("up"),
                Regex("(继续|接着)?[往向]?上[翻滚]动?(一?[页屏点下])?") to LocalAction.swipe("down"),
            )

        fun key(name: String) = LocalAction.call("press_key") { text(name) }

        val REPEATED = setOf("long_press", "swipe", "press_key")
        const val NUMBERS = "一二三四五六七八九十"
        val TIMES = Regex("(\\d{1,2}|[两$NUMBERS])[次下遍页屏]")
        val ENDLESS = Regex("一直|到底|到头|最底|最下|最上|最顶|顶部|底部")
        val SCROLLING = Regex("[翻滑滚划拉]")
        val TO_THE_END = Regex("(?:一直)?[往向]?[上下]?[翻滑滚划拉]动?到(?:页面|这一?页)?的?(?:最[上下顶底前后](?:面|部|边|端)?|[顶底](?:部|端)?|尽?头)")
        val UPWARD = Regex("[上顶前]")

        private const val VERBS = "打开|开启|点|进|切|选|按|回|返回|关|输入|搜索|往|向|圈|把|看|告诉"

        /** From one thing to do to the next. A comma alone is not enough for verbs that also stand in ordinary sentences. */
        val NEXT = Regex("[，,；;。 ]*(?:然后|接着|之后再)再?[，, ]*|[，,；; ]*再(?=$VERBS)|[，,；;](?=打开|点击|进入|切换|返回|关闭|关掉|搜索)")
        val CONTENT = Regex("说|发|写|输入|告诉|回复|留言")

        /**
         * What cannot be taken back. Larger models are told to ask first and do. This one is not up to that, so the phone
         * asks, unless the request already has the word in it that stands next to the button's.
         */
        val RISKY =
            mapOf(
                "删除" to "删",
                "清空" to "清",
                "清除" to "清",
                "卸载" to "卸",
                "付款" to "付",
                "支付" to "付",
                "转账" to "转",
                "下单" to "单",
                "购买" to "买",
                "发送" to "发",
                "退出登录" to "退出",
                "恢复出厂" to "恢复",
                "重置" to "重置",
                "停用" to "停",
                "强行停止" to "停",
            )
    }
}
