package io.github.colonelpanic8.freefall.control

import io.github.colonelpanic8.freefall.skydive.InputVisual
import io.github.colonelpanic8.freefall.skydive.ScreenCommand
import io.github.colonelpanic8.freefall.skydive.SkydiveCommands
import io.github.colonelpanic8.freefall.skydive.SkydiveDisplay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenGestureTest {
    private val first = ScreenPoint(0, 0)
    private val last = ScreenPoint(319, 639)
    private val tap = ScreenPrimitives.tap(first)
    private val swipe = ScreenPrimitives.swipe(first, last, 300)
    private val hold = ScreenPrimitives.swipe(last, last, ScreenPrimitives.LONG_PRESS_MS)
    private val home = ScreenPrimitives.global(ScreenPrimitives.GLOBAL_HOME)
    private val back = ScreenPrimitives.global(ScreenPrimitives.GLOBAL_BACK)
    private val innerA = ScreenPoint(136, 320)
    private val outerA = ScreenPoint(80, 320)
    private val innerB = ScreenPoint(184, 320)
    private val outerB = ScreenPoint(240, 320)
    private val pinch = ScreenPrimitives.pinch(innerA, outerA, innerB, outerB, 350)
    private val supported = listOf(tap, swipe, hold, pinch, home, back)
    private val commands = SkydiveCommands(SkydiveDisplay(160, 320, 320, 640), localActions = true)

    private fun parse(command: ScreenCommandRequest) = ScreenGesture.parse(command, 320, 640)

    private fun translate(body: String) = commands.parse(Json.parseToJsonElement(body).jsonObject)

    private fun ScreenCommandRequest.withParam(key: String, value: JsonElement) =
        copy(params = JsonObject(params + (key to value)))

    @Test
    fun acceptsOnlyTheGeneratedGesturesIncludingBoundaryPixels() {
        val cases = listOf(
            tap to ScreenGesture.Tap(0, 0, 50L),
            hold to ScreenGesture.Tap(319, 639, 1_000L),
            swipe to ScreenGesture.Swipe(0, 0, 319, 639, 300L),
            pinch to ScreenGesture.Pinch(innerA, outerA, innerB, outerB, 350L),
            ScreenPrimitives.swipe(last, ScreenPoint(0, 639), 350) to ScreenGesture.Swipe(319, 639, 0, 639, 350L),
            ScreenPrimitives.swipe(last, ScreenPoint(319, 0), 300) to ScreenGesture.Swipe(319, 639, 319, 0, 300L),
            home to ScreenGesture.Home,
            back to ScreenGesture.Back,
        )
        for ((command, expected) in cases) assertEquals(command.method, expected, parse(command))
    }

    @Test
    fun scrollAndBothDragFormsKeepPhysicalPixelsAndTheirOwnDurations() {
        fun gesture(body: String) = parse((translate(body) as ScreenCommand.Input).command)
        assertEquals(
            ScreenGesture.Swipe(160, 440, 160, 200, 300L),
            gesture("""{"type":"computer.scroll","dy":-120}"""),
        )
        assertEquals(
            ScreenGesture.Swipe(120, 320, 200, 320, 300L),
            gesture("""{"type":"computer.scroll","dx":40}"""),
        )
        assertEquals(
            ScreenGesture.Swipe(24, 46, 230, 380, 350L),
            gesture("""{"type":"computer.drag","from":{"x":12,"y":23},"to":{"x":115,"y":190}}"""),
        )
        assertEquals(ScreenCommand.Move, translate("""{"type":"computer.hold","button":"left"}"""))
        assertEquals(ScreenCommand.Move, translate("""{"type":"computer.move","x":10,"y":20}"""))
        assertEquals(
            ScreenGesture.Swipe(230, 380, 20, 40, 350L),
            gesture("""{"type":"computer.release","button":"left"}"""),
        )
        assertEquals(ScreenGesture.Tap(20, 40, 1_000L), gesture("""{"type":"computer.click","button":"right"}"""))
    }

    @Test
    fun zoomInAndOutMatchTheTranslatedTwoFingerPathsAtAllThreeSpeeds() {
        for ((size, ms) in listOf("small" to 300L, "medium" to 350L, "large" to 400L)) {
            for (direction in listOf("in", "out")) {
                for (center in listOf("80,160", "0,160", "80,0", "159,319")) {
                    val request = "@ff zoom $direction $center $size"
                    val input = translate("""{"type":"computer.text","text":"$request"}""") as ScreenCommand.Input
                    val visual = input.visual as InputVisual.Pinch
                    assertEquals(
                        request,
                        ScreenGesture.Pinch(visual.startA, visual.endA, visual.startB, visual.endB, ms),
                        parse(input.command),
                    )
                }
            }
        }
    }

    @Test
    fun rejectsCoincidentStationaryCrossedRotatingAndPanningPointers() {
        val center = ScreenPoint(160, 320)
        val rejected = listOf(
            ScreenPrimitives.pinch(center, outerA, center, outerB, 350),
            ScreenPrimitives.pinch(outerA, center, outerB, center, 350),
            ScreenPrimitives.pinch(innerA, innerA, innerB, innerB, 350),
            ScreenPrimitives.pinch(innerA, innerA, innerB, outerB, 350),
            ScreenPrimitives.pinch(innerA, outerB, innerB, outerA, 350),
            ScreenPrimitives.pinch(innerA, ScreenPoint(80, 280), innerB, ScreenPoint(240, 360), 350),
            ScreenPrimitives.pinch(innerA, ScreenPoint(106, 320), innerB, ScreenPoint(154, 320), 350),
            ScreenPrimitives.pinch(innerA, outerA, innerB, ScreenPoint(244, 320), 350),
        )
        for (request in rejected) assertNull(parse(request))
    }

    @Test
    fun rejectsUnknownActionsAndNonGestureMethods() {
        for (id in listOf(-1, 0, 3, 4, 66, Int.MAX_VALUE)) {
            assertNull("global $id", parse(ScreenPrimitives.global(id)))
        }
        for (method in listOf("", "Tap", "tap ", "long_press", "Pinch", "pinch ", "keyboard/input", "keyboard/key", "keyboard/edit", "home", "back")) {
            for (command in supported) assertNull(method, parse(command.copy(method = method)))
        }
    }

    @Test
    fun rejectsMissingUnexpectedAndRenamedFields() {
        for (command in supported) {
            assertNull(parse(command.withParam("extra", JsonPrimitive(1))))
            for (key in command.params.keys) {
                val missing = command.copy(params = JsonObject(command.params - key))
                assertNull(key, parse(missing))
                assertNull(key, parse(missing.withParam("unknown", command.params.getValue(key))))
            }
        }
    }

    @Test
    fun rejectsCoercionsNullContainersAndOverflowForEveryField() {
        for (command in supported) {
            for ((key, field) in command.params) {
                val digits = field.toString()
                val invalid = listOf(
                    JsonPrimitive(digits),
                    Json.parseToJsonElement("${digits}.0"),
                    Json.parseToJsonElement("${digits}e0"),
                    JsonPrimitive(false),
                    JsonNull,
                    JsonArray(listOf(field)),
                    JsonObject(mapOf("value" to field)),
                    JsonPrimitive(2_147_483_648L),
                    JsonPrimitive(4_294_967_296L + digits.toLong()),
                )
                for (value in invalid) assertNull(key, parse(command.withParam(key, value)))
            }
        }
        assertNull(parse(tap.withParam("x", Json.parseToJsonElement("-0"))))
    }

    @Test
    fun rejectsInvalidDimensionsAndOutOfBoundsCoordinatesWithoutClamping() {
        for (command in supported) {
            for (limit in listOf(0, -1, Int.MIN_VALUE)) {
                assertNull(ScreenGesture.parse(command, limit, 640))
                assertNull(ScreenGesture.parse(command, 320, limit))
            }
        }
        for (command in listOf(tap, swipe, pinch)) {
            for (key in command.params.keys - "duration") {
                val limit = if (key.endsWith("x", ignoreCase = true)) 320 else 640
                for (value in listOf(Int.MIN_VALUE, -1, limit, Int.MAX_VALUE)) {
                    assertNull("$key=$value", parse(command.withParam(key, JsonPrimitive(value))))
                }
            }
        }
    }

    @Test
    fun rejectsForgedOrInconsistentDurations() {
        for (command in supported) {
            for (ms in listOf(Long.MIN_VALUE, -1L, 0L, 50L, 300L, 350L, 400L, 1_000L, Long.MAX_VALUE)) {
                if (ms != command.gestureMs) assertNull(parse(command.copy(gestureMs = ms)))
            }
        }
        for (duration in listOf(-1, 0, 1, 50, 299, 301, 349, 351, 999, 1_000, 1_001, Int.MAX_VALUE)) {
            assertNull(parse(ScreenPrimitives.swipe(first, last, duration)))
        }
        for (duration in listOf(0, 50, 300, 350, 999, 1_001)) {
            assertNull(parse(ScreenPrimitives.swipe(first, first, duration)))
        }
        assertNull(parse(swipe.withParam("duration", JsonPrimitive(350))))
        assertNull(parse(pinch.withParam("duration", JsonPrimitive(300))))
        for (ms in listOf(-1, 0, 50, 299, 301, 349, 351, 399, 401, 1_000, Int.MAX_VALUE)) {
            assertNull(parse(ScreenPrimitives.pinch(innerA, outerA, innerB, outerB, ms)))
        }
    }

    @Test
    fun acceptsOnlyTheKeysTheTranslatorCanProduce() {
        val ctrl = ScreenPrimitives.META_CTRL
        val shift = ScreenPrimitives.META_SHIFT
        assertEquals(ScreenGesture.Key(66), parse(ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER)))
        assertEquals(ScreenGesture.Key(34, ctrl), parse(ScreenPrimitives.key(34, ctrl)))
        assertEquals(ScreenGesture.Key(21, shift or ctrl), parse(ScreenPrimitives.key(ScreenPrimitives.KEYCODE_LEFT, shift or ctrl)))
        // Back, Home, power, volume, camera, media, a bare letter, and letters with another modifier.
        for (code in listOf(0, 3, 4, 5, 6, 24, 25, 26, 27, 29, 79, 82, 84, 85, 187, 223, 224, 276)) {
            assertNull("key $code", parse(ScreenPrimitives.key(code)))
        }
        for (code in listOf(3, 4, 26, 187, 223)) assertNull("ctrl $code", parse(ScreenPrimitives.key(code, ctrl)))
        assertNull(parse(ScreenPrimitives.key(34, shift)))
        for (meta in listOf(2, 0x10000, ctrl or 2, Int.MAX_VALUE)) {
            assertNull("meta $meta", parse(ScreenPrimitives.key(ScreenPrimitives.KEYCODE_ENTER, meta)))
        }
        assertNull(parse(ScreenPrimitives.key(66).withParam("meta", JsonPrimitive(0))))
        assertNull(parse(ScreenPrimitives.key(66).withParam("extra", JsonPrimitive(1))))
        assertNull(parse(ScreenPrimitives.key(66).copy(gestureMs = 1)))
    }

    @Test
    fun acceptsOnlyWellFormedTextAndKnownEdits() {
        val text = "你好 😀\n@ff zoom in"
        assertEquals(ScreenGesture.Type(text), parse(ScreenPrimitives.inputCommand(text, false)))
        val typed = ScreenPrimitives.inputCommand("a", false)
        assertNull(parse(ScreenPrimitives.inputCommand("a", true)))
        assertNull(parse(ScreenPrimitives.inputCommand("", false)))
        assertNull(parse(ScreenPrimitives.inputCommand("a".repeat(ScreenPrimitives.MAX_TEXT + 1), false)))
        for (bad in listOf(JsonPrimitive("%%%"), JsonPrimitive("/w=="), JsonPrimitive(1), JsonNull)) {
            assertNull(bad.toString(), parse(typed.withParam("base64_text", bad)))
        }
        assertNull(parse(typed.withParam("extra", JsonPrimitive(1))))
        assertNull(parse(typed.copy(gestureMs = 1)))
        for (action in TextEdit.entries) assertEquals(ScreenGesture.Edit(action), parse(ScreenPrimitives.edit(action)))
        for (bad in listOf(JsonPrimitive("copy"), JsonPrimitive("DELETE"), JsonPrimitive(0), JsonNull)) {
            assertNull(bad.toString(), parse(ScreenPrimitives.edit(TextEdit.COPY).withParam("action", bad)))
        }
    }

    @Test
    fun acceptsDoubleAndTripleTapsOnly() {
        for (count in 2..3) assertEquals(ScreenGesture.Tap(0, 0, 50L, count), parse(ScreenPrimitives.tap(first, count)))
        for (count in listOf(0, 1, 4, 50)) assertNull("$count", parse(tap.withParam("count", JsonPrimitive(count))))
        assertNull(parse(hold.withParam("count", JsonPrimitive(2))))
    }
}
