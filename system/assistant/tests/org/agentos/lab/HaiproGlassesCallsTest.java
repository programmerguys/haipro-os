package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host unit tests for GlassesCallStore, bidirectional startup/personal-agent context,
 * single-chat bubble idempotency, and stale WAKE_INSTRUCTIONS reconciliation.
 */
public final class HaiproGlassesCallsTest {
    private static int checks;
    private static final byte[] MIN_JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, (byte) 0xFF, (byte) 0xD9};
    private static final String MIN_JPEG_B64 = Base64.getEncoder().encodeToString(MIN_JPEG);

    static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) {
            check(code.equals(expected.getMessage()), "expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected rejection " + code);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-glasses-calls").toFile();
        try {
            testFrameValidationAndLimits(root);
            testRecordListReadAndBubbleIdempotency(root);
            testStartupContextAndRecentContextBlock(root);
            testPendingAlertAndEnrichedStartupContext(root);
            testWakeInstructionsReconciled();
            testBuildGlassesStartupContextExcludesCallBubbles(root);
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproGlassesCallsTest: " + checks + " checks passed");
    }

    static void testFrameValidationAndLimits(File root) throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        GlassesCallStore store = new GlassesCallStore(new File(root, "frames"), clock::get, ZoneId.of("Asia/Shanghai"));

        rejects("GLASSES_CALL_ID_INVALID", () -> store.addFrame(new JSONObject()
                .put("callId", "../escape").put("frameId", "f1").put("data", MIN_JPEG_B64)));
        rejects("GLASSES_FRAME_ID_INVALID", () -> store.addFrame(new JSONObject()
                .put("callId", "call-1").put("frameId", "../bad").put("data", MIN_JPEG_B64)));
        rejects("GLASSES_FRAME_NOT_JPEG", () -> store.addFrame(new JSONObject()
                .put("callId", "call-1").put("frameId", "f1").put("data", Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8)))));
        rejects("GLASSES_FRAME_MIME_UNSUPPORTED", () -> store.addFrame(new JSONObject()
                .put("callId", "call-1").put("frameId", "f1").put("mime", "image/png").put("data", MIN_JPEG_B64)));
        byte[] tooBig = new byte[GlassesCallStore.MAX_FRAME_BYTES + 1];
        tooBig[0] = (byte) 0xFF;
        tooBig[1] = (byte) 0xD8;
        rejects("GLASSES_FRAME_TOO_LARGE", () -> store.addFrame(new JSONObject()
                .put("callId", "call-1").put("frameId", "fbig").put("data", Base64.getEncoder().encodeToString(tooBig))));

        for (int i = 1; i <= GlassesCallStore.MAX_FRAMES_PER_CALL; i++) {
            JSONObject stored = store.addFrame(new JSONObject()
                    .put("callId", "call-cap").put("frameId", "f" + i)
                    .put("kind", i == 1 ? "still" : "overview")
                    .put("caption", "cap " + i)
                    .put("turnIndex", i - 1)
                    .put("data", MIN_JPEG_B64));
            check(stored.getInt("bytes") == MIN_JPEG.length, "frame bytes recorded");
        }
        // Replacing an existing frameId stays within the cap.
        store.addFrame(new JSONObject().put("callId", "call-cap").put("frameId", "f1").put("data", MIN_JPEG_B64));
        rejects("GLASSES_FRAME_LIMIT", () -> store.addFrame(new JSONObject()
                .put("callId", "call-cap").put("frameId", "f13").put("data", MIN_JPEG_B64)));
    }

    static void testRecordListReadAndBubbleIdempotency(File root) throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        GlassesCallStore store = new GlassesCallStore(new File(root, "records"), clock::get, ZoneId.of("Asia/Shanghai"));
        String mainThread = "aaaaaaaa-0000-4000-8000-0000000000a1";
        List<String> bubbles = new ArrayList<>();
        store.attachContextSource((mt, mw, me) -> new JSONObject().put("mainThreadId", mainThread));
        store.attachBubblePublisher((tid, cid, md, s, e) -> {
            bubbles.add(tid + "|" + cid + "|" + md);
            return true;
        });

        check(store.recentContextBlock(4) == null, "empty store returns null recentContextBlock");
        rejects("GLASSES_TURNS_EMPTY", () -> store.record(new JSONObject()
                .put("callId", "empty-1").put("startedAt", clock.get()).put("endedAt", clock.get() + 5000)
                .put("turns", new JSONArray().put(new JSONObject().put("at", clock.get()).put("question", "…").put("answer", "")))));

        store.addFrame(new JSONObject()
                .put("callId", "call-42").put("frameId", "f1").put("kind", "inspect").put("caption", "hd/full").put("data", MIN_JPEG_B64));
        JSONObject recorded = store.record(new JSONObject()
                .put("callId", "call-42")
                .put("startedAt", clock.get())
                .put("endedAt", clock.get() + 95_000L)
                .put("summary", "查看了桌上的包装盒并确认保质期到明年三月。")
                .put("frameIds", new JSONArray().put("f1"))
                .put("turns", new JSONArray()
                        .put(new JSONObject().put("at", clock.get() + 2000).put("question", "这个保质期到什么时候").put("answer", "到 2027 年 3 月。")
                                .put("actions", new JSONArray().put("inspect_view")).put("frameIds", new JSONArray().put("f1")))));
        check(recorded.getBoolean("ok") && !recorded.getBoolean("duplicate"), "first record succeeded");
        check(recorded.getBoolean("bubblePublished") && mainThread.equals(recorded.getString("bubbleThreadId")), "bubble published to mainThread");
        check(bubbles.size() == 1 && bubbles.get(0).contains("眼镜通话总结") && bubbles.get(0).contains("1分35秒") && bubbles.get(0).contains("1张关键帧")
                && !bubbles.get(0).contains("<sub"), "clean markdown bubble without raw html: " + bubbles.get(0));

        // Duplicate callId is idempotent and does not re-emit bubble.
        JSONObject dup = store.record(new JSONObject()
                .put("callId", "call-42").put("startedAt", clock.get()).put("endedAt", clock.get() + 95_000L)
                .put("turns", new JSONArray().put(new JSONObject().put("at", clock.get()).put("question", "q").put("answer", "a"))));
        check(dup.getBoolean("duplicate") && bubbles.size() == 1, "duplicate callId skipped second bubble");

        JSONObject listed = store.list(new JSONObject().put("limit", 10));
        check(listed.getInt("total") == 1 && listed.getJSONArray("calls").getJSONObject(0).getString("callId").equals("call-42"), "list finds recorded call");

        JSONObject full = store.read(new JSONObject().put("callId", "call-42"));
        check(full.getString("transcript").contains("这个保质期到什么时候") && full.getString("transcript").contains("frames/f1.jpg"), "transcript readable");
        check(new File(full.getString("transcriptPath")).isFile(), "transcript file exists on disk");

        JSONObject img = store.read(new JSONObject().put("callId", "call-42").put("frameId", "f1"));
        check("image/jpeg".equals(img.getString("mime")) && MIN_JPEG_B64.equals(img.getString("data")), "frame read returns exact base64 jpeg");

        rejects("GLASSES_CALL_NOT_FOUND", () -> store.read(new JSONObject().put("callId", "nope")));
        rejects("GLASSES_FRAME_NOT_FOUND", () -> store.read(new JSONObject().put("callId", "call-42").put("frameId", "missing")));
    }

    static void testStartupContextAndRecentContextBlock(File root) throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        GlassesCallStore store = new GlassesCallStore(new File(root, "ctx"), clock::get, ZoneId.of("Asia/Shanghai"));
        store.attachContextSource((mt, mw, me) -> new JSONObject()
                .put("mainThreadId", "m1")
                .put("recentTurns", new JSONArray().put(new JSONObject().put("role", "user").put("text", "刚才飞书发了什么")))
                .put("workItems", new JSONArray().put(new JSONObject().put("title", "回复合同").put("status", "waiting_user").put("nextStep", "确认条款")))
                .put("recentEvents", new JSONArray().put(new JSONObject().put("source", "lark").put("sender", "Alex").put("title", "版本发布").put("summary", "请尽快确认"))));
        for (int i = 0; i < 6; i++) {
            store.record(new JSONObject()
                    .put("callId", "c-" + i)
                    .put("startedAt", clock.get() + i * 60_000L)
                    .put("endedAt", clock.get() + i * 60_000L + 30_000L)
                    .put("summary", "总结内容 " + i + "：" + "详".repeat(180))
                    .put("publishBubble", false)
                    .put("turns", new JSONArray().put(new JSONObject().put("at", clock.get()).put("question", "问" + i).put("answer", "答" + i))));
        }
        JSONObject startup = store.startupContext(new JSONObject().put("maxCalls", 2));
        check("haipro.glasses-context/1".equals(startup.getString("schema")), "startup context schema");
        check(startup.getJSONArray("recentCalls").length() == 2, "startup limits recentCalls to 2");
        String prompt = startup.getString("promptBlock");
        check(prompt.length() <= GlassesCallStore.MAX_STARTUP_CONTEXT_CHARS && prompt.contains("总结内容 5")
                && prompt.contains("版本发布") && prompt.contains("回复合同") && prompt.contains("刚才飞书发了什么"),
                "promptBlock includes all sources within cap: " + prompt);

        JSONObject block = store.recentContextBlock(6);
        check(block != null && block.toString().length() <= GlassesCallStore.MAX_CONTEXT_BLOCK_CHARS,
                "recentContextBlock bounded: " + (block == null ? 0 : block.toString().length()));
        check(block.getJSONArray("calls").getJSONObject(0).getString("callId").equals("c-5"), "newest call first");
    }

    static void testWakeInstructionsReconciled() throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZoneId.of("Asia/Shanghai"));
        AmbientEventStore store = new AmbientEventStore(new HaiproWorkItemsTest.Memory(), clock::get);
        AmbientEventHub hub = new AmbientEventHub(store, bus, ZoneId.of("Asia/Shanghai"));
        String thread = "aaaaaaaa-0000-4000-8000-0000000000a1";
        hub.configure(new JSONObject().put("targetThreadId", thread).put("enabled", true));
        JSONObject wake = bus.listBindings(ProactiveEventBus.Caller.user(), thread).getJSONObject(0);
        String wakeId = wake.getString("id");
        // Simulate an older persisted binding with stale instructions before upgrade.
        bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject()
                .put("id", wakeId).put("source", ProactiveEventSources.AMBIENT).put("matchKey", AmbientEventHub.KEY_WAKE)
                .put("cadence", "immediate").put("debounceMs", 3000).put("authorization", "preauthorized")
                .put("permissionMode", "readOnly").put("label", "old").put("instructions", "old instructions"));
        check(AmbientEventHub.WAKE_INSTRUCTIONS.contains("glasses_speak")
                && AmbientEventHub.WAKE_INSTRUCTIONS.length() <= 1000, "WAKE_INSTRUCTIONS mentions glasses_speak and fits 1000 char cap");
        // Next delivery reconciles instructions in place via syncBindingsIfNeeded.
        hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "test").put("priority", "urgent")));
        JSONArray rows = bus.listBindings(ProactiveEventBus.Caller.user(), thread);
        boolean updated = false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            if (wakeId.equals(r.getString("id"))) updated = AmbientEventHub.WAKE_INSTRUCTIONS.equals(r.optString("instructions"));
        }
        check(updated, "stale wake binding instructions reconciled on sync");
    }

    static void testBuildGlassesStartupContextExcludesCallBubbles(File root) throws Exception {
        File views = new File(root, "agent-view");
        views.mkdirs();
        String main = "aaaaaaaa-0000-4000-8000-0000000000a1";
        JSONObject view = new JSONObject().put("id", main).put("turns", new JSONArray()
                .put(new JSONObject().put("id", "turn-1").put("status", "completed").put("items", new JSONArray()
                        .put(new JSONObject().put("id", "u1").put("type", "userMessage").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "text").put("text", "明天有什么安排"))))
                        .put(new JSONObject().put("id", "a1").put("type", "agentMessage").put("phase", "final_answer").put("text", "明天上午十点有评审会。"))))
                .put(new JSONObject().put("id", "glasses-call-abc").put("status", "completed").put("items", new JSONArray()
                        .put(new JSONObject().put("id", "s1").put("type", "agentMessage").put("phase", "final_answer")
                                .put("text", GlassesCallStore.BUBBLE_HEADER_PREFIX + " · 10:00（1分钟）\n\n通话总结")))));
        Files.writeString(new File(views, main + ".json").toPath(), view.toString(), StandardCharsets.UTF_8);

        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        HaiproControl hc = new HaiproControl(new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get),
                null, null, null, null, ZoneId.of("Asia/Shanghai"));
        hc.attachSessions(new SessionDirectory(views, null));
        AmbientEventStore ambStore = new AmbientEventStore(new HaiproWorkItemsTest.Memory(), clock::get);
        ambStore.saveMainThread(main);
        hc.ambient = new AmbientEventHub(ambStore, null, ZoneId.of("Asia/Shanghai"));

        JSONObject built = hc.buildGlassesStartupContext(6, 5, 5);
        check(main.equals(built.getString("mainThreadId")), "mainThreadId resolved");
        JSONArray turns = built.getJSONArray("recentTurns");
        check(turns.length() == 2, "call summary bubble excluded from recentTurns: " + turns);
        check("明天有什么安排".equals(turns.getJSONObject(0).getString("text")), "real user turn kept");
        check("明天上午十点有评审会。".equals(turns.getJSONObject(1).getString("text")), "real assistant turn kept");
    }

    static void testPendingAlertAndEnrichedStartupContext(File root) throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        GlassesCallStore store = new GlassesCallStore(new File(root, "alerts"), clock::get, ZoneId.of("Asia/Shanghai"));
        store.attachContextSource((mt, mw, me) -> new JSONObject()
                .put("mainThreadId", "m1")
                .put("soul", "简洁务实，中文沟通。")
                .put("facts", new JSONArray().put("preference/reply: concise"))
                .put("projects", new JSONArray().put(new JSONObject().put("id", "proj_1").put("name", "HaiPro OS").put("running", 1).put("summary", "重构中"))));

        store.setPendingAlert("a1", "版本发布", "版本检查通过，要现在聊下发布吗？", "PR #12 已全部变绿", 60L);
        JSONObject peek = store.startupContext(new JSONObject().put("consumeAlert", false));
        check(peek.has("pendingCallAlert") && "a1".equals(peek.getJSONObject("pendingCallAlert").getString("alertId")), "peek keeps alert");
        String prompt = peek.getString("promptBlock");
        check(prompt.contains("当前待沟通事项") && prompt.contains("PR #12 已全部变绿")
                && prompt.contains("简洁务实") && prompt.contains("preference/reply: concise")
                && prompt.contains("proj_1 HaiPro OS"), "enriched promptBlock: " + prompt);

        // Wrong alertId does not consume; matching alertId consumes once.
        check(store.consumePendingAlert("other") == null, "mismatched alertId does not consume");
        JSONObject consumed = store.startupContext(new JSONObject().put("consumeAlert", true).put("alertId", "a1"));
        check(consumed.has("pendingCallAlert") && "a1".equals(consumed.getJSONObject("pendingCallAlert").getString("alertId")), "consume returns alert once");
        JSONObject after = store.startupContext(new JSONObject().put("consumeAlert", true));
        check(!after.has("pendingCallAlert"), "alert is removed after consume");

        // Clear and TTL expiry.
        store.setPendingAlert("a2", "测试", "要不要接通", "详情", 30L);
        check(store.clearPendingAlert("wrong") == false, "wrong alertId does not clear");
        check(store.clearPendingAlert("a2") == true, "matching alertId clears");
        store.setPendingAlert("a3", "过期", "过期播报", "详情", 15L);
        clock.addAndGet(16_000L);
        check(store.peekPendingAlert() == null, "expired alert is evicted");
    }
}
