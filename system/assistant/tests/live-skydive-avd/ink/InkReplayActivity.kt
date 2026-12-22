package org.haipro.liveos.skyqa

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowInsetsController
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.agentos.live.skydive.ScreenDetail
import org.agentos.live.skydive.ScreenFrame
import org.agentos.live.skydive.SkydiveInkDecoder
import org.json.JSONArray
import org.json.JSONObject

/** No network or login capability. Only replay the three built-in, immutable traces. */
class InkReplayActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lease = InkPresence()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.HARDWARE != "ranchu" || !Settings.canDrawOverlays(this) ||
            Settings.Secure.getInt(contentResolver, "taku_onboarding_test_mode", 0) != 1) {
            finish()
            return
        }
        val start = File(filesDir, "show")
        val stop = File(filesDir, "hide")
        val ready = File(filesDir, "armed")
        val trace = File(filesDir, "replay.jsonl")
        for(f in listOf(start,stop,ready,trace))f.delete()
        // Stay resumed. Android may destroy an excluded task as soon as it
        // goes to the back. This transparent, non-focusable host leaves the
        // group conversation exposed and owns no interaction target.
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND or
            android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        window.decorView.post {
            val bright=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.decorView.windowInsetsController?.setSystemBarsAppearance(bright, bright)
            scope.launch {
                try {
                    withTimeout(16_000L) {
                        ready.writeText("ready")
                        while(!start.exists())delay(30)
                        val scene = start.readText()
                        require(scene in setOf("ink-01","ink-02","ink-03"))
                        val bmp = assets.open("$scene.png").use { BitmapFactory.decodeStream(it) }
                        val d = ScreenFrame.scaled(bmp)
                        d.use { sample ->
                            val iw=sample.bitmap.width
                            val ih=sample.bitmap.height
                            val pixels=IntArray(iw*ih)
                            sample.bitmap.getPixels(pixels,0,iw,0,0,iw,ih)
                            val y=ByteBuffer.allocate(iw*ih)
                            for(px in pixels) {
                                val luma=66*((px shr 16) and 255)+129*((px shr 8) and 255)+25*(px and 255)
                                y.put((((luma+128) shr 8)+16).toByte())
                            }
                            y.rewind()
                            val cmds=assets.open("$scene.json").bufferedReader().use { JSONArray(it.readText()) }
                            val decoder=SkydiveInkDecoder(sample.display)
                            lease.renew("org.haipro.liveos.groupqa")
                            val renderer=InkProbe(applicationContext,lease,sample.display) { kind,value ->
                                trace.appendText(JSONObject().put("type",kind).put("ns",SystemClock.elapsedRealtimeNanos())
                                    .put("value",value).toString()+"\n")
                            }
                            try {
                                renderer.useDetail(ScreenDetail(sample.display,y,iw))
                                for(i in 0 until cmds.length()) {
                                    if (stop.exists()) break
                                    lease.renew("org.haipro.liveos.groupqa")
                                    val raw=cmds.getJSONObject(i)
                                    val ink=if(raw.getString("type")=="computer.annotations.clear") decoder.clear()
                                        else decoder.decode(Json.parseToJsonElement(raw.toString()).jsonObject)
                                    check(renderer.apply(ink)==null)
                                    delay(110)
                                }
                                while(!stop.exists())delay(40)
                            } finally { renderer.close() }
                        }
                    }
                } catch(e:Exception) {
                    trace.appendText(JSONObject().put("type","REPLAY_ERROR").put("kind",e.javaClass.simpleName)
                        .put("why",e.message.orEmpty().take(160)).put("at",e.stackTrace.take(8).joinToString()).toString()+"\n")
                } finally {
                    ready.delete()
                    finishAndRemoveTask()
                }
            }
        }
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
