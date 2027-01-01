package org.agentos.agent.live.local

/**
 * Puts right what the phone's small recogniser wrote down by ear: "看看苗表" for "看看秒表", "在观掉它" for "再关掉它". It
 * knows neither what is on the screen nor how people talk to a phone. Only words that sound the same are exchanged.
 *
 * [syllable]: how a Chinese character is read, without its tone.
 */
internal class Homophones(
    private val syllable: (Char) -> String,
) {
    private val known = HashMap<Char, String>()

    private fun sound(char: Char) =
        known.getOrPut(char) {
            // Many speakers do not tell these apart, and neither does the recogniser.
            syllable(char).replace(Regex("^([zcs])h"), "$1").removeSuffix("g")
        }

    /** [names]: what can be meant at the moment. */
    fun mend(
        text: String,
        names: Collection<String>,
    ): String {
        val words = (names + COMMANDS).filter { name -> name.length in LENGTHS && name.all(::han) }.distinct().groupBy { it.length }
        val out = StringBuilder(text)
        val settled = BooleanArray(text.length)

        fun each(
            word: String,
            fits: (Char, Char) -> Boolean,
        ) = (0..out.length - word.length).forEach { at ->
            if (word.indices.all { !settled[at + it] && fits(out[at + it], word[it]) }) {
                word.forEachIndexed { i, char ->
                    out[at + i] = char
                    settled[at + i] = true
                }
            }
        }
        // The longer, the surer. Of two that sound the same, the one that is there as it is written has been heard well.
        for (length in words.keys.sortedDescending()) {
            words.getValue(length).forEach { word -> each(word) { heard, meant -> heard == meant } }
            words.getValue(length).forEach { word -> each(word) { heard, meant -> han(heard) && sound(heard) == sound(meant) } }
        }
        return out.toString()
    }

    private fun han(char: Char) = Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN

    private companion object {
        /** One syllable alone sounds like too many others. */
        val LENGTHS = 2..10
        val COMMANDS =
            (
                "打开 开启 关掉 关闭 再关掉 再打开 再点 返回 回到 回桌面 桌面 上一页 下一页 上一步 下一步 往下滑 往上滑 往下翻 往上翻 往左滑 往右滑 " +
                    "往下 往上 往左 往右 点击 点一下 点开 点进去 搜索 输入 然后 接着 切换 切到 进入 退出 看看 看一下 找到 停下 取消 确定 " +
                    "第一个 第二个 第三个 第四个 最后一个 设置 页面"
            ).split(' ')
    }
}
