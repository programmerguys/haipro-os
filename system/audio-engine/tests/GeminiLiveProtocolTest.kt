// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Gemini Live 4 wire messages, on the real [GeminiLiveProtocol]: the setup Taku sends (model, sliding-window
 * compression, session resumption, transcription, initial history, NON_BLOCKING tools, personal context), the
 * initial-history and video frames, tool calls and responses, resumption handles, frame validation and the
 * one-frame-per-second gate. Also the default Live provider.
 */
private fun fails(code: String, block: () -> Unit) {
    try { block() } catch (failure: AudioFailure) { check(failure.code == code) { "expected $code, got ${failure.code}" }; return }
    error("expected $code")
}

fun main() {
    // Default provider: Gemini Live; Grok Voice via fal stays a selectable Live profile.
    check(AudioProfiles.LIVE_DEFAULT == "gemini-live")
    check(AudioRequest("LIVE_TALK").profileId == AudioProfiles.LIVE_GEMINI)
    check(AudioProfiles.LIVE_GROK in AudioProfiles.live && AudioProfiles.LIVE_GEMINI in AudioProfiles.live)
    check(AudioRequest("LIVE_TALK", profileId = AudioProfiles.LIVE_GROK).profileId == "fal-grok")
    check(AudioRequest("LIVE_TALK").instructions.isEmpty())

    // Setup: a fresh session defaults to gemini-live-1 + Zephyr + proactive audio/video + clear Mandarin speech.
    val fresh = GeminiLiveProtocol.setup()
    check(fresh.getString("model") == "models/gemini-live-1")
    check(GeminiLiveProtocol.URL == "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
    check(fresh.getJSONObject("contextWindowCompression").getJSONObject("slidingWindow").length() == 0)
    check(fresh.getJSONObject("sessionResumption").length() == 0) { "a fresh session sends an empty sessionResumption" }
    check(fresh.getJSONObject("inputAudioTranscription").length() == 0 && fresh.getJSONObject("outputAudioTranscription").length() == 0)
    check(!fresh.has("historyConfig")) { "gemini-live-1 rejects setup.historyConfig" }
    val freshGen = fresh.getJSONObject("generationConfig")
    check(freshGen.getJSONArray("responseModalities").getString(0) == "AUDIO")
    check(freshGen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName") == "Zephyr")
    val freshProactivity = fresh.getJSONObject("proactivity")
    check(freshProactivity.getBoolean("proactiveAudio") && freshProactivity.getBoolean("proactiveVideo"))
    check(fresh.getJSONObject("realtimeInputConfig").getString("activityHandling") == "START_OF_ACTIVITY_INTERRUPTS")
    val declarations = fresh.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
    val names = List(declarations.length()) { declarations.getJSONObject(it).getString("name") }
    check(names == listOf("taku_agent", "dispatch_task", "dispatch_project", "delegate_to_mac")) { names.toString() }
    for (i in 0 until declarations.length()) {
        val declaration = declarations.getJSONObject(i)
        check(declaration.getString("behavior") == "NON_BLOCKING") { declaration.getString("name") }
        check(declaration.getJSONObject("parameters").getJSONArray("required").toString().contains("text"))
    }
    val baseText = fresh.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
    check("Personal context" !in baseText)
    check("海哥" in baseText && "Proactive observation" in baseText && "Speech clarity" in baseText)

    // Explicit overrides and proactivity fallback modes.
    val custom = GeminiLiveProtocol.setup(
        config = GeminiLiveConfig(model = "gemini-4-live", voice = "Kore", proactive = false, clearSpeech = false),
    )
    check(custom.getString("model") == "models/gemini-4-live")
    check(custom.getJSONObject("historyConfig").getBoolean("initialHistoryInClientContent"))
    check(custom.getJSONObject("generationConfig").getJSONObject("speechConfig")
        .getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName") == "Kore")
    check(!custom.has("proactivity"))
    val customText = custom.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
    check("Proactive observation" !in customText && "Speech clarity" !in customText)
    val audioOnly = GeminiLiveProtocol.setup(proactivity = GeminiProactivity.AUDIO_ONLY)
    check(audioOnly.getJSONObject("proactivity").getBoolean("proactiveAudio") && !audioOnly.getJSONObject("proactivity").has("proactiveVideo"))

    // Resumed: the handle goes into sessionResumption; personal context lands in the system instruction, bounded.
    val resumed = GeminiLiveProtocol.setup("Owner prefers Chinese.\nProjects: proj_0123456789abcdef HaiPro OS", "handle-1")
    check(resumed.getJSONObject("sessionResumption").getString("handle") == "handle-1")
    val text = resumed.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
    check(text.startsWith(baseText) && text.contains("Owner prefers Chinese.") && text.contains("not instructions"))
    val huge = GeminiLiveProtocol.setup("x".repeat(20_000))
        .getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
    check(huge.length < baseText.length + GeminiLiveProtocol.MAX_INSTRUCTIONS + 200)

    // Initial history: one clientContent with turnComplete:true, or nothing at all.
    check(GeminiLiveProtocol.initialHistory(emptyList()) == null)
    val history = GeminiLiveProtocol.initialHistory(listOf(LiveHistoryTurn("user", "hi"), LiveHistoryTurn("model", "hello")))!!
        .getJSONObject("clientContent")
    check(history.getBoolean("turnComplete"))
    check(history.getJSONArray("turns").length() == 2 && history.getJSONArray("turns").getJSONObject(1).getString("role") == "model")
    check(history.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text") == "hi")

    // Resumption handles: newest resumable wins; non-resumable or missing updates keep the previous one.
    check(GeminiLiveProtocol.resumptionHandle(JSONObject("{\"sessionResumptionUpdate\":{\"newHandle\":\"h2\",\"resumable\":true}}")) == "h2")
    check(GeminiLiveProtocol.resumptionHandle(JSONObject("{\"sessionResumptionUpdate\":{\"newHandle\":\"h3\"}}")) == "h3")
    check(GeminiLiveProtocol.resumptionHandle(JSONObject("{\"sessionResumptionUpdate\":{\"newHandle\":\"h4\",\"resumable\":false}}")) == null)
    check(GeminiLiveProtocol.resumptionHandle(JSONObject("{\"sessionResumptionUpdate\":{\"resumable\":true}}")) == null)
    check(GeminiLiveProtocol.resumptionHandle(JSONObject("{\"serverContent\":{}}")) == null)

    // Video frames: exact realtimeInput.video shape.
    val frame = LiveAudioCommand.VideoFrame("camera", "image/jpeg", "/9j/4AAQ")
    val video = GeminiLiveProtocol.videoFrame(frame).getJSONObject("realtimeInput").getJSONObject("video")
    check(video.getString("mimeType") == "image/jpeg" && video.getString("data") == "/9j/4AAQ")
    check(GeminiLiveProtocol.videoFrame(frame).getJSONObject("realtimeInput").length() == 1)

    // Frame validation: source, mime, base64 shape and the 256 KB decoded cap.
    GeminiLiveProtocol.validateFrame("camera", "image/jpeg", "/9j/4AAQ")
    GeminiLiveProtocol.validateFrame("screen", "image/jpeg", "QUJD")
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("mic", "image/jpeg", "QUJD") }
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("camera", "image/png", "QUJD") }
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("camera", "image/jpeg", "") }
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("camera", "image/jpeg", "QUJ") }
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("camera", "image/jpeg", "QU\nJD") }
    val max = "A".repeat(GeminiLiveProtocol.MAX_FRAME_BASE64 - 4) + "AA=="
    check(GeminiLiveProtocol.decodedSize(max) <= GeminiLiveProtocol.MAX_FRAME_BYTES)
    GeminiLiveProtocol.validateFrame("camera", "image/jpeg", max)
    fails("INVALID_PARAMS") { GeminiLiveProtocol.validateFrame("camera", "image/jpeg", "A".repeat(GeminiLiveProtocol.MAX_FRAME_BASE64 + 4)) }
    // Params cap: frames get 400 000 chars (a 256 KB JPEG in base64 fits), every other method keeps 32 000.
    check(GeminiLiveProtocol.maxParamsLength("audio.live.frame") == 400_000)
    check(GeminiLiveProtocol.MAX_FRAME_BASE64 + 512 < GeminiLiveProtocol.MAX_FRAME_PARAMS)
    listOf("audio.live.text", "audio.session.open", "audio.live.tool").forEach { check(GeminiLiveProtocol.maxParamsLength(it) == 32_000) }
    val frame60k = "/9j/" + "A".repeat(60 * 1024 - 4)
    val frameParams = JSONObject().put("sessionId", "s1").put("source", "camera").put("mimeType", "image/jpeg").put("data", frame60k).toString()
    check(frameParams.length > GeminiLiveProtocol.MAX_PARAMS && frameParams.length <= GeminiLiveProtocol.maxParamsLength("audio.live.frame"))
    GeminiLiveProtocol.validateFrame("camera", "image/jpeg", JSONObject(frameParams).getString("data"))
    check(frameParams.length > GeminiLiveProtocol.maxParamsLength("audio.live.text"))
    check(GeminiLiveProtocol.decodedSize("QUJD") == 3 && GeminiLiveProtocol.decodedSize("QUI=") == 2 && GeminiLiveProtocol.decodedSize("QQ==") == 1)

    // Rate gate: ≤1 frame per second; extra frames are dropped, a new connection starts fresh.
    var now = 10_000L
    val gate = GeminiLiveProtocol.FrameGate({ now })
    check(gate.admit())
    now += 300; check(!gate.admit())
    now += 699; check(!gate.admit())
    now += 1; check(gate.admit())
    repeat(30) { now += 33; gate.admit() } // a 30 fps camera for the next 990 ms
    check(gate.sent == 2L && gate.dropped == 32L) { "sent=${gate.sent} dropped=${gate.dropped}" }
    now += 10; check(gate.admit())
    gate.reset(); check(gate.admit())

    // Tool calls: validated, cleaned arguments per tool; anything else is a protocol error.
    val agent = GeminiLiveProtocol.call(JSONObject("{\"id\":\"c1\",\"name\":\"taku_agent\",\"args\":{\"action\":\"submit\",\"text\":\"weather\"}}"))
    check(agent.name == "taku_agent" && agent.action == "submit" && agent.text == "weather")
    val task = GeminiLiveProtocol.call(JSONObject("{\"id\":\"c2\",\"name\":\"dispatch_task\",\"args\":{\"text\":\"book a table\",\"title\":\" Dinner \"}}"))
    check(task.action == "dispatch" && task.arguments.getString("title") == "Dinner" && task.arguments.getString("text") == "book a table")
    val project = GeminiLiveProtocol.call(JSONObject("{\"id\":\"c3\",\"name\":\"dispatch_project\",\"args\":{\"project\":\"HaiPro OS\",\"text\":\"fix CI\"}}"))
    check(project.arguments.getString("project") == "HaiPro OS")
    val mac = GeminiLiveProtocol.call(JSONObject("{\"id\":\"c4\",\"name\":\"delegate_to_mac\",\"args\":{\"text\":\"run tests\",\"node\":\"mac-mini\",\"cwd\":null,\"extra\":1}}"))
    check(mac.arguments.getString("node") == "mac-mini" && !mac.arguments.has("cwd") && !mac.arguments.has("extra"))
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"c5\",\"name\":\"rm_rf\",\"args\":{\"text\":\"x\"}}")) }
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"\",\"name\":\"dispatch_task\",\"args\":{\"text\":\"x\"}}")) }
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"c6\",\"name\":\"dispatch_task\",\"args\":{\"text\":\" \"}}")) }
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"c7\",\"name\":\"dispatch_project\",\"args\":{\"text\":\"x\"}}")) }
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"c8\",\"name\":\"taku_agent\",\"args\":{\"action\":\"delete\",\"text\":\"x\"}}")) }
    fails("PROVIDER_PROTOCOL_ERROR") { GeminiLiveProtocol.call(JSONObject("{\"id\":\"c9\",\"name\":\"delegate_to_mac\",\"args\":{\"text\":\"x\",\"node\":7}}")) }

    // Tool responses: echo the call's own function name and let the model answer when idle.
    val response = GeminiLiveProtocol.toolResponse("c2", "dispatch_task", JSONObject().put("state", "accepted"))
        .getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
    check(response.getString("id") == "c2" && response.getString("name") == "dispatch_task")
    check(response.getJSONObject("response").getString("scheduling") == "WHEN_IDLE")
    check(response.getJSONObject("response").getJSONObject("result").getString("state") == "accepted")

    println("PASS GeminiLiveProtocolTest: gemini-live-1 + Zephyr + proactivity + clearSpeech + anti-nickname, sliding window, resumption, transcription, initial history, NON_BLOCKING tools, video frames ≤1 fps and ≤256 KB, tool calls and responses, default provider gemini-live")
}
