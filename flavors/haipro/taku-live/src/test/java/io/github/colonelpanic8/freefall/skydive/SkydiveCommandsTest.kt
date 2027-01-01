package io.github.colonelpanic8.freefall.skydive

import io.github.colonelpanic8.freefall.control.ScreenGesture
import io.github.colonelpanic8.freefall.control.ScreenPoint
import io.github.colonelpanic8.freefall.control.ScreenPrimitives
import io.github.colonelpanic8.freefall.control.TextEdit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class SkydiveCommandsTest {
    private val commands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920))

    private fun parse(body: String) = commands.parse(Json.parseToJsonElement(body).jsonObject)

    private fun input(body: String) = (parse(body) as ScreenCommand.Input).command

    @Test
    fun `drag and long press scale image pixels to the phone screen`() {
        parse("""{"type":"computer.move","x":{"absolute":160},"y":{"absolute":576}}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(270, 960), ScreenPoint(270, 960), ScreenPrimitives.LONG_PRESS_MS),
            input("""{"type":"computer.click","button":"right"}"""),
        )
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(270, 960), ScreenPoint(810, 480), 350),
            input("""{"type":"computer.drag","to":{"x":{"relative":320},"y":{"absolute":288}}}"""),
        )
        assertEquals(ScreenPrimitives.tap(ScreenPoint(810, 480)), input("""{"type":"computer.click"}"""))
    }

    @Test
    fun `a drag sent as mouse down and move becomes one Android swipe on release`() {
        parse("""{"type":"computer.move","x":320,"y":990}""")
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.drag"}"""))
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.move","y":210}"""))
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1650), ScreenPoint(540, 350), 350),
            input("""{"type":"computer.release","button":"left"}"""),
        )
        parse("""{"type":"computer.move","y":990}""")
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.hold","button":"left"}"""))
        parse("""{"type":"computer.move","y":210}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1650), ScreenPoint(540, 350), 350),
            input("""{"type":"computer.release","button":"left"}"""),
        )
        parse("""{"type":"computer.drag"}""")
        commands.discardDrag()
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release"}"""))
    }

    @Test
    fun `a negative wheel delta moves down the page with an upward swipe`() {
        parse("""{"type":"computer.move","x":320,"y":1100}""")
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1728), ScreenPoint(540, 1248), 300),
            input("""{"type":"computer.scroll","dy":-288,"dx":0}"""),
        )
        assertEquals(
            ScreenPrimitives.swipe(ScreenPoint(540, 1248), ScreenPoint(540, 1728), 300),
            input("""{"type":"computer.scroll","dy":288,"dx":0}"""),
        )
        assertEquals(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_BACK), input("""{"type":"computer.press","key":"escape"}"""))
        assertEquals(ScreenPrimitives.global(ScreenPrimitives.GLOBAL_HOME), input("""{"type":"computer.hotkey","name":"show_desktop"}"""))
        assertEquals(ScreenPrimitives.inputCommand(" + %", false), input("""{"type":"computer.text","text":" + %"}"""))
    }

    private fun refused(body: String) = (runCatching { parse(body) }.exceptionOrNull() as? SkydiveRejected)?.reason

    @Test
    fun `a held modifier never turns a chord into a bare key`() {
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.hold","key":"cmd"}"""))
        assertEquals(listOf("cmd"), commands.heldModifiers)
        assertEquals(ScreenPrimitives.edit(TextEdit.SELECT_ALL), input("""{"type":"computer.press","key":"a"}"""))
        assertEquals(ScreenPrimitives.edit(TextEdit.SELECT_ALL), input("""{"type":"computer.text","text":"a"}"""))
        // A forgotten modifier must not block typing.
        assertEquals(ScreenPrimitives.inputCommand("hello", false), input("""{"type":"computer.text","text":"hello"}"""))
        for (chord in listOf(
            """{"type":"computer.click","x":100,"y":100}""",
            """{"type":"computer.scroll","dy":-100}""",
        )) {
            assertEquals(chord, "a modifier key is held", refused(chord))
        }
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release","key":"cmd"}"""))
        assertEquals(ScreenPrimitives.inputCommand("a", false), input("""{"type":"computer.press","key":"a"}"""))
        parse("""{"type":"computer.hold","key":"shift"}""")
        assertEquals(ScreenPrimitives.inputCommand("a", false), input("""{"type":"computer.text","text":"a"}"""))
        assertEquals(ScreenCommand.Move, parse("""{"type":"computer.release"}"""))
        assertEquals(emptyList<String>(), commands.heldModifiers)
        assertEquals("only modifier keys can be held", refused("""{"type":"computer.hold","key":"w"}"""))
    }

    @Test
    fun `Mac shortcuts become the editing commands of an Android text field`() {
        for ((keys, action) in listOf(
            listOf("cmd", "a") to TextEdit.SELECT_ALL,
            listOf("cmd", "c") to TextEdit.COPY,
            listOf("command", "X") to TextEdit.CUT,
            listOf("cmd", "v") to TextEdit.PASTE,
            listOf("cmd", "z") to TextEdit.UNDO,
            listOf("cmd", "shift", "z") to TextEdit.REDO,
            listOf("cmd", "y") to TextEdit.REDO,
        )) {
            val json = keys.joinToString { "\"$it\"" }
            assertEquals(json, ScreenPrimitives.edit(action), input("""{"type":"computer.hotkey","keys":[$json]}"""))
            val modifiers = keys.dropLast(1).joinToString { "\"$it\"" }
            assertEquals(json, ScreenPrimitives.edit(action), input("""{"type":"computer.press","key":"${keys.last()}","modifiers":[$modifiers]}"""))
        }
        assertEquals(ScreenPrimitives.edit(TextEdit.PASTE), input("""{"type":"computer.hotkey","name":"cmd+v"}"""))
        assertEquals(ScreenPrimitives.edit(TextEdit.COPY), input("""{"type":"computer.hotkey","name":"copy"}"""))
    }

    @Test
    fun `editor keys keep their meaning and Mac cursor moves are translated`() {
        val ctrl = ScreenPrimitives.META_CTRL
        val shift = ScreenPrimitives.META_SHIFT
        for ((body, expected) in listOf(
            """"key":"return"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER),
            """"key":"delete"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_BACKSPACE),
            """"key":"Tab"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_TAB),
            """"key":"ArrowLeft"""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_LEFT),
            """"key":"enter","modifiers":["shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER, shift),
            """"key":"left","modifiers":["shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_LEFT, shift),
            """"key":"left","modifiers":["cmd"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_HOME),
            """"key":"right","modifiers":["cmd","shift"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_END, shift),
            """"key":"down","modifiers":["cmd"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_MOVE_END, ctrl),
            """"key":"backspace","modifiers":["option"]""" to ScreenPrimitives.key(ScreenPrimitives.KEYCODE_BACKSPACE, ctrl),
            """"key":"f","modifiers":["cmd"]""" to ScreenPrimitives.key(34, ctrl),
            """"key":"c","modifiers":["ctrl"]""" to ScreenPrimitives.key(31, ctrl),
            """"key":"d","modifiers":["control"]""" to ScreenPrimitives.key(32, ctrl),
            """"key":"space"""" to ScreenPrimitives.inputCommand(" ", false),
            """"key":"a","modifiers":["shift"]""" to ScreenPrimitives.inputCommand("A", false),
            """"character":"你"""" to ScreenPrimitives.inputCommand("你", false),
        )) {
            val command = input("""{"type":"computer.press",$body}""")
            assertEquals(body, expected, command)
            // Whatever the translator emits has to pass the service's own check.
            assertTrue(body, ScreenGesture.parse(command, 1080, 1920) is ScreenGesture.Keyboard)
        }
        for (body in listOf(
            """"key":"tab","modifiers":["cmd"]""",
            """"key":"c","modifiers":["option"]""",
            """"key":"f5","modifiers":["cmd"]""",
        )) {
            assertEquals(body, "this key combination does nothing on a phone", refused("""{"type":"computer.press",$body}"""))
        }
        assertEquals("unknown modifier key", refused("""{"type":"computer.press","key":"a","modifiers":["hyper"]}"""))
    }

    @Test
    fun `repeated taps travel as one gesture`() {
        val double = parse("""{"type":"computer.click","x":320,"y":576,"count":2}""") as ScreenCommand.Input
        assertEquals(ScreenPrimitives.tap(ScreenPoint(540, 960), 2), double.command)
        assertEquals(ScreenGesture.Tap(540, 960, ScreenPrimitives.TAP_MS, 2), ScreenGesture.parse(double.command, 1080, 1920))
        for (bad in listOf(0, 4)) assertTrue(runCatching { parse("""{"type":"computer.click","count":$bad}""") }.isFailure)
        assertTrue(runCatching { parse("""{"type":"computer.click","button":"right","count":2}""") }.isFailure)
    }

    @Test
    fun `oversized text is refused with a reason instead of being cut`() {
        val limit = ScreenPrimitives.MAX_TEXT
        assertTrue(ScreenGesture.parse(input("""{"type":"computer.text","text":"${"字".repeat(limit)}"}"""), 1080, 1920) is ScreenGesture.Type)
        assertEquals("text is limited to $limit characters at a time", refused("""{"type":"computer.text","text":"${"a".repeat(limit + 1)}"}"""))
    }

    @Test
    fun `ink accepts mixed point encodings and anchors relative coordinates`() {
        val stroke =
            parse("""{"type":"computer.ink","tool":"pen2","points":["120,240",["+40","+80"],{"x":{"relative":20},"y":320}]}""")
                as ScreenCommand.Draw
        val mark = stroke.ink as SkydiveInk.Mark
        assertEquals(listOf(InkPoint(120f, 240f), InkPoint(160f, 320f), InkPoint(180f, 320f)), mark.points)
        assertEquals(SkydiveInk.Clear, (parse("""{"type":"annotations.clear"}""") as ScreenCommand.Draw).ink)
        val refused = runCatching { parse("""{"type":"computer.ink","tool":"pen2","points":["+40,+80"]}""") }.exceptionOrNull()
        assertEquals("a relative point with nothing drawn before it", (refused as SkydiveRejected).reason)
    }

    @Test
    fun `a reply is drawn from any anchor the service gives it`() {
        fun mark(body: String) = (parse(body) as ScreenCommand.Draw).ink as SkydiveInk.Mark
        mark("""{"type":"computer.ink","tool":"pen","points":["100,200","300,200"]}""")
        assertEquals(
            listOf(InkPoint(300f, 240f)),
            mark("""{"type":"computer.ink","tool":"text1","text":"Here","points":["+0,+40"]}""").points,
        )
        assertEquals(
            SkydiveInk.Mark(listOf(InkPoint(40f, 90f)), 26f, "primary", "Tap the gear"),
            mark("""{"type":"computer.ink","tool":"text1","text":"Tap the gear","points":[40,90]}"""),
        )
        assertEquals(listOf(InkPoint(12f, 34f)), mark("""{"type":"computer.ink","tool":"text","text":"Hi","x":12,"y":34}""").points)
        assertEquals("Here", mark("""{"type":"computer.ink","text":"Here","size":"medium","points":["30,90"]}""").label)
        assertEquals("Wi-Fi", mark("""{"type":"computer.ink","tool":"callout","label":"Wi-Fi","at":{"x":5,"y":6}}""").label)
        val stroke = mark("""{"type":"computer.ink","tool":"highlighter","size":90000,"points":[[-900,5000],[20,30]]}""")
        assertEquals(null, stroke.label)
        assertEquals(2304f, stroke.size)
        for ((body, reason) in listOf(
            """{"type":"computer.ink","tool":"text1","points":["1,2"]}""" to "a label without text",
            """{"type":"computer.ink","tool":"pen"}""" to "ink without points",
            """{"type":"computer.ink","tool":"pen","points":["1;2"]}""" to "a point that is not an x,y pair",
        )) {
            assertEquals(reason, (runCatching { parse(body) }.exceptionOrNull() as SkydiveRejected).reason)
        }
    }

    @Test
    fun `unplaced replies stay on screen and annotation text never becomes typing`() {
        for (body in listOf(
            """{"type":"computer.ink","tool":"text1","text":"Here","points":[]}""",
            """{"type":"computer.ink","tool":"text1","text":"Here","points":["+30,+20"]}""",
            """{"type":"computer.label","title":"Here"}""",
            """{"type":"drawing.text","text":"Here","at":"invalid"}""",
            """{"type":"annotations.text","label_text":"Here","anchor":["20","30"]}""",
        )) {
            val decoder = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920))
            val reply = (decoder.parse(Json.parseToJsonElement(body).jsonObject) as ScreenCommand.Draw).ink as SkydiveInk.Mark
            assertEquals("Here", reply.label)
            val point = reply.points.single()
            assertTrue(point.x in 0f..640f && point.y in 0f..1152f)
        }
        assertEquals(ScreenPrimitives.inputCommand("Here", false), input("""{"type":"computer.text","text":"Here"}"""))
    }

    @Test
    fun `only hangup ends the session and malformed or off screen input is refused`() {
        assertEquals(ScreenCommand.Finished, parse("""{"type":"computer.stop"}"""))
        assertEquals(ScreenCommand.Hangup, parse("""{"type":"computer.hangup"}"""))
        for (json in listOf(
            """{"type":"computer.click","x":320,"y":1152}""",
            """{"type":"computer.click","x":641,"y":42}""",
            """{"type":"computer.click","x":2}""",
            """{"type":"computer.click","button":false}""",
            """{"type":"computer.press","key":"a","modifiers":"ctrl"}""",
            """{"type":"computer.press","key":"f5"}""",
            """{"type":"computer.move","x":{"relative":15,"absolute":33}}""",
        )) {
            assertTrue(json, runCatching { parse(json) }.isFailure)
        }
    }

    @Test
    fun `local @ff zoom commands become symmetric pinch gestures inside safe bounds`() {
        val pinchCommands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)

        fun parsePinch(body: String) = pinchCommands.parse(Json.parseToJsonElement(body).jsonObject) as ScreenCommand.Input

        val zoomIn = parsePinch("""{"type":"computer.text","text":"@ff zoom in"}""")
        assertEquals("pinch", zoomIn.command.method)
        assertEquals("pinch", zoomIn.kind)
        val inVisual = zoomIn.visual as InputVisual.Pinch
        assertTrue(inVisual.zoomIn)
        val inStartSpan = hypot((inVisual.startB.x - inVisual.startA.x).toDouble(), (inVisual.startB.y - inVisual.startA.y).toDouble())
        val inEndSpan = hypot((inVisual.endB.x - inVisual.endA.x).toDouble(), (inVisual.endB.y - inVisual.endA.y).toDouble())
        assertTrue("zoom in should spread fingers apart", inEndSpan > inStartSpan * 1.9)
        // 27 mm at the 422 dpi of a Pixel 9, whose screen is as wide as this one.
        assertTrue("fingers start at $inStartSpan px", inStartSpan > 449)
        assertEquals(540, (inVisual.startA.x + inVisual.startB.x) / 2)
        assertEquals(960, (inVisual.startA.y + inVisual.startB.y) / 2)

        val zoomOut = parsePinch("""{"type":"computer.text","text":"@ff zoom out 160,288 large"}""")
        val outVisual = zoomOut.visual as InputVisual.Pinch
        assertFalse(outVisual.zoomIn)
        assertEquals(160, pinchCommands.x)
        assertEquals(288, pinchCommands.y)
        val outStartSpan = hypot((outVisual.startB.x - outVisual.startA.x).toDouble(), (outVisual.startB.y - outVisual.startA.y).toDouble())
        val outEndSpan = hypot((outVisual.endB.x - outVisual.endA.x).toDouble(), (outVisual.endB.y - outVisual.endA.y).toDouble())
        assertTrue("zoom out should bring fingers together", outStartSpan > outEndSpan * 2.4)
        assertEquals(
            400,
            zoomOut.command.params
                .getValue("duration")
                .jsonPrimitive.int,
        )
        for (point in listOf(outVisual.startA, outVisual.endA, outVisual.startB, outVisual.endB)) {
            assertTrue("x=${point.x} stays inside safe margin", point.x in 65..1015)
            assertTrue("y=${point.y} stays inside safe margin", point.y in 115..1805)
        }

        val edgeZoom = parsePinch("""{"type":"computer.text","text":"@ff zoom in 40 576 small"}""")
        val edgeVisual = edgeZoom.visual as InputVisual.Pinch
        assertEquals(
            300,
            edgeZoom.command.params
                .getValue("duration")
                .jsonPrimitive.int,
        )
        for (point in listOf(edgeVisual.startA, edgeVisual.endA, edgeVisual.startB, edgeVisual.endB)) {
            assertTrue("x=${point.x} stays inside safe margin", point.x in 65..1015)
            assertTrue("y=${point.y} stays inside safe margin", point.y in 115..1805)
        }
    }

    @Test
    fun `malformed @ff requests fail locally without typing while normal text still types`() {
        val pinchCommands = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)
        for (bad in listOf(
            "@ff",
            "@ff unknown",
            "@ff zoom",
            "@ff zoom in 100",
            "@ff zoom in 999,500",
            "@ff zoom in 100,200 extra",
            "@ff zoom in small large",
        )) {
            val json = Json.parseToJsonElement("""{"type":"computer.text","text":"$bad"}""").jsonObject
            assertTrue(bad, runCatching { pinchCommands.parse(json) }.exceptionOrNull() is SkydiveRejected)
        }
        val handle = Json.parseToJsonElement("""{"type":"computer.text","text":"@ffuser"}""").jsonObject
        assertFalse(pinchCommands.needsFrame(handle))
        assertEquals(ScreenPrimitives.inputCommand("@ffuser", false), (pinchCommands.parse(handle) as ScreenCommand.Input).command)

        // Without local actions @ff is ordinary text.
        val literal = Json.parseToJsonElement("""{"type":"computer.text","text":"@ff zoom in"}""").jsonObject
        assertFalse(commands.needsFrame(literal))
        assertEquals(ScreenPrimitives.inputCommand("@ff zoom in", false), (commands.parse(literal) as ScreenCommand.Input).command)
    }

    @Test
    fun `local requests keep the user's wording and say what is missing`() {
        val local = SkydiveCommands(SkydiveDisplay(640, 1152, 1080, 1920), localActions = true)

        fun json(text: String) = JsonObject(mapOf("type" to JsonPrimitive("computer.text"), "text" to JsonPrimitive(text)))

        fun refusal(text: String) = (runCatching { local.parse(json(text)) }.exceptionOrNull() as? SkydiveRejected)?.reason

        assertEquals(ScreenCommand.Open("小红书"), local.parse(json("@ff open 小红书")))
        assertEquals(ScreenCommand.Say("已经打开 YouTube 了。"), local.parse(json(" @FF Say  已经打开 YouTube 了。 ")))
        val prompt = "查一下 Pixel 9 的价格，\n按 USD 列出来"
        assertEquals(ScreenCommand.Task(prompt), local.parse(json("@ff task $prompt")))
        assertEquals(ScreenCommand.Scene("锁住镜头，左手调光"), local.parse(json("@ff scene 锁住镜头，左手调光")))
        assertEquals("@ff scene needs a single instruction", refusal("@ff scene"))
        assertEquals("@ff scene needs a single instruction", refusal("@ff scene X\n@ff open Other"))
        assertEquals("@ff scene is limited to 240 characters", refusal("@ff scene " + "X".repeat(241)))
        assertEquals(ScreenCommand.Look(ScreenPoint(100, 200)), local.parse(json("@ff look 100,200")))
        assertEquals(ScreenCommand.Look(ScreenPoint(100, 200)), local.parse(json("@ff look")))
        assertEquals(
            ScreenCommand.Look(ScreenPoint(7, 8)),
            local.parse(Json.parseToJsonElement("""{"type":"computer.inspect","x":7,"y":8}""").jsonObject),
        )

        assertEquals("@ff open needs an app name", refusal("@ff open"))
        assertEquals("@ff say needs the words to speak", refusal("@ff say "))
        assertEquals("@ff task needs a prompt", refusal("@ff task"))
        assertEquals("@ff say is limited to 1000 characters", refusal("@ff say ${"a".repeat(1_001)}"))
        assertEquals("off-screen @ff look point", refusal("@ff look 640,10"))
        assertEquals("@ff look needs one x,y point", refusal("@ff look 1,2,3"))
        assertEquals("unknown @ff command", refusal("@ff opens Maps"))

        assertTrue(local.isSpeech(json("@ff say hi")))
        assertFalse(local.isSpeech(json("say hi")))
        assertTrue(local.needsFrame(json("@ff zoom in")))
        for (text in listOf("@ff say hi", "@ff open Maps", "@ff task x", "@ff look 1,2", "hello")) assertFalse(text, local.needsFrame(json(text)))
    }
}
