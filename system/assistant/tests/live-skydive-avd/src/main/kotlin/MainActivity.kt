package org.haipro.liveos.skyqa

import android.app.Activity
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.io.DataInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.agentos.live.auth.*
import org.agentos.live.skydive.*
import org.json.JSONObject

/** Debug companion for one named QA emulator. Only adbd may connect. No TCP listener on Android. */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()
    private val inkPresence = InkPresence()
    private var listener: LocalServerSocket? = null
    private lateinit var store: ChatGptAccountStore
    @Volatile private var voice: VoiceSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val name = intent.getStringExtra("channel").orEmpty()
        if (Build.HARDWARE != "ranchu" || Settings.Secure.getInt(contentResolver, "taku_onboarding_test_mode", 0) != 1 ||
            !name.matches(Regex("skyqa[0-9a-f]{32}"))) {
            finish()
            return
        }
        store = ChatGptAccountStore(applicationContext)
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            text = "LiveOS  ·  Skydive\n\n模拟器语音测试\n麦克风已关闭"
        })
        val server = LocalServerSocket(name)
        listener = server
        startForegroundService(Intent(this, SessionService::class.java))
        scope.launch {
            while (isActive) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                launch { runCatching { client.use { if (it.peerCredentials.uid in setOf(0, 2000)) handle(it) } } }
            }
        }
    }

    override fun onDestroy() {
        voice?.stop()
        scope.cancel()
        listener?.close()
        if (listener != null) stopService(Intent(this, SessionService::class.java))
        super.onDestroy()
    }

    private fun event(type: String, text: String = "") = JSONObject().apply {
        put("ns", SystemClock.elapsedRealtimeNanos())
        put("ms", System.currentTimeMillis())
        put("type", type)
        put("text", text)
    }
    private suspend fun handle(client: LocalSocket) {
        client.soTimeout = 8000
        val input = DataInputStream(client.inputStream)
        fun bytes(n: Int, limit: Int) = ByteArray(n.also { require(it in 1..limit) }).also { input.readFully(it) }
        fun send(e: JSONObject) {
            client.outputStream.write((e.toString() + "\n").toByteArray())
            client.outputStream.flush()
        }
        try {
            val request = JSONObject(String(bytes(input.readInt(), 16384), Charsets.UTF_8))
            when (val op = request.getString("op")) {
                "inkFocus" -> {
                    check(Settings.canDrawOverlays(this))
                    inkPresence.renew(request.getString("target"))
                    send(event("INK_FOCUS"))
                }
                "status" -> send(event("STATUS").put("signed", store.signedIn).put("personal", personal()))
                "matches" -> send(event("ACCOUNT").put("matches", personal() && store.account.value?.email
                    ?.equals(request.getString("identity"), ignoreCase = true) == true))
                "hide" -> { withContext(Dispatchers.Main) { moveTaskToBack(true) }; send(event("HIDDEN")) }
                "stop" -> { voice?.stop(); send(event("STOPPED")) }
                "finish" -> { check(!busy.get()); send(event("CLOSED")); runOnUiThread { finishAndRemoveTask() } }
                "login", "prepare", "parse" -> {
                    check(busy.compareAndSet(false, true))
                    try {
                        when (op) {
                            "login" -> {
                                check(!store.signedIn)
                                val login = ChatGptLogin()
                                val code = login.requestCode()
                                check(code.verificationUrl == "https://auth.openai.com/codex/device")
                                send(event("DEVICE").put("code", code.userCode))
                                val tokens = login.awaitApproval(code)
                                check(tokens.plan?.lowercase() in PLANS &&
                                    tokens.email?.equals(request.getString("identity"), ignoreCase = true) == true)
                                store.save(tokens)
                                send(event("SIGNED_IN"))
                            }
                            "prepare" -> {
                                check(personal())
                                val png = bytes(request.getInt("png"), 8_388_608)
                                require(request.getInt("pcm") == 0)
                                coroutineScope {
                                    val events = Channel<JSONObject>(Channel.UNLIMITED)
                                    val session = VoiceSession(
                                        applicationContext, SubscriptionAccess(store), early = request.opt("early") == true,
                                        navigation = request.opt("navigation") == true,
                                        overlay = request.opt("overlay") == true,
                                        multi = request.opt("multi") == true,
                                        inkPresence = inkPresence.takeIf { request.opt("ink") == true },
                                    ) { kind, value ->
                                        events.trySend(event(kind, value))
                                    }
                                    val closing = AtomicBoolean()
                                    val writer = launch {
                                        for (e in events) {
                                            send(e)
                                            if (e.getString("type") == "READY") {
                                                // Same socket, one length-prefixed utterance, never a text goal.
                                                client.soTimeout = 30_000
                                                val size = try {
                                                    input.readInt()
                                                } catch (error: java.io.IOException) {
                                                    if (closing.get()) continue
                                                    throw error
                                                }
                                                check(personal())
                                                session.supply(bytes(size, 2_880_000))
                                            } else if (e.getString("type") == "NAV_ACTION") {
                                                // Ordered, bounded replies on this same ADB socket.
                                                // Nothing here can capture the screen or inject input.
                                                client.soTimeout = 12_000
                                                try {
                                                    val id = input.readInt()
                                                    val imageSize = input.readInt()
                                                    val speechSize = input.readInt()
                                                    require(imageSize in 0..8_388_608 && speechSize in 0..2_880_000)
                                                    require(speechSize % 2 == 0 && (imageSize > 0 || speechSize == 0))
                                                    check(personal())
                                                    session.returnFrame(
                                                        id,
                                                        if (imageSize > 0) bytes(imageSize, 8_388_608) else null,
                                                        if (speechSize > 0) bytes(speechSize, 2_880_000) else null,
                                                    )
                                                } catch (error: java.io.IOException) {
                                                    if (!closing.get()) throw error
                                                }
                                            }
                                        }
                                    }
                                    voice = session
                                    try {
                                        session.run(png)
                                    } finally {
                                        session.stop()
                                        voice = null
                                        closing.set(true)
                                        runCatching { client.shutdownInput() }
                                        events.close()
                                        writer.join()
                                    }
                                }
                                send(event("DONE"))
                            }
                            "parse" -> {
                                // Isolated parser test. Never emit a remote PANEL from a local transcript.
                                val cmd = SkydiveCommands(SkydiveDisplay(1, 1, 1, 1), localActions = true).parse(
                                    buildJsonObject {
                                        put("type", "computer.text")
                                        put("text", "@taku panel " + request.getString("transcript"))
                                    })
                                val ask = (cmd as ScreenCommand.Panel).ask as PanelAsk.Write
                                send(event("LOCAL_PARSE", ask.request))
                            }
                        }
                    } finally { busy.set(false) }
                }
                else -> error("Unknown operation")
            }
        } catch (_: TimeoutCancellationException) {
            send(event("ERROR", "TIMEOUT"))
        } catch (_: CancellationException) {
            send(event("CANCELLED"))
        } catch (err: Exception) {
            // No raw exception messages, credentials, server responses or user prompts in diagnostics.
            val http = Regex("HTTP[ \\u00a0]+[1-5][0-9]{2}").find(err.message.orEmpty())?.value.orEmpty()
            send(event("ERROR", err.javaClass.simpleName + " " + http)
                .put("at", err.stackTrace.firstOrNull { it.className.startsWith("org.") }?.let { it.fileName + ":" + it.lineNumber }))
        }
    }
    private fun personal() = store.account.value?.plan?.lowercase() in PLANS
    private companion object { val PLANS = setOf("pro", "promax", "pro_max", "plus", "free", "go") }
}
