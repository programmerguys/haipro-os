package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host unit tests for Phase 2 & 3 AI-native glasses bridge, cross-device capability hub,
 * LRU ambient wake-cooldown eviction, and non-looping Bot-to-Single-Chat escalation.
 */
public final class HaiproGlassesDeviceTest {
    private static int checks;

    static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    public static void main(String[] args) throws Exception {
        testGlassesActions();
        testTaskResultDelivery();
        testDeviceHubActions();
        testAmbientWakeLruEviction();
        testDeliverBotReportAndQuietHours();
        testBotTriggerReportSink();
        testNotifyCallAndDispatch();
        System.out.println("HaiproGlassesDeviceTest: " + checks + " checks passed");
    }

    static void testGlassesActions() throws Exception {
        GlassesActions.Caller prev = GlassesActions.caller;
        try {
            GlassesActions.clearCache();
            AtomicInteger calls = new AtomicInteger();
            GlassesActions.caller = (method, arg, timeout) -> {
                calls.incrementAndGet();
                if ("glasses/status".equals(method)) {
                    return new JSONObject().put("connected", true).put("worn", false).put("battery", 84);
                }
                if ("glasses/describe".equals(method)) {
                    return new JSONObject().put("id", "local:glasses").put("capabilities", new JSONArray().put(new JSONObject().put("name", "glasses/speak")));
                }
                if ("glasses/speak".equals(method)) {
                    if (arg.optBoolean("requireWorn", true)) throw new IllegalStateException("NOT_WORN");
                    return new JSONObject().put("spoken", true).put("text", arg.optString("text"));
                }
                throw new IllegalArgumentException("UNSUPPORTED_METHOD");
            };
            GlassesActions ga = new GlassesActions(null);
            JSONObject st = ga.control("glasses/status", new JSONObject(), "conv-1");
            check(st.getBoolean("connected") && st.getInt("battery") == 84, "status forwarded");
            check(calls.get() == 1, "first status hit caller");
            JSONObject cached = GlassesActions.statusQuietly();
            check(cached.getBoolean("connected") && calls.get() == 1, "statusQuietly uses 1.5s cache");

            boolean rejected = false;
            try { ga.control("glasses/speak", new JSONObject().put("text", "secret"), "conv-1"); }
            catch (IllegalStateException ex) { rejected = "NOT_WORN".equals(ex.getMessage()); }
            check(rejected, "NOT_WORN error propagates unchanged");

            JSONObject spoken = ga.control("glasses/speak", new JSONObject().put("text", "hi").put("requireWorn", false), "conv-1");
            check(spoken.getBoolean("spoken") && "hi".equals(spoken.getString("text")), "speak forwarded");
        } finally {
            GlassesActions.caller = prev;
            GlassesActions.clearCache();
        }
    }

    static void task(Path root, String id, String outcome, String prompt, String result) throws Exception {
        Path dir = Files.createDirectory(root.resolve(id));
        Files.writeString(dir.resolve("request.json"), new JSONObject().put("id", id).put("prompt", prompt).toString());
        Files.writeString(dir.resolve("result.txt"), result);
        if (outcome != null) Files.writeString(dir.resolve("done"), outcome);
    }

    static void testTaskResultDelivery() throws Exception {
        File prior = HaiproControl.tasksDir;
        GlassesActions.Caller prev = GlassesActions.caller;
        Path root = Files.createTempDirectory("glasses-tasks");
        String prompt = "[Ray-Ban Meta 眼镜派单 · 查询]\n本周末开放吗？";
        LinkedBlockingQueue<String> calls = new LinkedBlockingQueue<>();
        AtomicInteger timeoutAttempts = new AtomicInteger(), rejectedAttempts = new AtomicInteger();
        try {
            check(!GlassesActions.SUPPORTED.contains("glasses/task_result"), "task callback is private");
            HaiproControl.tasksDir = root.toFile();
            GlassesActions.caller = (method, arg, timeout) -> {
                String id = arg.optString("taskId");
                calls.add(method + ":" + id + ":" + timeout + ":" + arg.optString("text"));
                if ("timeout".equals(id) && timeoutAttempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("GLASSES_BRIDGE_TIMEOUT");
                }
                if ("rejected".equals(id) && rejectedAttempts.incrementAndGet() == 1) {
                    return new JSONObject().put("accepted", false);
                }
                return new JSONObject().put("accepted", true);
            };
            task(root, "old", "completed", prompt, "not notified");
            task(root, "running", null, prompt, "pending");
            task(root, "failed", "failed", prompt, "failed");
            task(root, "chat", "completed", "ordinary chat", "private");
            task(root, "blank", "completed", prompt, "```code```");
            task(root, "1234", "completed", prompt, "# **周六**\n- [开放](https://example.com)");
            for (String id : List.of("running", "failed", "chat", "blank", "../1234", "1234", "1234")) {
                HaiproControl.onTaskFinished(id);
            }
            check("glasses/task_result:1234:10:周六 开放".equals(calls.poll(5, TimeUnit.SECONDS)),
                    "only completed glasses tasks, no connection check before handoff");
            Files.writeString(root.resolve("running/done"), "completed");
            HaiproControl.onTaskFinished("running");
            check("glasses/task_result:running:10:pending".equals(calls.poll(5, TimeUnit.SECONDS)),
                    "no duplicate handoff and an early notification does not consume the task");
            String extra = "……完整结果请在手机查看。";
            String longText = "文".repeat(4096 - extra.length() - 1) + "🌏".repeat(60_000);
            String bounded = HaiproControl.cleanForSpeech(longText);
            check(bounded.length() == 4095 && bounded.endsWith("文" + extra), "bounded, no split surrogate");

            for (String id : List.of("timeout", "rejected", "next")) {
                task(root, id, "completed", "[Ray-Ban Meta 眼镜派单]", "正文");
                HaiproControl.onTaskFinished(id);
            }
            for (String id : List.of("timeout", "rejected", "next", "timeout", "rejected")) {
                check(("glasses/task_result:" + id + ":10:正文").equals(calls.poll(5, TimeUnit.SECONDS)),
                        "retries use the same ID without blocking other deliveries or falling back to speech");
            }
            check(timeoutAttempts.get() == 2 && rejectedAttempts.get() == 2, "retried once each");

            for (boolean live : List.of(false, true)) {
                GlassesActions.clearCache();
                GlassesActions.caller = (method, arg, timeout) -> {
                    if ("glasses/task_result".equals(method)) throw new IllegalStateException("UNSUPPORTED_METHOD");
                    if ("glasses/status".equals(method)) {
                        return new JSONObject().put("connected", true).put("worn", true).put("a2dpReady", true)
                                .put("liveAiPhase", live ? "ACTIVE" : "OFF");
                    }
                    calls.add(method + ":" + arg.optString("text"));
                    return new JSONObject();
                };
                String id = live ? "live" : "audio";
                task(root, id, "completed", prompt, "结果");
                HaiproControl.onTaskFinished(id);
                String expected = live ? "glasses/inject_live:[Taku 后台任务已完成] 结果" : "glasses/speak:结果";
                check(expected.equals(calls.poll(5, TimeUnit.SECONDS)), "legacy Visor route " + id);
            }
        } finally {
            HaiproControl.tasksDir = prior;
            GlassesActions.caller = prev;
            GlassesActions.clearCache();
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }

    static void testDeviceHubActions() throws Exception {
        DeviceHubActions.Backend prev = DeviceHubActions.backend;
        try {
            List<String> invoked = new ArrayList<>();
            DeviceHubActions.backend = new DeviceHubActions.Backend() {
                @Override public JSONObject glassesStatus() { return new JSONObject().put("connected", true).put("worn", true); }
                @Override public JSONObject glassesDescribe() { return new JSONObject().put("id", "local:glasses").put("kind", "wearable"); }
                @Override public JSONObject glassesCall(String action, JSONObject payload) {
                    invoked.add("glasses:" + action);
                    return new JSONObject().put("ok", true).put("action", action);
                }
                @Override public JSONObject localScreenInfo() {
                    return new JSONObject().put("width", 1080).put("height", 2424).put("capabilities", new JSONArray().put("screenshot"));
                }
                @Override public JSONObject remoteNodes() {
                    return new JSONObject().put("nodes", new JSONArray().put(new JSONObject()
                            .put("id", "mac-mini").put("label", "Mac mini").put("transport", "connect")
                            .put("poll", new JSONObject().put("ok", true))
                            .put("tasks", new JSONArray().put("screen.screenshot"))));
                }
                @Override public JSONObject remoteDispatchOrCall(String nodeId, String task, JSONObject input) {
                    invoked.add("remote:" + nodeId + ":" + task);
                    return new JSONObject().put("dispatched", true).put("nodeId", nodeId).put("task", task);
                }
            };
            DeviceHubActions hub = new DeviceHubActions(null);
            JSONObject listed = hub.control("device/list", new JSONObject(), "c1");
            JSONArray devs = listed.getJSONArray("devices");
            check(devs.length() == 3, "discovers glasses + phone_bg + remote node: " + devs);
            check("local:glasses".equals(devs.getJSONObject(0).getString("target")), "glasses first");
            check("remote:mac-mini".equals(devs.getJSONObject(2).getString("target")) && devs.getJSONObject(2).getBoolean("online"), "remote online");

            JSONObject descMac = hub.control("device/describe", new JSONObject().put("target", "remote:mac-mini"), "c1");
            check(descMac.getJSONArray("capabilities").length() == 1, "mac capabilities described");

            JSONObject res1 = hub.control("device/invoke", new JSONObject().put("target", "local:glasses").put("capability", "glasses.stop"), "c1");
            check(res1.getBoolean("ok") && invoked.contains("glasses:glasses/stop"), "glasses invoke normalizes dotted capability");

            JSONObject res2 = hub.control("device/invoke", new JSONObject().put("target", "remote:mac-mini").put("capability", "screen.screenshot"), "c1");
            check(res2.getBoolean("dispatched") && invoked.contains("remote:mac-mini:screen.screenshot"), "remote invoke dispatched");
        } finally {
            DeviceHubActions.backend = prev;
        }
    }

    static void testAmbientWakeLruEviction() throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        AmbientEventStore store = new AmbientEventStore(new Memory(), clock::get);
        for (int i = 0; i < AmbientEventStore.MAX_DEDUPE + 5; i++) {
            store.woke("wechat\nroom-" + i, clock.get() + i);
        }
        check(store.lastWake("wechat\nroom-0") == Long.MIN_VALUE, "oldest wake entry evicted");
        check(store.lastWake("wechat\nroom-" + (AmbientEventStore.MAX_DEDUPE + 4)) != Long.MIN_VALUE, "newest wake entry kept");
    }

    static void testDeliverBotReportAndQuietHours() throws Exception {
        // 23:30 UTC inside quiet hours 23:00-07:00
        long quietTs = java.time.Instant.parse("2026-12-26T23:30:00Z").toEpochMilli();
        long dayTs = java.time.Instant.parse("2026-12-26T10:00:00Z").toEpochMilli();
        AtomicLong clock = new AtomicLong(dayTs);
        ProactiveEventBus bus = new ProactiveEventBus(new Memory(), clock::get, ZoneId.of("UTC"));
        AmbientEventStore store = new AmbientEventStore(new Memory(), clock::get);
        AmbientEventHub hub = new AmbientEventHub(store, bus, ZoneId.of("UTC"));
        String threadId = "11111111-1111-4111-8111-111111111111";
        JSONObject cfg = hub.control("ambient/config", new JSONObject());
        hub.control("ambient/config", new JSONObject()
                .put("expectedRevision", cfg.getLong("revision"))
                .put("enabled", true)
                .put("targetThreadId", threadId)
                .put("followMainThread", false)
                .put("quietHours", new JSONObject().put("start", "23:00").put("end", "07:00").put("timeZone", "UTC").put("mode", "inject_only")));

        JSONObject dayRes = hub.deliverBotReport(new JSONObject()
                .put("source", "bot_report").put("sender", "PR Bot").put("channel", "proj-a")
                .put("title", "PR ready").put("summary", "Checks green").put("priority", "high")
                .put("dedupeKey", "bot:proj-a:1"));
        check("wake".equals(dayRes.getString("action")), "daytime high-priority bot report wakes Single Chat: " + dayRes);

        clock.set(quietTs);
        JSONObject quietRes = hub.deliverBotReport(new JSONObject()
                .put("source", "bot_report").put("sender", "PR Bot").put("channel", "proj-a")
                .put("title", "Night note").put("summary", "Non-urgent").put("priority", "high")
                .put("dedupeKey", "bot:proj-a:2"));
        check("inject".equals(quietRes.getString("action")) && "quiet_hours".equals(quietRes.optString("downgraded")),
                "quiet hours downgrade bot report wake to inject: " + quietRes);
    }

    static void testBotTriggerReportSink() throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        ProjectSupervisorStore store = new ProjectSupervisorStore(new Memory(), clock::get);
        JSONObject created = store.create(new JSONObject()
                .put("name", "WatchBot")
                .put("conversationId", "22222222-2222-4222-8222-222222222222")
                .put("instructions", "Watch events")
                .put("triggers", new JSONArray().put(new JSONObject()
                        .put("id", "t1").put("source", "wechat"))));
        String pid = created.has("project") ? created.getJSONObject("project").getString("id") : created.getString("id");
        List<JSONObject> reports = new ArrayList<>();
        BotEventTriggerRouter router = new BotEventTriggerRouter(store, ZoneId.of("UTC"));
        router.reportSink = reports::add;
        JSONObject out = router.control(new JSONObject().put("event", new JSONObject()
                .put("source", "wechat")
                .put("summary", "ping")
                .put("fromProjectId", pid)));
        JSONArray results = out.getJSONArray("results");
        for (int i = 0; i < results.length(); i++) {
            String act = results.getJSONObject(i).optString("action");
            check(!"woke".equals(act) && !"sent".equals(act), "fromProjectId prevents self-loop: " + results);
        }
        check(reports.isEmpty(), "no report emitted on skipped event");
    }

    static void testNotifyCallAndDispatch() throws Exception {
        Path root = Files.createTempDirectory("haipro-notify-call");
        GlassesActions.Caller prevCaller = GlassesActions.caller;
        GlassesActions.DispatchHandler prevDispatch = null;
        try {
            GlassesActions ga = new GlassesActions(root.toFile());
            List<String> calls = new ArrayList<>();
            java.util.concurrent.atomic.AtomicReference<String> followUp = new java.util.concurrent.atomic.AtomicReference<>("好，接通吧");
            java.util.concurrent.atomic.AtomicReference<String> livePhase = new java.util.concurrent.atomic.AtomicReference<>("OFF");
            java.util.concurrent.atomic.AtomicBoolean startResult = new java.util.concurrent.atomic.AtomicBoolean(true);

            GlassesActions.caller = (method, arg, timeout) -> {
                calls.add(method);
                return switch (method) {
                    case "glasses/status" -> new JSONObject().put("connected", true).put("worn", true).put("liveAiPhase", livePhase.get());
                    case "glasses/speak" -> new JSONObject().put("status", "COMPLETED").put("followUpTranscript", followUp.get());
                    case "glasses/inject_live" -> new JSONObject().put("injected", true);
                    case "glasses/start_live_call" -> startResult.get()
                            ? new JSONObject().put("started", true).put("mode", "HFP_LIVE")
                            : new JSONObject().put("started", false).put("reason", "HFP_UNAVAILABLE");
                    default -> throw new IllegalArgumentException("UNEXPECTED:" + method);
                };
            };

            // 1. Confirm -> starts HFP live call and keeps alert for consumeAlert on open.
            JSONObject started = ga.control("glasses/notify_call", new JSONObject()
                    .put("topic", "PR Review")
                    .put("announcement", "PR 检查通过了，要聊聊发布吗？")
                    .put("eventContext", "CI 全绿，等待批准"), "c1");
            check("LIVE_CALL_STARTED".equals(started.getString("status")), "confirm starts live call: " + started);
            check(calls.contains("glasses/start_live_call"), "called glasses/start_live_call");
            check(ga.calls.peekPendingAlert() != null, "alert remains until engine consumes it");

            // 2. Decline -> clears pending alert.
            calls.clear();
            followUp.set("算了，稍后再说");
            JSONObject declined = ga.control("glasses/notify_call", new JSONObject()
                    .put("announcement", "要接通吗")
                    .put("eventContext", "详情"), "c1");
            check("DECLINED".equals(declined.getString("status")), "decline status: " + declined);
            check(!calls.contains("glasses/start_live_call"), "decline does not start call");
            check(ga.calls.peekPendingAlert() == null, "decline clears pending alert");

            // 3. Active Live AI -> injects directly and consumes alert.
            calls.clear();
            livePhase.set("HFP_LIVE");
            JSONObject injected = ga.control("glasses/notify_call", new JSONObject()
                    .put("announcement", "有新消息")
                    .put("eventContext", "发件人 Alex"), "c1");
            check("INJECTED_LIVE_AI".equals(injected.getString("status")), "active live injects directly: " + injected);
            check(calls.contains("glasses/inject_live"), "called glasses/inject_live");
            check(ga.calls.peekPendingAlert() == null, "inject consumes pending alert");

            // 4. HFP unavailable -> awaiting temple press.
            calls.clear();
            livePhase.set("OFF");
            followUp.set("可以，说吧");
            startResult.set(false);
            JSONObject fallback = ga.control("glasses/notify_call", new JSONObject()
                    .put("announcement", "要看下吗")
                    .put("eventContext", "需要讨论"), "c1");
            check("AWAITING_TEMPLE_PRESS".equals(fallback.getString("status")), "HFP unavailable falls back: " + fallback);

            // 5. HaiproControl.dispatchFromGlasses prefixes prompts for auto task replay.
            String main = "aaaaaaaa-0000-4000-8000-0000000000a1";
            List<String> queued = new ArrayList<>();
            File views = new File(root.toFile(), "views");
            views.mkdirs();
            SessionDirectory sessions = new SessionDirectory(views, null);
            sessions.actuator = new SessionDirectory.Actuator() {
                @Override public String create() { return main; }
                @Override public void rename(String s, String t) {}
                @Override public JSONObject remove(String s, String t) { return new JSONObject(); }
                @Override public void unarchive(String s) {}
                @Override public String activeTurn(String s) { return ""; }
                @Override public void interrupt(String s, String t) {}
                @Override public String queue(String s, String text, String model) { queued.add(text); return "task-99"; }
                @Override public int cancelQueued(String s) { return 0; }
            };
            HaiproControl hc = new HaiproControl(new WorkItemStore(new HaiproWorkItemsTest.Memory(), () -> 1_800_000_000_000L),
                    null, null, null, null, ZoneId.of("UTC"));
            hc.attachSessions(sessions);
            AmbientEventStore ambStore = new AmbientEventStore(new HaiproWorkItemsTest.Memory(), () -> 1_800_000_000_000L);
            ambStore.saveMainThread(main);
            hc.ambient = new AmbientEventHub(ambStore, null, ZoneId.of("UTC"));
            GlassesActions.attachDispatchHandler(hc::dispatchFromGlasses);

            JSONObject dispatched = ga.control("glasses/dispatch", new JSONObject()
                    .put("tool", "delegate_to_mac")
                    .put("text", "跑一下单元测试")
                    .put("node", "mac-mini")
                    .put("framePath", "/data/user/0/org.agentos.audio/files/live_dispatch/frame_1.jpg"), "c1");
            check("queued".equals(dispatched.getString("state")) && "task-99".equals(dispatched.getString("taskId")),
                    "dispatch queued receipt: " + dispatched);
            check(queued.size() == 1 && queued.get(0).startsWith("[Ray-Ban Meta 眼镜派单 · Mac]\n")
                    && queued.get(0).contains("跑一下单元测试")
                    && queued.get(0).contains("frame_1.jpg"), "dispatch prompt keeps auto-replay prefix and framePath: " + queued);

            JSONObject corrected = ga.control("glasses/dispatch", new JSONObject()
                    .put("tool", "taku_agent")
                    .put("action", "correct")
                    .put("text", "改成明天下午三点"), "c1");
            check("queued".equals(corrected.getString("state"))
                    && queued.get(1).startsWith("[Ray-Ban Meta 眼镜派单 · Live](动作: correct)\n"),
                    "taku_agent correct action preserved: " + queued);
        } finally {
            GlassesActions.caller = prevCaller;
            GlassesActions.attachDispatchHandler(prevDispatch);
            HaiproWorkItemsTest.deleteTree(root.toFile());
        }
    }
}
