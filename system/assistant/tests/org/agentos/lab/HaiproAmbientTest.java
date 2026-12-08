package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro ambient perception hub: the standard event shape, owner rules (source, package, sender, channel,
 * keyword, priority), dedupe, quiet hours, wake cooldown and budget, delivery into the single chat through
 * the real event bus, loop guards, Mac `ambient.event` intake through the signed remote bridge, the RPC
 * surface and config persistence. Every name below is a placeholder; no real chat or contact appears here.
 */
public final class HaiproAmbientTest {
    private static int checks;
    static final String MAIN = "aaaaaaaa-0000-4000-8000-0000000000a1", OTHER = "bbbbbbbb-0000-4000-8000-0000000000b2";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** 2027-01-15 16:00 in Asia/Shanghai. */
    static final long T0 = 1_800_000_000_000L;
    static final AtomicLong clock = new AtomicLong(T0);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    /** A hub on a fresh bus; the bus sink points at it like the broker's install does. */
    record Rig(ProactiveEventBus bus, AmbientEventHub hub, HaiproWorkItemsTest.Memory hubState) {}

    static Rig rig() throws Exception {
        clock.set(T0);
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        HaiproWorkItemsTest.Memory state = new HaiproWorkItemsTest.Memory();
        AmbientEventHub hub = new AmbientEventHub(new AmbientEventStore(state, clock::get), bus, ZONE);
        ProactiveEventSources.ambientSink = hub::observeBus;
        return new Rig(bus, hub, state);
    }

    static JSONObject notice(String pkg, String key, String title, String text) throws Exception {
        return new JSONObject().put("packageName", pkg).put("key", key).put("title", title).put("text", text).put("postedAt", clock.get());
    }

    static JSONObject phoneNotification(Rig rig, String pkg, String key, String title, String text) throws Exception {
        return ProactiveEventSources.publish(rig.bus, ProactiveEventSources.MEMORY_APP, ProactiveEventSources.NOTIFICATION, notice(pkg, key, title, text), clock.get());
    }

    static JSONObject newest(Rig rig) throws Exception {
        return rig.hub.recent(new JSONObject().put("limit", 1)).getJSONArray("events").getJSONObject(0);
    }

    static JSONObject binding(Rig rig, String thread, String key) throws Exception {
        JSONArray rows = rig.bus.listBindings(ProactiveEventBus.Caller.user(), thread);
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("matchKey").equals(key)) return rows.getJSONObject(i);
        return null;
    }

    static JSONObject lastBusEvent(Rig rig) throws Exception { return rig.bus.log(1, true).getJSONObject(0); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-ambient").toFile();
        try {
            standardShape();
            targetAndBindings();
            rulesAndDelivery();
            dedupe();
            quietHours();
            wakeLimits();
            loopGuards();
            remoteIntake();
            rpcSurface();
            persistence(root);
            mainThreadAtStart(root);
        } finally {
            ProactiveEventSources.ambientSink = null;
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproAmbientTest passed (" + checks + " checks)");
    }

    static void standardShape() throws Exception {
        Rig rig = rig();
        JSONObject result = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("category", "subscription")
                .put("title", "Model quota at 80%").put("summary", "Weekly quota\u0007 nearly used").put("priority", "normal")
                .put("metadata", new JSONObject().put("percent", 80).put("plan", "pro"))));
        JSONObject decision = result.getJSONArray("results").getJSONObject(0);
        check(decision.getString("action").equals("recorded") && decision.getString("reason").equals("no_rule"), "Normal event without a rule is only recorded");
        JSONObject event = newest(rig);
        for (String field : new String[]{"id", "source", "category", "sender", "channel", "title", "summary", "priority", "timestamp", "receivedAt", "dedupeKey", "origin", "metadata"})
            check(event.has(field), "Standard field " + field);
        check(event.getString("origin").equals("ingest") && event.getString("summary").equals("Weekly quota  nearly used")
                && event.getJSONObject("metadata").getInt("percent") == 80, "Control characters cleaned, metadata kept");
        check(event.getString("id").matches("amb_[0-9]+") && event.getString("dedupeKey").startsWith("d:"), "Hub ID and digest dedupe key");

        // Phone sources become standard events with their own source names.
        phoneNotification(rig, "com.tencent.mm", "k1", "Project Alpha", "Sam: build is green");
        JSONObject wechat = newest(rig);
        check(wechat.getString("source").equals("wechat") && wechat.getString("category").equals("im") && wechat.getString("channel").equals("Project Alpha")
                && wechat.getJSONObject("metadata").getString("packageName").equals("com.tencent.mm"), "WeChat notification -> wechat/im");
        check(wechat.getString("sender").equals("Sam"), "Group speaker taken from the text prefix");
        phoneNotification(rig, "com.tencent.mm", "k1b", "Project Alpha", "[3条]Robin：see you at 5");
        check(newest(rig).getString("sender").equals("Robin") && newest(rig).getString("channel").equals("Project Alpha"), "Counter and full-width colon");
        phoneNotification(rig, "com.tencent.mm", "k1c", "Robin", "no prefix here");
        check(newest(rig).getString("sender").equals("Robin"), "Direct chat: the title is the sender");
        phoneNotification(rig, "com.ss.android.lark", "k2", "Design Review", "New comment");
        check(newest(rig).getString("source").equals("lark"), "Lark notification -> lark");
        phoneNotification(rig, "com.example.shop", "k3", "Order shipped", "Your parcel is on its way");
        check(newest(rig).getString("source").equals("notification") && newest(rig).getString("category").equals("app"), "Other apps -> notification/app");
        ProactiveEventSources.publish(rig.bus, ProactiveEventSources.ASSISTANT_APP, ProactiveEventSources.SMS, new JSONObject().put("sender", "+10000000000")
                .put("body", "Your statement balance is due").put("receivedAt", clock.get()), clock.get());
        check(newest(rig).getString("source").equals("sms") && newest(rig).getString("category").equals("bill"), "SMS -> sms with its keyword category");
        ProactiveEventSources.publish(rig.bus, ProactiveEventSources.ASSISTANT_APP, ProactiveEventSources.MISSED_CALL, new JSONObject().put("callId", 7)
                .put("number", "+10000000001").put("contactKnown", true).put("contactName", "Alex Example").put("at", clock.get()), clock.get());
        JSONObject call = newest(rig);
        check(call.getString("source").equals("call") && call.getString("priority").equals("high"), "Missed call from a contact is high priority");
        check(call.getJSONObject("decision").getString("action").equals("recorded") && call.getJSONObject("decision").getString("undelivered").equals("no_target"),
                "High priority passes the threshold but waits for a target");
        ProactiveEventSources.publish(rig.bus, ProactiveEventSources.ARRIVAL_APP, ProactiveEventSources.LOCATION_ARRIVAL, new JSONObject().put("eventId", "arr-1")
                .put("placeId", "office").put("arrivedAtMs", clock.get()), clock.get());
        check(newest(rig).getString("source").equals("location") && newest(rig).getString("channel").equals("office"), "Arrival -> location");
        // Device transitions reach the hub only once settled (debounce gate on the bus timer).
        DeviceContextGate gate = new DeviceContextGate();
        ProactiveEventSources.publish(rig.bus, gate, ProactiveEventSources.ASSISTANT_APP, ProactiveEventSources.DEVICE_CONTEXT,
                new JSONObject().put("signal", "driving").put("state", "started"), clock.get());
        check(!newest(rig).getString("source").equals("motion"), "Unsettled transition is not perceived yet");
        ProactiveEventSources.publishSettled(rig.bus, gate, clock.get() + 600_000);
        check(newest(rig).getString("source").equals("motion") && newest(rig).getString("category").equals("driving"), "Settled driving -> motion");

        rejects("AMBIENT_SOURCE_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "ambient").put("title", "x"))));
        rejects("AMBIENT_SOURCE_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "Bad Source").put("title", "x"))));
        rejects("AMBIENT_EVENT_EMPTY", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota"))));
        rejects("AMBIENT_PRIORITY_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "x").put("priority", "critical"))));
        rejects("AMBIENT_EVENT_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "x").put("command", "rm"))));
        rejects("AMBIENT_METADATA_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "x")
                .put("metadata", new JSONObject().put("nested", new JSONObject())))));
        rejects("AMBIENT_EVENT_REQUIRED", () -> rig.hub.ingest(new JSONObject()));
        rejects("AMBIENT_EVENT_REQUIRED", () -> rig.hub.ingest(new JSONObject().put("events", new JSONArray())));
        rejects("UNSUPPORTED_PARAMETER", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject()).put("threadId", MAIN)));
    }

    static void targetAndBindings() throws Exception {
        Rig rig = rig();
        check(rig.bus.listBindings(ProactiveEventBus.Caller.user(), null).length() == 0, "No target, no bindings");
        JSONObject out = rig.hub.configure(new JSONObject().put("targetThreadId", MAIN));
        check(out.getBoolean("delivering") && out.getJSONObject("bindings").getString("threadId").equals(MAIN), "Target set");
        JSONObject wake = binding(rig, MAIN, "wake"), inject = binding(rig, MAIN, "inject");
        check(wake != null && wake.getString("source").equals("ambient") && wake.getString("cadence").equals("immediate")
                && wake.getString("authorization").equals("preauthorized") && wake.getString("permissionMode").equals("readOnly")
                && wake.getLong("debounceMs") == 3_000, "Wake binding: immediate, preauthorized, read-only, debounced");
        check(inject != null && inject.getString("cadence").equals("silent_buffer"), "Inject binding: silent buffer");
        // Idempotent: another config write keeps the same bindings.
        rig.hub.configure(new JSONObject().put("priorityThreshold", "urgent"));
        check(binding(rig, MAIN, "wake").getString("id").equals(wake.getString("id")), "Bindings are reused");
        // Following the main thread moves them and removes the old ones.
        JSONObject moved = rig.hub.mainThread(new JSONObject().put("threadId", OTHER));
        check(moved.getBoolean("applied") && binding(rig, MAIN, "wake") == null && binding(rig, OTHER, "wake") != null
                && binding(rig, OTHER, "inject") != null, "Main-thread change moves both bindings");
        rig.hub.configure(new JSONObject().put("followMainThread", false));
        check(!rig.hub.mainThread(new JSONObject().put("threadId", MAIN)).getBoolean("applied") && binding(rig, OTHER, "wake") != null,
                "followMainThread off ignores main-thread reports");
        // A binding the owner deleted by hand comes back on the next delivery.
        rig.bus.deleteBinding(ProactiveEventBus.Caller.user(), binding(rig, OTHER, "inject").getString("id"));
        rig.hub.configure(new JSONObject().put("priorityThreshold", "normal"));
        check(binding(rig, OTHER, "inject") != null, "Missing binding recreated");
        // Disabling the hub removes delivery entirely.
        rig.hub.configure(new JSONObject().put("enabled", false));
        check(rig.bus.listBindings(ProactiveEventBus.Caller.user(), null).length() == 0, "Disabled hub keeps no bindings");
        JSONObject ignored = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "x").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        check(ignored.getString("action").equals("ignored") && ignored.getString("reason").equals("hub_disabled") && !newest(rig).has("summary"),
                "Disabled hub keeps only a content-free trace");
        rig.hub.configure(new JSONObject().put("enabled", true).put("targetThreadId", ""));
        check(rig.bus.listBindings(ProactiveEventBus.Caller.user(), null).length() == 0, "Cleared target keeps no bindings");
        rejects("AMBIENT_THREAD_INVALID", () -> rig.hub.configure(new JSONObject().put("targetThreadId", "not-a-thread")));
        rejects("AMBIENT_THREAD_INVALID", () -> rig.hub.mainThread(new JSONObject().put("threadId", 5)));
    }

    static void rulesAndDelivery() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", new JSONArray()
                .put(new JSONObject().put("id", "mute-promo").put("source", "notification").put("keywords", new JSONArray().put("SALE")).put("mode", "drop"))
                .put(new JSONObject().put("id", "alpha").put("label", "Project Alpha group").put("source", "wechat")
                        .put("channels", new JSONArray().put("Project Alpha")).put("mode", "wake_agent"))
                .put(new JSONObject().put("id", "lark-urgent").put("source", "lark").put("keywords", new JSONArray().put("urgent").put("紧急")).put("mode", "wake_agent"))
                .put(new JSONObject().put("id", "boss").put("senders", new JSONArray().put("Taylor *")).put("mode", "inject_only"))
                .put(new JSONObject().put("id", "quota-high").put("source", "quota").put("minPriority", "high").put("mode", "inject_only"))
                .put(new JSONObject().put("id", "shop-pkg").put("packageName", "com.example.shop").put("mode", "inject_only"))));

        // Channel whitelist -> wake with a source tag.
        phoneNotification(rig, "com.tencent.mm", "a1", "Project Alpha", "Sam: deploy finished");
        JSONObject decision = newest(rig).getJSONObject("decision");
        check(decision.getString("action").equals("wake") && decision.getString("ruleId").equals("alpha") && decision.getString("mode").equals("wake_agent"),
                "Whitelisted WeChat group wakes the single chat");
        JSONObject delivered = lastBusEvent(rig);
        JSONObject payload = delivered.getJSONObject("payload");
        check(delivered.getString("source").equals("ambient") && delivered.getString("matchKey").equals("wake")
                && delivered.getJSONObject("producer").getString("id").equals(ProactiveEventSources.BROKER), "Bus event: ambient/wake from the broker");
        check(payload.getString("schema").equals(AmbientEventHub.SCHEMA) && payload.getString("tag").equals("[感知·微信]")
                && payload.getString("ruleLabel").equals("Project Alpha group") && payload.getString("summary").equals("Sam: deploy finished")
                && payload.getString("origin").equals("phone"), "Payload: schema, source tag, rule label, content, origin");
        check(binding(rig, MAIN, "wake").getInt("pending") == 1, "One pending wake delivery on the single chat");
        clock.addAndGet(5_000);
        java.util.List<JSONObject> wakes = rig.bus.flushDue(at -> "task-" + at);
        check(wakes.size() == 1 && wakes.get(0).getString("threadId").equals(MAIN) && wakes.get(0).getString("kind").equals("wake")
                && wakes.get(0).getJSONObject("binding").getString("permissionMode").equals("readOnly"), "Debounced wake starts one read-only turn on the single chat");

        // Same app, other group -> recorded only.
        phoneNotification(rig, "com.tencent.mm", "a2", "Weekend Hiking", "Who brings snacks?");
        check(newest(rig).getJSONObject("decision").getString("action").equals("recorded"), "Unlisted group is only recorded");
        // Keyword rule (case-insensitive, CJK too).
        phoneNotification(rig, "com.ss.android.lark", "a3", "Ops", "URGENT: disk almost full");
        check(newest(rig).getJSONObject("decision").getString("ruleId").equals("lark-urgent"), "Keyword match is case-insensitive");
        clock.addAndGet(400_000);
        phoneNotification(rig, "com.ss.android.lark", "a4", "Ops", "数据库紧急告警");
        check(newest(rig).getJSONObject("decision").getString("ruleId").equals("lark-urgent"), "CJK keyword match");
        // Sender glob -> silent context in the next turn.
        phoneNotification(rig, "com.tencent.wework", "a5", "Taylor Example", "Please review the doc");
        JSONObject boss = newest(rig);
        check(boss.getString("source").equals("wecom") && boss.getJSONObject("decision").getString("action").equals("inject"), "Sender glob injects");
        JSONObject buffered = rig.bus.readBuffer(ProactiveEventBus.Caller.user(), MAIN, 10, false);
        check(buffered.getJSONArray("events").length() == 1 && buffered.getJSONArray("events").getJSONObject(0).getJSONObject("payload").getString("tag").equals("[感知·企业微信]"),
                "Injected event waits in the single chat's silent buffer");
        // Drop rule mutes without keeping content.
        phoneNotification(rig, "com.example.shop", "a6", "Big SALE today", "50% off");
        JSONObject muted = newest(rig);
        check(muted.getJSONObject("decision").getString("action").equals("muted") && !muted.has("summary"), "Drop rule keeps only a trace (rule order: first match wins)");
        phoneNotification(rig, "com.example.shop", "a7", "Order shipped", "On its way");
        check(newest(rig).getJSONObject("decision").getString("ruleId").equals("shop-pkg"), "Package rule");
        // Priority filter on a rule.
        rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "Quota 50%").put("priority", "normal")));
        check(newest(rig).getJSONObject("decision").getString("action").equals("recorded"), "Below the rule's minPriority");
        rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "Quota 95%").put("priority", "high")));
        check(newest(rig).getJSONObject("decision").getString("ruleId").equals("quota-high"), "At the rule's minPriority");
        // Disabled rules and source switches.
        rig.hub.configure(new JSONObject().put("rule", new JSONObject().put("id", "alpha").put("source", "wechat")
                .put("channels", new JSONArray().put("Project Alpha")).put("mode", "wake_agent").put("enabled", false)));
        phoneNotification(rig, "com.tencent.mm", "a8", "Project Alpha", "another one");
        check(!newest(rig).getJSONObject("decision").has("ruleId"), "Disabled rule does not match");
        rig.hub.configure(new JSONObject().put("sources", new JSONObject().put("wechat", false)));
        phoneNotification(rig, "com.tencent.mm", "a9", "Project Alpha", "muted source");
        check(newest(rig).getJSONObject("decision").getString("reason").equals("source_disabled"), "Source switch");
        // Unmatched event above the threshold takes the default mode.
        rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "mac_bridge").put("title", "Backup failed").put("priority", "urgent")));
        JSONObject urgent = newest(rig).getJSONObject("decision");
        check(urgent.getString("reason").equals("priority_threshold") && urgent.getString("action").equals("inject"), "Threshold -> defaultMode inject_only");
        rig.hub.configure(new JSONObject().put("packageSources", new JSONObject().put("com.example.chat", "examplechat")));
        phoneNotification(rig, "com.example.chat", "b1", "Team", "hello");
        check(newest(rig).getString("source").equals("examplechat"), "Owner package mapping");
    }

    static void dedupe() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("dedupeWindowMs", 60_000));
        JSONObject first = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Render done").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        clock.addAndGet(10_000);
        JSONObject second = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Render done").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        check(second.getString("action").equals("duplicate") && second.getString("mergedInto").equals(first.getString("id")) && second.getInt("repeats") == 2,
                "Repeat inside the window merges into the first record");
        check(newest(rig).getString("id").equals(first.getString("id")) && newest(rig).getInt("repeats") == 2, "Merged record shows the repeat count");
        check(binding(rig, MAIN, "inject").getInt("buffered") == 1, "Duplicate is not delivered twice");
        clock.addAndGet(61_000);
        JSONObject third = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Render done").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        check(third.getString("action").equals("inject"), "After the window it is a new event");
        // Explicit dedupe keys win over the digest.
        rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Step 1").put("dedupeKey", "job-7")));
        JSONObject keyed = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Step 2").put("dedupeKey", "job-7")))
                .getJSONArray("results").getJSONObject(0);
        check(keyed.getString("action").equals("duplicate"), "Same dedupe key merges");
        rig.hub.configure(new JSONObject().put("dedupeWindowMs", 0));
        JSONObject off = rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Step 2").put("dedupeKey", "job-7")))
                .getJSONArray("results").getJSONObject(0);
        check(!off.getString("action").equals("duplicate"), "Window 0 turns dedupe off");
        rejects("AMBIENT_DEDUPE_KEY_INVALID", () -> rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "x").put("dedupeKey", "has space"))));
    }

    static void quietHours() throws Exception {
        Rig rig = rig();
        JSONObject rule = new JSONObject().put("id", "alpha").put("source", "wechat").put("channels", new JSONArray().put("Project Alpha")).put("mode", "wake_agent");
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", new JSONArray().put(rule))
                .put("quietHours", new JSONObject().put("start", "15:00").put("end", "17:00").put("timeZone", "Asia/Shanghai")));
        check(rig.hub.status().getBoolean("quietNow"), "16:00 is inside 15:00-17:00");
        phoneNotification(rig, "com.tencent.mm", "q1", "Project Alpha", "late message");
        JSONObject decision = newest(rig).getJSONObject("decision");
        check(decision.getString("action").equals("inject") && decision.getString("downgraded").equals("quiet_hours"), "Quiet hours turn a wake into silent context");
        rig.hub.configure(new JSONObject().put("rule", new JSONObject(rule.toString()).put("bypassQuietHours", true)));
        phoneNotification(rig, "com.tencent.mm", "q2", "Project Alpha", "really urgent");
        check(newest(rig).getJSONObject("decision").getString("action").equals("wake"), "bypassQuietHours still wakes");
        rig.hub.configure(new JSONObject().put("quietHours", new JSONObject().put("start", "15:00").put("end", "17:00").put("timeZone", "Asia/Shanghai").put("mode", "record"))
                .put("rule", new JSONObject(rule.toString()).put("mode", "inject_only")));
        phoneNotification(rig, "com.tencent.mm", "q3", "Project Alpha", "hold until morning");
        check(newest(rig).getJSONObject("decision").getString("action").equals("recorded"), "Quiet mode record holds even silent context");
        // Windows crossing midnight.
        JSONObject night = AmbientEventStore.config(new JSONObject().put("quietHours", new JSONObject().put("start", "23:00").put("end", "07:00")), AmbientEventStore.defaults());
        check(!rig.hub.quiet(night, T0), "16:00 is outside 23:00-07:00");
        check(rig.hub.quiet(night, T0 + 8 * 3_600_000L) && rig.hub.quiet(night, T0 + 14 * 3_600_000L) && !rig.hub.quiet(night, T0 + 15 * 3_600_000L),
                "00:00 and 06:00 inside, 07:00 outside");
        rejects("AMBIENT_QUIET_HOURS_INVALID", () -> rig.hub.configure(new JSONObject().put("quietHours", new JSONObject().put("start", "23:00").put("end", "23:00"))));
        rejects("AMBIENT_QUIET_HOURS_INVALID", () -> rig.hub.configure(new JSONObject().put("quietHours", new JSONObject().put("start", "25:00").put("end", "07:00"))));
        rejects("AMBIENT_QUIET_HOURS_INVALID", () -> rig.hub.configure(new JSONObject().put("quietHours", new JSONObject().put("start", "23:00").put("end", "07:00").put("timeZone", "Mars/Base"))));
        rejects("AMBIENT_QUIET_HOURS_INVALID", () -> rig.hub.configure(new JSONObject().put("quietHours", new JSONObject().put("start", "23:00").put("end", "07:00").put("mode", "wake_agent"))));
        rig.hub.configure(new JSONObject().put("quietHours", JSONObject.NULL));
        check(!rig.hub.status().getBoolean("quietNow"), "Quiet hours cleared");
    }

    static void wakeLimits() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("maxWakesPerHour", 2).put("wakeCooldownMs", 300_000)
                .put("dedupeWindowMs", 0).put("rules", new JSONArray().put(new JSONObject().put("id", "all-wechat").put("source", "wechat").put("mode", "wake_agent"))));
        phoneNotification(rig, "com.tencent.mm", "w1", "Group A", "one");
        check(newest(rig).getJSONObject("decision").getString("action").equals("wake"), "First wake");
        clock.addAndGet(1_000);
        phoneNotification(rig, "com.tencent.mm", "w2", "Group A", "two");
        JSONObject cooled = newest(rig).getJSONObject("decision");
        check(cooled.getString("action").equals("inject") && cooled.getString("downgraded").equals("wake_cooldown"), "Same channel inside the cooldown injects");
        phoneNotification(rig, "com.tencent.mm", "w3", "Group B", "three");
        check(newest(rig).getJSONObject("decision").getString("action").equals("wake"), "Other channel still wakes");
        phoneNotification(rig, "com.tencent.mm", "w4", "Group C", "four");
        JSONObject spent = newest(rig).getJSONObject("decision");
        check(spent.getString("action").equals("inject") && spent.getString("downgraded").equals("wake_budget"), "Hourly wake budget");
        check(rig.hub.status().getInt("wakesLastHour") == 2, "Two wakes counted");
        clock.addAndGet(3_600_000L);
        phoneNotification(rig, "com.tencent.mm", "w5", "Group C", "five");
        check(newest(rig).getJSONObject("decision").getString("action").equals("wake"), "Budget refills after an hour");
        rig.hub.configure(new JSONObject().put("maxWakesPerHour", 0));
        clock.addAndGet(600_000L);
        for (int i = 0; i < 30; i++) {
            phoneNotification(rig, "com.tencent.mm", "w6-" + i, "Group D" + i, "six " + i);
            JSONObject free = newest(rig).getJSONObject("decision");
            check(free.getString("action").equals("wake") && !free.has("downgraded"), "maxWakesPerHour 0 means no cap: wake " + i);
        }
        check(AmbientEventStore.defaults().getLong("maxWakesPerHour") == 0, "By default wakes per hour are not capped");
        HaiproWorkItemsTest.Memory legacy = new HaiproWorkItemsTest.Memory();
        legacy.saved = new JSONObject().put("version", AmbientEventStore.VERSION).put("revision", 3).put("bindings", new JSONObject())
                .put("config", AmbientEventStore.defaults().put("maxWakesPerHour", 6));
        check(new AmbientEventStore(legacy, clock::get).config().getLong("maxWakesPerHour") == 0, "A config saved with the old default 6/h is lifted to no cap");
        HaiproWorkItemsTest.Memory chosen = new HaiproWorkItemsTest.Memory();
        chosen.saved = new JSONObject().put("version", AmbientEventStore.VERSION).put("revision", 3).put("bindings", new JSONObject())
                .put(AmbientEventStore.UNCAPPED_WAKES, true).put("config", AmbientEventStore.defaults().put("maxWakesPerHour", 6));
        check(new AmbientEventStore(chosen, clock::get).config().getLong("maxWakesPerHour") == 6, "A cap the owner set after the migration is kept");
        check(AmbientEventStore.config(new JSONObject().put("maxWakesPerHour", 10_000), AmbientEventStore.defaults()).getLong("maxWakesPerHour") == 10_000,
                "An explicit optional cap has no ceiling");
        rig.hub.configure(new JSONObject().put("wakePermissionMode", "ask").put("wakeDebounceMs", 10_000));
        check(binding(rig, MAIN, "wake").getString("permissionMode").equals("ask") && binding(rig, MAIN, "wake").getLong("debounceMs") == 10_000,
                "Wake binding follows permission and debounce settings");
    }

    static void loopGuards() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("priorityThreshold", "low").put("defaultMode", "wake_agent"));
        int before = rig.hub.store.snapshot().size();
        // Taku's own notifications (including the reply a woken turn shows) never reach the hub.
        JSONObject self = phoneNotification(rig, "org.agentos.assistant", "s1", "TAKU", "Here is your summary");
        check(self.getBoolean("skipped") && rig.hub.store.snapshot().size() == before, "Taku's own notification is not perceived");
        // The hub's own deliveries are never fed back into it.
        rig.hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "Job done")));
        int after = rig.hub.store.snapshot().size();
        check(after == before + 1 && lastBusEvent(rig).getString("source").equals("ambient"), "One delivery, no echo");
        // Nobody but the broker can publish the ambient source, and agents cannot bind it.
        rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSources.publish(rig.bus, ProactiveEventSources.ASSISTANT_APP, ProactiveEventSources.AMBIENT,
                new JSONObject(), clock.get()));
        rejects("EVENT_SOURCE_RESERVED", () -> rig.bus.publish(ProactiveEventBus.Producer.system(), "ambient", "wake", "x", new JSONObject()));
        rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> rig.bus.setBinding(ProactiveEventBus.Caller.agent(OTHER),
                new JSONObject().put("source", "ambient").put("matchKey", "*").put("cadence", "silent_buffer")));
        rejects("EVENT_FIELD_INVALID", () -> AmbientEventHub.normalizeDelivery(new JSONObject().put("ambientId", "x").put("mode", "wake_agent")));
        // A sink failure never breaks the producer.
        ProactiveEventSources.ambientSink = (source, key, payload, now) -> { throw new IllegalStateException("boom"); };
        JSONObject ok = phoneNotification(rig, "com.example.shop", "s2", "Order", "shipped");
        check(ok.has("deliveries"), "Producer still publishes when the hub throws");
        ProactiveEventSources.ambientSink = rig.hub::observeBus;
        // Without a bus the hub records and says why.
        AmbientEventHub detached = new AmbientEventHub(new AmbientEventStore(new HaiproWorkItemsTest.Memory(), clock::get), null, ZONE);
        detached.configure(new JSONObject().put("targetThreadId", MAIN));
        JSONObject decision = detached.ingest(new JSONObject().put("event", new JSONObject().put("source", "task").put("title", "x").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        check(decision.getString("action").equals("recorded") && decision.getString("undelivered").equals("bus_unavailable"), "No bus: recorded");
    }

    static void remoteIntake() throws Exception {
        Rig rig = rig();
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge bridge = new RemoteNodeBridge(HaiproRemoteBridgeTest::config, HaiproRemoteBridgeTest.ENV::get, new HaiproWorkItemsTest.Memory(),
                new HaiproRemoteBridgeTest.FakeNode(), clock::get, items);
        RemoteNodeBridge.Publisher publisher = (source, fields) -> ProactiveEventSources.publish(rig.bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), bridge, publisher);
        rejects("AMBIENT_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "ambient/recent")));
        control.attachAmbient(rig.hub);
        control.control(new JSONObject().put("action", "ambient/config").put("targetThreadId", MAIN).put("rules", new JSONArray()
                .put(new JSONObject().put("id", "mac-quota").put("source", "quota").put("origin", "node:*").put("mode", "wake_agent"))));
        JSONObject event = new JSONObject().put("eventId", "evt-amb-00000001").put("kind", "event").put("topic", "ambient.event").put("node", "mac-mini")
                .put("summary", "Subscription quota alert")
                .put("data", new JSONObject().put("source", "quota").put("category", "subscription").put("title", "Model quota at 90%")
                        .put("priority", "high").put("metadata", new JSONObject().put("percent", 90)));
        JSONObject accepted = control.control(HaiproRemoteBridgeTest.signed("mac-mini", event, clock.get()).put("action", "remote/ingest"));
        check(accepted.getBoolean("accepted"), "Signed node event accepted");
        JSONObject perceived = newest(rig);
        check(perceived.getString("source").equals("quota") && perceived.getString("origin").equals("node:mac-mini")
                && perceived.getString("summary").equals("Subscription quota alert") && perceived.getString("dedupeKey").equals("node:mac-mini:evt-amb-00000001"),
                "Mac ambient.event -> standard event tagged with its node");
        check(perceived.getJSONObject("decision").getString("action").equals("wake") && lastBusEvent(rig).getJSONObject("payload").getString("tag").equals("[感知·配额]"),
                "Mac event woke the single chat with its tag");
        int count = rig.hub.store.snapshot().size();
        JSONObject replay = control.control(HaiproRemoteBridgeTest.signed("mac-mini", event, clock.get()).put("action", "remote/ingest"));
        check(replay.getBoolean("duplicate") && rig.hub.store.snapshot().size() == count, "Replayed node event never reaches the hub twice");
        JSONObject forged = HaiproRemoteBridgeTest.signed("mac-mini", new JSONObject(event.toString()).put("eventId", "evt-amb-00000002"), clock.get())
                .put("signature", "v1=" + "0".repeat(64));
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(forged.put("action", "remote/ingest")));
        check(rig.hub.store.snapshot().size() == count, "Forged node event is not perceived");
        // Other topics stay on remote_bridge only; a node cannot impersonate the hub's own source.
        control.control(HaiproRemoteBridgeTest.signed("mac-mini", new JSONObject().put("eventId", "evt-other-00000003").put("kind", "event").put("topic", "backup.done")
                .put("summary", "nightly backup"), clock.get()).put("action", "remote/ingest"));
        check(rig.hub.store.snapshot().size() == count, "Non-ambient topics are not perception");
        control.control(HaiproRemoteBridgeTest.signed("mac-mini", new JSONObject().put("eventId", "evt-amb-00000004").put("kind", "event").put("topic", "ambient.event")
                .put("data", new JSONObject().put("source", "ambient").put("title", "loop")), clock.get()).put("action", "remote/ingest"));
        check(rig.hub.store.snapshot().size() == count, "A node event claiming the ambient source is refused");
        // Fields from a newer node version are dropped, not fatal.
        control.control(HaiproRemoteBridgeTest.signed("mac-mini", new JSONObject().put("eventId", "evt-amb-00000006").put("kind", "event").put("topic", "ambient.event")
                .put("data", new JSONObject().put("source", "lark").put("title", "Mac Lark: review requested").put("futureField", 1)), clock.get()).put("action", "remote/ingest"));
        check(newest(rig).getString("source").equals("lark") && newest(rig).getString("origin").equals("node:mac-mini"), "Unknown node fields ignored");
        // Default source for node events without one.
        control.control(HaiproRemoteBridgeTest.signed("mac-mini", new JSONObject().put("eventId", "evt-amb-00000005").put("kind", "event").put("topic", "ambient.event")
                .put("summary", "Render job finished"), clock.get()).put("action", "remote/ingest"));
        check(newest(rig).getString("source").equals("mac_bridge"), "Node events default to mac_bridge");
    }

    static void rpcSurface() throws Exception {
        Rig rig = rig();
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge bridge = new RemoteNodeBridge(HaiproRemoteBridgeTest::config, HaiproRemoteBridgeTest.ENV::get, new HaiproWorkItemsTest.Memory(),
                new HaiproRemoteBridgeTest.FakeNode(), clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), bridge, null);
        control.attachAmbient(rig.hub);
        JSONObject read = control.control(new JSONObject().put("action", "ambient/config"));
        check(read.getString("schema").equals(AmbientEventHub.SCHEMA) && read.getJSONObject("config").getString("defaultMode").equals("inject_only")
                && read.getJSONObject("config").getString("priorityThreshold").equals("high") && read.getLong("revision") == 1, "Defaults");
        // One rule at a time, as the agent does from natural language.
        JSONObject added = control.control(new JSONObject().put("action", "ambient/config").put("expectedRevision", 1)
                .put("rule", new JSONObject().put("id", "group-a").put("source", "wechat").put("channels", new JSONArray().put("Group A")).put("mode", "wake_agent")));
        check(added.getLong("revision") == 2 && added.getJSONObject("config").getJSONArray("rules").length() == 1, "rule upsert");
        control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "first").put("source", "sms").put("mode", "record")).put("position", 0));
        check(control.control(new JSONObject().put("action", "ambient/config")).getJSONObject("config").getJSONArray("rules").getJSONObject(0).getString("id").equals("first"),
                "position inserts at the front");
        rejects("AMBIENT_CONFIG_STALE", () -> control.control(new JSONObject().put("action", "ambient/config").put("expectedRevision", 1).put("enabled", true)));
        control.control(new JSONObject().put("action", "ambient/config").put("deleteRule", "first"));
        check(control.control(new JSONObject().put("action", "ambient/config")).getJSONObject("config").getJSONArray("rules").length() == 1, "deleteRule");
        rejects("AMBIENT_RULE_NOT_FOUND", () -> control.control(new JSONObject().put("action", "ambient/config").put("deleteRule", "first")));
        rejects("AMBIENT_RULES_CONFLICT", () -> control.control(new JSONObject().put("action", "ambient/config").put("deleteRule", "group-a").put("rules", new JSONArray())));
        rejects("AMBIENT_RULE_EMPTY", () -> control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "x").put("mode", "record"))));
        rejects("AMBIENT_RULE_ID_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "Bad Id").put("source", "sms").put("mode", "record"))));
        rejects("AMBIENT_MODE_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "x").put("source", "sms").put("mode", "shout"))));
        rejects("AMBIENT_RULE_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "x").put("senders", new JSONArray().put("*")).put("mode", "record"))));
        rejects("AMBIENT_RULE_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("rule", new JSONObject().put("id", "x").put("source", "sms").put("mode", "record").put("regex", ".*"))));
        rejects("AMBIENT_RULE_DUPLICATE", () -> control.control(new JSONObject().put("action", "ambient/config").put("rules", new JSONArray()
                .put(new JSONObject().put("id", "x").put("source", "sms").put("mode", "record")).put(new JSONObject().put("id", "x").put("source", "call").put("mode", "record")))));
        JSONArray many = new JSONArray();
        JSONArray senders = new JSONArray();
        for (int i = 0; i < 100; i++) senders.put("sender" + i);
        for (int i = 0; i < 300; i++) many.put(new JSONObject().put("id", "r" + i).put("source", "sms").put("senders", senders).put("mode", "record"));
        check(AmbientEventStore.rules(many).length() == 300, "No cap on how many rules there are or how long a rule's lists get");
        rejects("AMBIENT_RULES_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("rules", "not a list")));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "ambient/config").put("secret", "x")));
        rejects("AMBIENT_MODE_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("defaultMode", "drop")));
        rejects("AMBIENT_FIELD_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("maxWakesPerHour", -1)));
        rejects("AMBIENT_FIELD_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("maxWakesPerHour", 1.5)));
        rejects("AMBIENT_PACKAGE_SOURCES_INVALID", () -> control.control(new JSONObject().put("action", "ambient/config").put("packageSources", new JSONObject().put("org.agentos.assistant", "self"))));
        // ingest + recent through the router.
        control.control(new JSONObject().put("action", "ambient/ingest").put("events", new JSONArray()
                .put(new JSONObject().put("source", "battery").put("title", "Battery 15%").put("priority", "high"))
                .put(new JSONObject().put("source", "network").put("title", "Wi-Fi lost").put("priority", "low"))));
        JSONObject recent = control.control(new JSONObject().put("action", "ambient/recent").put("limit", 5));
        check(recent.getJSONArray("events").length() == 2 && recent.getJSONArray("events").getJSONObject(0).getString("source").equals("network"), "Newest first");
        check(control.control(new JSONObject().put("action", "ambient/recent").put("source", "battery")).getJSONArray("events").length() == 1, "Filter by source");
        rejects("AMBIENT_LIMIT_INVALID", () -> control.control(new JSONObject().put("action", "ambient/recent").put("limit", 0)));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "ambient/recent").put("threadId", MAIN)));
        JSONObject follow = control.control(new JSONObject().put("action", "ambient/main-thread").put("threadId", MAIN));
        check(follow.getBoolean("applied") && binding(rig, MAIN, "wake") != null, "Assistant's main-thread report sets the target");
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "ambient/delete-everything")));
        check(HaiproControl.ACTIONS.containsAll(java.util.Set.of("ambient/config", "ambient/ingest", "ambient/recent", "ambient/main-thread")), "Actions registered");
        String skill = Files.readString(java.nio.file.Path.of("system/assistant/assets/skills/haipro-personal-workflow/SKILL.md"));
        for (String action : new String[]{"ambient/config", "ambient/ingest", "ambient/recent", "quietHours", "wake_agent", "inject_only"})
            check(skill.contains(action), "Built-in skill documents " + action);
    }

    static void persistence(File root) throws Exception {
        clock.set(T0);
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        HaiproStateFile file = new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION);
        AmbientEventHub hub = new AmbientEventHub(new AmbientEventStore(file, clock::get), bus, ZONE);
        hub.configure(new JSONObject().put("targetThreadId", MAIN).put("quietHours", new JSONObject().put("start", "23:00").put("end", "07:00"))
                .put("rule", new JSONObject().put("id", "group-a").put("source", "wechat").put("channels", new JSONArray().put("Group A")).put("mode", "wake_agent")));
        hub.ingest(new JSONObject().put("event", new JSONObject().put("source", "wechat").put("channel", "Group A").put("title", "Group A").put("summary", "private words")));
        String wakeId = hub.store.bindings().getString("wake");
        String onDisk = new String(Files.readAllBytes(file.file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        check(!onDisk.contains("private words"), "Event content never reaches the config file");
        AmbientEventHub reopened = new AmbientEventHub(new AmbientEventStore(new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION), clock::get), bus, ZONE);
        JSONObject config = reopened.status().getJSONObject("config");
        check(config.getString("targetThreadId").equals(MAIN) && config.getJSONArray("rules").getJSONObject(0).getString("id").equals("group-a")
                && config.getJSONObject("quietHours").getString("start").equals("23:00"), "Config survives a restart");
        check(reopened.store.bindings().getString("wake").equals(wakeId), "Binding IDs survive a restart");
        reopened.syncBindings();
        check(reopened.store.bindings().getString("wake").equals(wakeId), "Restart reuses the live bindings");
        check(reopened.recent(new JSONObject()).getJSONArray("events").length() == 0, "Recent events are memory-only");
        check(Long.parseLong(reopened.store.nextId().substring(4)) > Long.parseLong(hub.store.nextId().substring(4)) - 1_000, "IDs keep increasing across restarts");
        java.nio.file.Files.writeString(file.file.toPath(), "{broken");
        AmbientEventHub fresh = new AmbientEventHub(new AmbientEventStore(new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION), clock::get), bus, ZONE);
        check(fresh.status().getJSONObject("config").getString("targetThreadId").isEmpty(), "Damaged file is preserved aside and the hub starts with defaults");
        File[] preserved = root.listFiles((dir, name) -> name.startsWith("ambient.invalid-"));
        check(preserved != null && preserved.length == 1, "Damaged file kept for inspection");
    }

    /** The broker binds TAKU's recorded conversation at start, instead of waiting for the owner to switch chats. */
    static void mainThreadAtStart(File parent) throws Exception {
        clock.set(T0);
        File root = new File(parent, "start");
        check(root.mkdirs(), "Scratch directory");
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        AmbientEventHub hub = new AmbientEventHub(new AmbientEventStore(new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION), clock::get), bus, ZONE);
        check(!hub.adoptMainThread() && hub.status().isNull("mainThread"), "Nothing reported, nothing to bind");
        // Reported while the hub was not following: recorded, not applied.
        hub.configure(new JSONObject().put("followMainThread", false));
        check(!hub.mainThread(new JSONObject().put("threadId", MAIN)).getBoolean("applied"), "Report ignored while not following");
        check(hub.status().getString("mainThread").equals(MAIN) && hub.status().getJSONObject("config").getString("targetThreadId").isEmpty(),
                "Report is still recorded");
        // Turning following back on binds it at once.
        JSONObject on = hub.configure(new JSONObject().put("followMainThread", true));
        check(on.getJSONObject("config").getString("targetThreadId").equals(MAIN) && binding(new Rig(bus, hub, null), MAIN, "wake") != null,
                "Following again binds the recorded main conversation");
        // An explicit empty target is the owner's choice and stays empty.
        hub.configure(new JSONObject().put("targetThreadId", ""));
        check(hub.status().getJSONObject("config").getString("targetThreadId").isEmpty(), "Owner-cleared target is not refilled by the same call");
        // Restart with an empty target: the recorded main conversation is bound before any new report.
        AmbientEventHub restarted = new AmbientEventHub(new AmbientEventStore(new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION), clock::get), bus, ZONE);
        check(restarted.status().getString("mainThread").equals(MAIN), "Recorded main conversation survives a restart");
        check(restarted.adoptMainThread(), "Empty target at start adopts it");
        restarted.syncBindings();
        Rig after = new Rig(bus, restarted, null);
        check(restarted.status().getBoolean("delivering") && binding(after, MAIN, "wake") != null && binding(after, MAIN, "inject") != null,
                "Bindings land on the main conversation at start");
        check(!restarted.adoptMainThread(), "A set target is never replaced at start");
        JSONObject delivered = restarted.ingest(new JSONObject().put("event", new JSONObject().put("source", "quota").put("title", "Quota 95%").put("priority", "urgent")))
                .getJSONArray("results").getJSONObject(0);
        check(delivered.getString("action").equals("inject"), "Perception reaches the main conversation after a restart");
        // A recorded "" (TAKU started afresh) binds nothing; a non-follower is left alone.
        restarted.mainThread(new JSONObject().put("threadId", ""));
        check(!restarted.adoptMainThread() && restarted.status().getString("mainThread").isEmpty(), "Empty main conversation binds nothing");
        restarted.configure(new JSONObject().put("followMainThread", false));
        restarted.mainThread(new JSONObject().put("threadId", OTHER));
        check(!restarted.adoptMainThread(), "Not following: start leaves the target alone");
        String onDisk = Files.readString(new File(root, "ambient.json").toPath());
        check(onDisk.contains(OTHER), "Report persisted");
        java.nio.file.Files.writeString(new File(root, "ambient.json").toPath(), onDisk.replace("\"" + OTHER + "\"", "\"bogus\""));
        AmbientEventHub corrupt = new AmbientEventHub(new AmbientEventStore(new HaiproStateFile(root, "ambient", AmbientEventStore.VERSION), clock::get), bus, ZONE);
        check(corrupt.status().isNull("mainThread"), "A damaged report is forgotten, not fatal");
    }
}
