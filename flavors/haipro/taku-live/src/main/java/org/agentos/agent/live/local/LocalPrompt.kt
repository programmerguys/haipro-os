package org.agentos.agent.live.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.agentos.agent.live.log.Sensitive
import org.agentos.agent.live.qwen.QwenDialog
import java.util.Base64

/**
 * How to ask a model with two billion parameters, as measured with Qwen3-VL-2B on 31 situations from real screens. With
 * rules like those of the larger models it chose the right action in 13, with examples instead in 21, and with the user's
 * words at the very end in 27. It gets nine out of ten actions into broken JSON unless the server holds it to [FORMAT].
 */
internal object LocalPrompt {
    private const val RULES =
        """你替用户操作一台安卓手机。每次只输出一个 JSON 动作：
{"action":"tap","x":0,"y":0} 点按
{"action":"long_press","x":0,"y":0} 长按
{"action":"swipe","direction":"up"} 滑动，看下面的内容用 up
{"action":"type_text","text":""} 往有光标的输入框打字
{"action":"press_key","text":"back"} 按键：back 返回，home 桌面，enter 回车，backspace 删除
{"action":"open_app","text":""} 打开应用
{"action":"circle","x":0,"y":0,"text":""} 只在屏幕上圈出来给用户看，不点
{"action":"say","text":""} 回答用户的问题，一句话
{"action":"wait"} 等画面加载
{"action":"done"} 要求已经完成
坐标是 0 到 1000。控件清单一行是屏幕上的一行：名称[状态] x,y。要点的控件在清单里就照抄它的 x,y，不在就看截图。
画面上已经是用户要的结果，就输出 done。
例子：
用户说“打开蓝牙”，清单里有“蓝牙[关闭] 900,300” → {"action":"tap","x":900,"y":300}
用户说“点第二行的收藏”，清单里有“第二行 | 收藏 640,210” → {"action":"tap","x":640,"y":210}
用户说“打开微信” → {"action":"open_app","text":"微信"}
用户说“返回” → {"action":"press_key","text":"back"}
用户说“回到桌面” → {"action":"press_key","text":"home"}
用户说“往下翻” → {"action":"swipe","direction":"up"}
用户说“往上翻” → {"action":"swipe","direction":"down"}
用户说“输入你好”，输入框有光标 → {"action":"type_text","text":"你好"}
用户说“圈出蓝牙”，清单里有“蓝牙[关闭] 900,300” → {"action":"circle","x":900,"y":300,"text":"蓝牙"}
用户问“这是什么？” → {"action":"say","text":"这是蓝牙设置页。"}
要求是“打开蓝牙”，已经做过 tap，清单里是“蓝牙[开启] 900,300” → {"action":"done"}"""

    /** The answer as a JSON schema, which the server turns into a grammar. */
    private val FORMAT =
        buildJsonObject {
            put("type", "json_schema")
            putJsonObject("json_schema") {
                put("name", "action")
                put("strict", true)
                putJsonObject("schema") {
                    putJsonArray("anyOf") {
                        for ((actions, fields) in ACTIONS) {
                            addJsonObject {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("action") { oneOf(actions) }
                                    fields.forEach { field -> putJsonObject(field.name) { field.type(this) } }
                                }
                                putJsonArray("required") {
                                    add("action")
                                    fields.forEach { add(it.name) }
                                }
                                put("additionalProperties", false)
                            }
                        }
                    }
                }
            }
        }

    private class Field(
        val name: String,
        val type: JsonObjectBuilder.() -> Unit,
    )

    private val ACTIONS: List<Pair<List<String>, List<Field>>>
        get() {
            val place =
                listOf("x", "y").map {
                    Field(it) {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", 1000)
                    }
                }
            val text =
                Field("text") {
                    put("type", "string")
                    put("maxLength", 60)
                }
            return listOf(
                listOf("tap", "long_press") to place,
                listOf("swipe") to listOf(Field("direction") { oneOf(LocalAction.directions) }),
                listOf("type_text") to listOf(text),
                listOf("press_key") to listOf(Field("text") { oneOf(listOf("back", "home", "enter", "backspace")) }),
                listOf("open_app") to listOf(text),
                listOf("circle") to place + text,
                listOf("say") to listOf(text),
                listOf("wait") to emptyList(),
                listOf("done") to emptyList(),
            )
        }

    private fun JsonObjectBuilder.oneOf(values: Collection<String>) = putJsonArray("enum") { values.forEach { add(it) } }

    /** Everything that the model reads besides the picture. The user's words come last: it follows what it read last. */
    fun question(question: QwenDialog.Question): String =
        buildString {
            question.picture.outline?.takeIf { it.rich }?.let { append("控件清单：\n${it.list()}\n\n") }
            question.earlier?.let { append("用户之前说过：“$it”\n") }
            if (question.steps.isEmpty()) {
                question.news.forEach { append(it).append('\n') }
                append("用户说：“${question.request}”\n还没有做任何操作。输出第一个动作。")
            } else {
                append("用户的要求：“${question.request}”\n已经做过：${question.steps.takeLast(STEPS).joinToString("，")}。")
                append(question.news.joinToString(""))
                append("\n要求完成了就输出 done，没完成就输出下一个动作。")
            }
        }

    fun request(question: QwenDialog.Question): JsonObject =
        buildJsonObject {
            put("model", LocalEndpoint.MODEL)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", RULES)
                }
                addJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        buildJsonArray {
                            addJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") {
                                    put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(question.picture.jpeg))
                                }
                            }
                            addJsonObject {
                                put("type", "text")
                                put("text", question(question))
                            }
                        },
                    )
                }
            }
            put("temperature", 0.0)
            put("max_tokens", 128)
            put("response_format", FORMAT)
            put("stream", true)
            putJsonObject("stream_options") { put("include_usage", true) }
        }

    /** For the log: changes with the rules and the form of the answer. */
    val version get() = Sensitive.fingerprint(RULES + FORMAT)

    /** Enough to see that it goes in circles. */
    private const val STEPS = 8
}
