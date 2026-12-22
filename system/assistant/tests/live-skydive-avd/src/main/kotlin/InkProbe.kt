package org.haipro.liveos.skyqa

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.agentos.live.skydive.ScreenDetail
import org.agentos.live.skydive.SkydiveDisplay
import org.agentos.live.skydive.SkydiveInk
import org.agentos.live.skydive.SkydivePrompts
import org.agentos.live.skydive.isSkydiveDrawing
import org.agentos.live.skydive.overlay.SkydiveInkOverlay
import org.json.JSONArray
import org.json.JSONObject

/** No goal, coordinates, model answers or sample content enter the tool contract. */
internal val drawingInstruction = SkydivePrompts.LIVE_DRAWING +
    " This is a silent annotation-only client. Use only computer.ink and annotations.clear. " +
    "Do not move the cursor, type, tap, open apps, speak, or request a panel. Use the language of the speaker."

/** The local ADB driver renews this lease only after checking the named fixture has focus. */
internal class InkPresence {
    @Volatile private var validUntil = 0L
    fun renew(target: String) {
        require(target == "org.haipro.liveos.groupqa")
        validUntil = SystemClock.elapsedRealtime() + 1800L
    }
    fun current() = SystemClock.elapsedRealtime() < validUntil
}

internal class InkProbe(
    private val context: Context,
    private val presence: InkPresence,
    private val display: SkydiveDisplay,
    private val send: (String, String) -> Unit,
) {
    @Volatile private var detail: ScreenDetail? = null
    @Volatile private var last = 0L
    @Volatile private var drawn = 0
    @Volatile private var marks = 0
    @Volatile private var finished = false
    @Volatile private var frameSeq = 0
    private var overlay: SkydiveInkOverlay? = null
    init {
        check(presence.current() && Settings.canDrawOverlays(context))
        send("INK_MAP",JSONObject().put("width",display.width).put("height",display.height)
            .put("screenWidth",display.screenWidth).put("screenHeight",display.screenHeight).toString())
    }
    fun useDetail(data: ScreenDetail) { detail = data }
    fun current() = presence.current() && Settings.canDrawOverlays(context)
    fun received() = marks > 0 && drawn == frameSeq
    fun idle() = received() && SystemClock.elapsedRealtime() - last >= 2500L
    fun orders(event: JsonObject) {
        val updates = event["updates"] as? JsonArray ?: return
        for (entry in updates) {
            val update = entry as? JsonObject ?: continue
            if ((update["op"] as? JsonPrimitive)?.content != "ready") continue
            val command = update["command"] as? JsonObject ?: continue
            val type = (command["type"] as? JsonPrimitive)?.content ?: continue
            if (type.isSkydiveDrawing()) {
                last = SystemClock.elapsedRealtime()
                // Only known drawing fields; never include arbitrary results, account data or keys.
                val raw = JsonObject(command.filterKeys { it in setOf("type","tool","text","label","title",
                    "label_text","size","color","points","at","origin","point","position","anchor","x","y") })
                send("INK_COMMAND",raw.toString())
            } else send("INK_OTHER",type.take(64))
        }
    }
    suspend fun apply(mark: SkydiveInk): String? = withContext(Dispatchers.Main.immediate) {
        if (finished || !current()) return@withContext "Test screen unavailable"
        val layer = overlay ?: SkydiveInkOverlay(
            context.createDisplayContext(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null),display
        ) { detail }.also {
            overlay = it
            it.onInkDraw = { boxes ->
                if (frameSeq != drawn) {
                    drawn = frameSeq
                    send("INK_DRAW_FRAME",JSONObject().put("through",drawn)
                        .put("labels",JSONArray(boxes.map { box ->
                            JSONArray(listOf(box.left,box.top,box.right,box.bottom))
                        })).toString())
                }
            }
        }
        val record = JSONObject()
        when(mark) {
            is SkydiveInk.Mark -> {
                record.put("points",JSONArray(mark.points.map { JSONArray(listOf(it.x,it.y)) }))
                    .put("size",mark.size.toDouble()).put("color",mark.color)
                    .put("erase",mark.erase).put("label",mark.label)
            }
            SkydiveInk.Clear -> record.put("clear",true)
        }
        if(!layer.apply(mark)) {
            send("INK_REJECTED","WINDOW_UNAVAILABLE")
            return@withContext "No application overlay"
        }
        if (mark is SkydiveInk.Mark || frameSeq > 0) frameSeq++
        if (mark is SkydiveInk.Mark) marks++
        last=SystemClock.elapsedRealtime()
        send("INK_APPLIED",record.put("seq",frameSeq).toString())
        null
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        finished = true
        overlay?.close()
        overlay = null
        send("INK_CLOSED",JSONObject().put("applied",frameSeq).put("drawn",drawn).toString())
    }
}
