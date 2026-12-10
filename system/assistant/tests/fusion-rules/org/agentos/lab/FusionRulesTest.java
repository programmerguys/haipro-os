// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-5 host test: {@link FusionPageActions} and {@link FusionRulesView} over the real perception hub and event
 * bus. Every name below is a placeholder; no real chat or contact appears here.
 */
public final class FusionRulesTest {
    private static int checks;
    static final String MAIN = "aaaaaaaa-0000-4000-8000-0000000000a1";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** 2027-01-15 16:00 in Asia/Shanghai. */
    static final long T0 = 1_800_000_000_000L;
    static final long MINUTE = 60_000L, HOUR = 3_600_000L;
    static final AtomicLong clock = new AtomicLong(T0);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    /** A state file in memory: what survives a broker restart. */
    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject held;
        int saves;
        @Override public JSONObject load() throws Exception { return held == null ? null : new JSONObject(held.toString()); }
        @Override public void save(JSONObject state) throws Exception { held = new JSONObject(state.toString()); saves++; }
    }

    record Rig(AmbientEventHub hub, Memory hubState, Memory tally, FusionRulesView view, FusionPageActions page) {
        JSONObject get() throws Exception { return page.control("fusion/rules/get", new JSONObject(), null); }
        JSONObject set(JSONObject spec) throws Exception { return page.control("fusion/rules/set", spec, null); }
        JSONObject config() throws Exception { return hub.status().getJSONObject("config"); }
    }

    /** A hub on a fresh bus (as the broker installs it) with the page's group over it. */
    static Rig rig(Memory hubState, Memory tally) throws Exception {
        ProactiveEventBus bus = new ProactiveEventBus(new Memory(), clock::get, ZONE);
        AmbientEventHub hub = new AmbientEventHub(new AmbientEventStore(hubState, clock::get), bus, ZONE);
        FusionRulesView view = new FusionRulesView(tally, () -> FusionRulesView.over(hub), clock::get, ZONE);
        return new Rig(hub, hubState, tally, view, new FusionPageActions(view, false));
    }

    static Rig rig() throws Exception {
        clock.set(T0);
        return rig(new Memory(), new Memory());
    }

    static JSONArray rules() throws Exception {
        return new JSONArray()
                .put(new JSONObject().put("id", "boss").put("label", "老板 @ 我").put("source", "lark").put("senders", new JSONArray().put("老板")).put("mode", "wake_agent"))
                .put(new JSONObject().put("id", "family").put("label", "家人群 @ 我").put("source", "wechat").put("channels", new JSONArray().put("家人群"))
                        .put("keywords", new JSONArray().put("@我")).put("mode", "wake_agent").put("bypassQuietHours", true))
                .put(new JSONObject().put("id", "promo").put("source", "sms").put("keywords", new JSONArray().put("优惠")).put("mode", "drop"));
    }

    static JSONObject event(String source, String sender, String channel, String summary, String priority) throws Exception {
        return new JSONObject().put("source", source).put("sender", sender).put("channel", channel).put("title", sender).put("summary", summary).put("priority", priority);
    }

    static JSONObject ingest(Rig rig, JSONObject event) throws Exception {
        return rig.hub.ingest(new JSONObject().put("event", event)).getJSONArray("results").getJSONObject(0);
    }

    /** Key order is not part of a configuration: compare canonically. */
    static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject object) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) { String key = it.next(); sorted.put(key, canonical(object.get(key))); }
            StringBuilder out = new StringBuilder("{");
            for (var entry : sorted.entrySet()) out.append(JSONObject.quote(entry.getKey())).append(':').append(entry.getValue()).append(',');
            return out.append('}').toString();
        }
        if (value instanceof JSONArray array) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) out.append(canonical(array.get(i))).append(',');
            return out.append(']').toString();
        }
        return value instanceof String text ? JSONObject.quote(text) : String.valueOf(value);
    }

    static int[] today(Rig rig) throws Exception {
        JSONObject today = rig.get().getJSONObject("today");
        return new int[]{today.getInt("released"), today.getInt("silenced")};
    }

    static void counts(Rig rig, int released, int silenced, String reason) throws Exception {
        int[] got = today(rig);
        check(got[0] == released && got[1] == silenced, reason + ": expected " + released + " / " + silenced + " but got " + got[0] + " / " + got[1]);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("fusion-rules").toFile();
        try {
            presets();
            ruleSwitch();
            shape();
            countsToday();
            restart();
            newDay();
            turnover();
            ledger();
            reportedByTheNotch();
            noHub();
            arguments();
            family(root);
        } finally {
            FusionActions.resetForTest();
            deleteTree(root);
        }
        System.out.println("FusionRulesTest: " + checks + " checks passed");
    }

    /** A preset written through the page gives exactly the configuration a hand-written ambient/config call gives. */
    static void presets() throws Exception {
        check(FusionRulesView.PRESETS.size() == 3 && List.copyOf(FusionRulesView.PRESETS.keySet()).equals(List.of("silent", "context", "wake")), "Three presets, in order");
        Rig fresh = rig();
        check(fresh.get().getJSONObject("rest").getString("preset").equals("context"), "The hub's shipped default is the middle preset");
        for (var preset : FusionRulesView.PRESETS.entrySet()) {
            Rig page = rig(), hand = rig();
            for (Rig r : new Rig[]{page, hand}) r.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
            long before = page.hub.status().getLong("revision");
            JSONObject answer = page.set(new JSONObject().put("rest", preset.getKey()));
            hand.hub.configure(new JSONObject().put("defaultMode", preset.getValue()[0]).put("priorityThreshold", preset.getValue()[1]));
            check(canonical(page.config()).equals(canonical(hand.config())), preset.getKey() + ": same configuration as the hand-written call");
            check(page.hub.status().getLong("revision") == before + 1 && hand.hub.status().getLong("revision") == before + 1, preset.getKey() + ": one write");
            JSONObject rest = answer.getJSONObject("rest");
            check(rest.getString("preset").equals(preset.getKey()) && rest.getString("defaultMode").equals(preset.getValue()[0])
                    && rest.getString("priorityThreshold").equals(preset.getValue()[1]), preset.getKey() + ": read back as itself");
            check(answer.getLong("revision") == before + 1, "The answer carries the new revision");
            check(canonical(page.config().getJSONArray("rules")).equals(canonical(hand.config().getJSONArray("rules"))) && page.config().getJSONArray("rules").length() == 3,
                    preset.getKey() + ": the rules are untouched");
            check(FusionRulesView.presetOf(preset.getValue()[0], preset.getValue()[1]).equals(preset.getKey()), "Round trip");
        }
        // A pair no preset names is the owner's own and is not renamed.
        Rig custom = rig();
        custom.hub.configure(new JSONObject().put("defaultMode", "record").put("priorityThreshold", "low"));
        check(custom.get().getJSONObject("rest").getString("preset").equals("custom"), "Another pair reads as custom");
        check(custom.set(new JSONObject().put("rest", "wake")).getJSONObject("rest").getString("preset").equals("wake"), "A preset can replace a custom pair");
        rejects(FusionActions.INVALID, () -> custom.set(new JSONObject().put("rest", "custom")));
        rejects(FusionActions.INVALID, () -> custom.set(new JSONObject().put("rest", "loud")));
    }

    /** Switching a rule changes that rule's switch and nothing else. */
    static void ruleSwitch() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        String before = canonical(rig.config());
        JSONObject answer = rig.set(new JSONObject().put("rule", "family").put("enabled", false));
        JSONArray stored = rig.config().getJSONArray("rules");
        check(stored.length() == 3 && stored.getJSONObject(0).getString("id").equals("boss") && stored.getJSONObject(1).getString("id").equals("family")
                && stored.getJSONObject(2).getString("id").equals("promo"), "Order kept");
        check(!stored.getJSONObject(1).getBoolean("enabled") && stored.getJSONObject(0).getBoolean("enabled") && stored.getJSONObject(2).getBoolean("enabled"), "Only that switch");
        JSONObject family = stored.getJSONObject(1);
        check(family.getString("label").equals("家人群 @ 我") && family.getString("mode").equals("wake_agent") && family.getBoolean("bypassQuietHours")
                && family.getJSONArray("channels").getString(0).equals("家人群") && family.getJSONArray("keywords").getString(0).equals("@我"), "Every other field kept");
        check(!answer.getJSONArray("rules").getJSONObject(1).getBoolean("enabled"), "The answer shows it off");
        rig.set(new JSONObject().put("rule", "family").put("enabled", true));
        check(canonical(rig.config()).equals(before), "On again: the configuration is what it was");
        rejects(FusionRulesView.RULE_NOT_FOUND, () -> rig.set(new JSONObject().put("rule", "nobody").put("enabled", false)));
        // A change made on a stale read is refused by the hub, and nothing changes.
        long revision = rig.get().getLong("revision");
        rig.hub.configure(new JSONObject().put("wakeCooldownMs", 1_000));
        String held = canonical(rig.config());
        rejects("AMBIENT_CONFIG_STALE", () -> rig.set(new JSONObject().put("rule", "boss").put("enabled", false).put("expectedRevision", revision)));
        rejects("AMBIENT_CONFIG_STALE", () -> rig.set(new JSONObject().put("rest", "silent").put("expectedRevision", revision)));
        check(canonical(rig.config()).equals(held), "A refused change changes nothing");
        long current = rig.get().getLong("revision");
        check(!rig.set(new JSONObject().put("rule", "boss").put("enabled", false).put("expectedRevision", current)).getJSONArray("rules").getJSONObject(0).getBoolean("enabled"),
                "The current revision is accepted");
    }

    /** What fusion/rules/get answers, field by field. */
    static void shape() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        JSONObject got = rig.get();
        check(got.getString("schema").equals("haipro.fusion-rules/1") && got.getBoolean("available"), "Schema and availability");
        JSONObject boss = got.getJSONArray("rules").getJSONObject(0), promo = got.getJSONArray("rules").getJSONObject(2);
        check(boss.getString("id").equals("boss") && boss.getString("label").equals("老板 @ 我") && boss.getBoolean("enabled") && boss.getString("mode").equals("wake_agent"), "A rule row");
        check(boss.getString("match").equals("飞书 · 老板"), "Its criteria in one line, the source by its tag: " + boss.getString("match"));
        check(got.getJSONArray("rules").getJSONObject(1).getString("match").equals("微信 · 家人群 · \"@我\""), "Channels and keywords");
        check(promo.getString("label").equals("promo") && promo.getString("mode").equals("drop") && promo.getString("match").equals("短信 · \"优惠\""), "A rule without a label shows its id");
        check(boss.length() == 5, "A row carries nothing else");
        JSONObject today = got.getJSONObject("today");
        check(today.getString("day").equals("2027-01-15") && today.getInt("released") == 0 && today.getInt("silenced") == 0 && today.isNull("notch")
                && today.getJSONObject("ambient").getInt("released") == 0, "Today starts at zero, in the phone's own day");
        // Without the notch: the shipped defaults, read-only, and said to be the default.
        check(got.getJSONObject("budget").getInt("hourLimit") == 2 && !got.getJSONObject("budget").getBoolean("writable")
                && got.getJSONObject("budget").getString("source").equals("default"), "The built-in hourly budget");
        check(FusionRulesView.builtinHourLimit() == 2 && FusionRulesView.builtinLongTaskAfterMs() == 20_000, "Read from the built-in policy tables");
        JSONObject longTasks = got.getJSONObject("longTasks");
        check(longTasks.getBoolean("enabled") && !longTasks.getBoolean("writable") && longTasks.getLong("afterMs") == 20_000, "Long tasks: on, 20 s, read-only");
        check(!got.getJSONObject("wakeWord").getBoolean("enabled") && !got.getJSONObject("wakeWord").getBoolean("writable"), "No wake word in this build");
        // A long criteria line is cut at 120 code points, never mid-character.
        JSONObject wide = new JSONObject().put("id", "wide").put("mode", "record").put("source", "wechat")
                .put("senders", new JSONArray().put("群".repeat(100)).put("😀".repeat(40)));
        String match = FusionRulesView.match(AmbientEventStore.rule(wide));
        check(match.codePointCount(0, match.length()) == 120 && !Character.isHighSurrogate(match.charAt(match.length() - 1)), "Cut by code points");
    }

    /** What is counted, once each, and what is not. */
    static void countsToday() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        check(ingest(rig, event("lark", "老板", "项目群", "@我 周五前给初稿", "normal")).getString("action").equals("wake"), "A wake rule wakes");
        check(ingest(rig, event("wechat", "妈妈", "家人群", "@我 周末回家吗", "normal")).getString("action").equals("wake"), "The second wake rule");
        check(ingest(rig, event("sms", "10690000", "10690000", "优惠 今日五折", "low")).getString("action").equals("muted"), "A drop rule mutes");
        for (int i = 0; i < 3; i++) check(ingest(rig, event("notification", "某应用", "channel-" + i, "更新 " + i, "normal")).getString("action").equals("recorded"), "No rule: recorded");
        check(ingest(rig, event("notification", "日历", "日历", "十分钟后开会", "high")).getString("action").equals("inject"), "High priority rides along silently");
        counts(rig, 2, 5, "Two wakes; a mute, three records and one silent context");
        counts(rig, 2, 5, "Reading again counts nothing twice");
        // A wake the hub held back (same channel inside the cooldown) did not interrupt: it is kept quiet.
        clock.addAndGet(MINUTE);
        JSONObject held = ingest(rig, event("lark", "老板", "项目群", "@我 另外还有一件事", "normal"));
        check(held.getString("action").equals("inject") && held.getString("downgraded").equals("wake_cooldown"), "Inside the cooldown a wake is downgraded");
        counts(rig, 2, 6, "A downgraded wake counts as kept quiet");
        // Not counted: a repeat the hub merged, a delegated task's result, an event from a source that is switched off.
        check(ingest(rig, event("lark", "老板", "项目群", "@我 另外还有一件事", "normal")).getString("action").equals("duplicate"), "A repeat is merged");
        rig.hub.deliverTaskResult(new JSONObject().put("source", "task").put("sender", "Mac mini").put("channel", "dg_1").put("title", "修好 3 个测试").put("summary", "done"));
        rig.hub.configure(new JSONObject().put("sources", new JSONObject().put("telegram", false)));
        check(ingest(rig, event("telegram", "someone", "chat", "hello", "urgent")).getString("action").equals("ignored"), "A source that is off is ignored");
        counts(rig, 2, 6, "Repeats, delegated results and ignored events are not counted");
        JSONObject today = rig.get().getJSONObject("today");
        check(today.getJSONObject("ambient").getInt("released") == 2 && today.getJSONObject("ambient").getInt("silenced") == 6, "The hub's share");

        // fusion/rules/recent: which rule let each one through, without any of the content.
        JSONObject recent = rig.page.control("fusion/rules/recent", new JSONObject().put("kind", "released"), null);
        JSONArray events = recent.getJSONArray("events");
        check(events.length() == 2 && recent.getString("day").equals("2027-01-15"), "Two let through today");
        JSONObject newest = events.getJSONObject(0);
        check(newest.getString("ruleId").equals("family") && newest.getString("ruleLabel").equals("家人群 @ 我") && newest.getString("tag").equals("微信")
                && newest.getString("sender").equals("妈妈") && newest.getString("action").equals("wake") && newest.getString("kind").equals("released"), "Newest first, with its rule");
        check(!newest.has("summary") && !newest.has("title") && !recent.toString().contains("周末回家吗"), "No message text leaves the hub through this call");
        JSONArray quiet = rig.page.control("fusion/rules/recent", new JSONObject().put("kind", "silenced").put("limit", 3), null).getJSONArray("events");
        check(quiet.length() == 3 && quiet.getJSONObject(0).getString("downgraded").equals("wake_cooldown") && quiet.getJSONObject(0).getString("ruleId").equals("boss"),
                "Kept quiet, newest first, limited");
        check(rig.page.control("fusion/rules/recent", new JSONObject(), null).getJSONArray("events").length() == 8, "Both kinds without a filter");
    }

    /** The hub forgets its record on a restart; today's counts do not. */
    static void restart() throws Exception {
        Rig first = rig();
        first.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        ingest(first, event("lark", "老板", "项目群", "@我 周五前给初稿", "normal"));
        ingest(first, event("notification", "某应用", "channel", "更新", "normal"));
        counts(first, 1, 1, "Before the restart");
        check(first.tally.saves >= 1 && !first.tally.held.toString().contains("周五") && !first.tally.held.toString().contains("老板"), "The tally file holds no event content");
        clock.addAndGet(10 * MINUTE);
        Rig second = rig(first.hubState, first.tally);
        check(second.hub.recent(new JSONObject()).getJSONArray("events").length() == 0, "The new hub remembers nothing");
        counts(second, 1, 1, "Today's counts survive the restart");
        check(second.config().getJSONArray("rules").length() == 3, "And the rules were the hub's to keep");
        ingest(second, event("wechat", "妈妈", "家人群", "@我 周末回家吗", "normal"));
        counts(second, 2, 1, "New events add to them");
        // A damaged tally file is started again rather than trusted.
        Memory damaged = new Memory();
        damaged.held = new JSONObject().put("version", 99).put("tally", new JSONObject().put("day", "2027-01-15").put("released", 40).put("silenced", 40));
        counts(rig(new Memory(), damaged), 0, 0, "Another version's tally is not read");
    }

    /** A new local day starts both counts at zero, and yesterday's events stay yesterday's. */
    static void newDay() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        clock.set(T0 + 7 * HOUR + 59 * MINUTE); // 23:59 on the 15th in Shanghai
        ingest(rig, event("lark", "老板", "项目群", "@我 睡前看一眼", "normal"));
        ingest(rig, event("notification", "某应用", "channel", "深夜更新", "normal"));
        counts(rig, 1, 1, "Late on the 15th");
        clock.addAndGet(2 * MINUTE); // 00:01 on the 16th
        JSONObject today = rig.get().getJSONObject("today");
        check(today.getString("day").equals("2027-01-16") && today.getInt("released") == 0 && today.getInt("silenced") == 0, "Midnight clears both counts");
        check(rig.hub.recent(new JSONObject()).getJSONArray("events").length() == 2, "Yesterday's two are still in the hub's record, and not counted today");
        check(rig.page.control("fusion/rules/recent", new JSONObject(), null).getJSONArray("events").length() == 0, "Nor listed as today's");
        clock.addAndGet(10 * MINUTE);
        ingest(rig, event("wechat", "妈妈", "家人群", "@我 早", "normal"));
        counts(rig, 1, 0, "The new day counts its own");
        // The day is the phone's local day, not UTC's: 16:00 UTC on the 15th is already the 16th in Shanghai.
        check(rig.view.day(T0 + 8 * HOUR).equals("2027-01-16") && rig.view.day(T0 + 8 * HOUR - 1).equals("2027-01-15"), "Local midnight");
        // A clock set back does not count anything twice.
        clock.addAndGet(-5 * MINUTE);
        counts(rig, 1, 0, "The clock went back: nothing recounted");
    }

    /** The hub's record holds 200 events; counting once a minute keeps up with more than that in a day. */
    static void turnover() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("dedupeWindowMs", 0));
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 150; i++) {
                clock.addAndGet(7);
                ingest(rig, event("notification", "某应用", "channel", "第 " + round + " 轮第 " + i + " 条", "normal"));
            }
            rig.view.tally(); // the group's timer
        }
        check(rig.hub.recent(new JSONObject().put("limit", 200)).getJSONArray("events").length() == 200, "The hub kept only its newest 200");
        counts(rig, 0, 450, "All 450 were counted, each once");
        // Several events in the same millisecond are each counted, and none twice.
        Rig burst = rig();
        burst.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("dedupeWindowMs", 0));
        for (int i = 0; i < 5; i++) ingest(burst, event("notification", "某应用", "channel", "同一毫秒 " + i, "normal"));
        counts(burst, 0, 5, "Same-millisecond events");
        ingest(burst, event("notification", "某应用", "channel", "同一毫秒 再一条", "normal"));
        counts(burst, 0, 6, "One more in that millisecond is counted, the five before it are not recounted");
    }

    /** The notch's two settings go to the ledger by name, or are refused while no group keeps them. */
    static void ledger() throws Exception {
        Rig rig = rig();
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("hourLimit", 1)));
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("longTasks", false)));
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("wakeWord", true)));
        // A ledger group registers the two hooks (FM-1 does; here the test stands one in).
        JSONObject held = new JSONObject().put("hourLimit", 3).put("longTasks", false).put("longTaskAfterMs", 30_000).put("dayGrown", 4).put("daySilenced", 9);
        List<String> sets = new ArrayList<>();
        FusionActions.hook(FusionRulesView.LEDGER_GET, spec -> new JSONObject(held.toString()));
        FusionActions.hook(FusionRulesView.LEDGER_SET, spec -> {
            sets.add(spec.toString());
            for (Iterator<String> it = spec.keys(); it.hasNext(); ) { String key = it.next(); held.put(key, spec.get(key)); }
            return new JSONObject(held.toString());
        });
        try {
            JSONObject got = rig.get();
            check(got.getJSONObject("budget").getInt("hourLimit") == 3 && got.getJSONObject("budget").getBoolean("writable")
                    && got.getJSONObject("budget").getString("source").equals("settings"), "The ledger's budget, writable");
            JSONObject longTasks = got.getJSONObject("longTasks");
            check(!longTasks.getBoolean("enabled") && longTasks.getBoolean("writable") && longTasks.getLong("afterMs") == 30_000, "The ledger's long-task switch and threshold");
            JSONObject today = got.getJSONObject("today");
            check(today.getInt("released") == 4 && today.getInt("silenced") == 9 && today.getJSONObject("notch").getInt("grown") == 4
                    && today.getJSONObject("ambient").getInt("released") == 0, "The notch's counts are added to the hub's, and shown apart");
            JSONObject after = rig.set(new JSONObject().put("hourLimit", 1));
            check(sets.equals(List.of("{\"hourLimit\":1}")) && after.getJSONObject("budget").getInt("hourLimit") == 1, "The budget reaches the ledger, and the answer shows it");
            check(rig.set(new JSONObject().put("longTasks", true)).getJSONObject("longTasks").getBoolean("enabled") && sets.get(1).equals("{\"longTasks\":true}"), "So does the switch");
            check(rig.set(new JSONObject().put("hourLimit", 0)).getJSONObject("budget").getInt("hourLimit") == 0, "0 means no limit");
            rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("wakeWord", true)));
            check(sets.size() == 3, "A refused change never reaches the ledger");
            // A ledger that fails to answer reads as absent, and the page still gets its answer.
            FusionActions.hook(FusionRulesView.LEDGER_GET, spec -> { throw new IllegalStateException("LEDGER_BROKEN"); });
            JSONObject broken = rig.get();
            check(!broken.getJSONObject("budget").getBoolean("writable") && broken.getJSONObject("budget").getInt("hourLimit") == 2 && broken.getJSONObject("today").isNull("notch"),
                    "A failing ledger: built-in defaults, read-only");
            // One that refuses a change says so in its own words.
            FusionActions.hook(FusionRulesView.LEDGER_SET, spec -> { throw new IllegalArgumentException("FUSION_LEDGER_REFUSED"); });
            rejects("FUSION_LEDGER_REFUSED", () -> rig.set(new JSONObject().put("hourLimit", 2)));
        } finally {
            FusionActions.resetForTest();
        }
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("hourLimit", 1)));
    }

    /**
     * The notch as merged keeps no user settings: it publishes what it uses in the feed's {@code budget} section. The
     * view shows that (the live limit, today's notch counts) and still refuses to write.
     */
    static void reportedByTheNotch() throws Exception {
        Rig rig = rig();
        JSONObject[] snapshot = {null};
        rig.view.attach(() -> snapshot[0] == null ? null : new JSONObject(snapshot[0].toString()));
        check(rig.get().getJSONObject("today").isNull("notch"), "No snapshot yet: no notch");
        snapshot[0] = new JSONObject().put("schema", "haipro.fusion-feed/1").put("seq", 4).put("at", T0).put("boot", "b1")
                .put("budget", new JSONObject().put("hourLimit", 3).put("hourUsed", 1).put("dayGrown", 4).put("daySilenced", 5));
        JSONObject got = rig.get(), budget = got.getJSONObject("budget"), today = got.getJSONObject("today");
        check(budget.getInt("hourLimit") == 3 && !budget.getBoolean("writable") && budget.getString("source").equals("notch"), "The limit the notch reports, read-only: " + budget);
        check(today.getInt("released") == 4 && today.getInt("silenced") == 5 && today.getJSONObject("notch").getInt("grown") == 4
                && today.getJSONObject("notch").getInt("silenced") == 5, "The notch's counts of today are added and shown apart: " + today);
        JSONObject longTasks = got.getJSONObject("longTasks");
        check(longTasks.getBoolean("enabled") && !longTasks.getBoolean("writable") && longTasks.getLong("afterMs") == 20_000, "Long tasks: always on, 20 s, read-only");
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("hourLimit", 1)));
        rejects(FusionRulesView.SETTING_UNAVAILABLE, () -> rig.set(new JSONObject().put("longTasks", false)));
        // The hub's counts and the notch's add up.
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        ingest(rig, event("lark", "老板", "项目群", "看一下", "normal"));
        counts(rig, 5, 5, "One wake from the hub on top of the notch's four");
        // No limit (0) is a limit too.
        snapshot[0].getJSONObject("budget").put("hourLimit", 0);
        check(rig.get().getJSONObject("budget").getInt("hourLimit") == 0 && rig.get().getJSONObject("budget").getString("source").equals("notch"), "0 = no limit, as reported");
        // A snapshot published before midnight carries yesterday's counts: the limit holds, the counts are not today's.
        clock.set(T0 + 9 * HOUR);
        JSONObject next = rig.get();
        check(next.getJSONObject("today").getString("day").equals("2027-01-16") && next.getJSONObject("today").getJSONObject("notch").getInt("grown") == 0
                && next.getJSONObject("today").getInt("released") == 0 && next.getJSONObject("budget").getString("source").equals("notch"),
                "Yesterday's notch counts are not today's: " + next.getJSONObject("today"));
        snapshot[0].put("at", T0 + 9 * HOUR).getJSONObject("budget").put("dayGrown", 1).put("daySilenced", 0);
        check(rig.get().getJSONObject("today").getInt("released") == 1, "A snapshot of today counts again");
        // Sections the view cannot read: no limit to show means the default, and never a failure.
        snapshot[0].put("budget", new JSONObject().put("hourLimit", "three").put("dayGrown", -2));
        JSONObject odd = rig.get();
        check(odd.getJSONObject("budget").getInt("hourLimit") == 2 && odd.getJSONObject("budget").getString("source").equals("default")
                && odd.getJSONObject("today").getJSONObject("notch").getInt("grown") == 0, "An unreadable limit reads as the default: " + odd.getJSONObject("budget"));
        snapshot[0].put("budget", JSONObject.NULL);
        check(rig.get().getJSONObject("today").isNull("notch"), "A null section: no notch");
        rig.view.attach(() -> { throw new IllegalStateException("FEED_BROKEN"); });
        check(rig.get().getJSONObject("today").isNull("notch") && rig.get().getJSONObject("budget").getString("source").equals("default"), "A failing feed reads as absent");
        // A group that keeps user settings wins over what the feed reports.
        snapshot[0].put("budget", new JSONObject().put("hourLimit", 3).put("dayGrown", 7).put("daySilenced", 7));
        rig.view.attach(() -> snapshot[0]);
        FusionActions.hook(FusionRulesView.LEDGER_GET, spec -> new JSONObject().put("hourLimit", 5).put("longTasks", true).put("dayGrown", 1).put("daySilenced", 1));
        try {
            JSONObject kept = rig.get();
            check(kept.getJSONObject("budget").getInt("hourLimit") == 5 && kept.getJSONObject("budget").getString("source").equals("settings")
                    && kept.getJSONObject("today").getJSONObject("notch").getInt("grown") == 1, "User settings win: " + kept.getJSONObject("budget"));
        } finally {
            FusionActions.resetForTest();
        }
        rig.view.attach(null);
        check(rig.get().getJSONObject("today").isNull("notch"), "Detached: no notch");
    }

    /** A phone without the perception hub: nothing to list, nothing to switch, and still an answer. */
    static void noHub() throws Exception {
        clock.set(T0);
        Memory tally = new Memory();
        FusionRulesView view = new FusionRulesView(tally, () -> null, clock::get, ZONE);
        FusionPageActions page = new FusionPageActions(view, false);
        JSONObject got = page.control("fusion/rules/get", new JSONObject(), null);
        check(!got.getBoolean("available") && got.getJSONArray("rules").length() == 0 && got.getJSONObject("rest").getString("preset").equals("custom")
                && got.getLong("revision") == 0, "No hub: no rules and no preset");
        check(got.getJSONObject("today").getInt("released") == 0 && got.getJSONObject("today").getString("day").equals("2027-01-15"), "Counts are zero, not missing");
        rejects("AMBIENT_UNAVAILABLE", () -> page.control("fusion/rules/set", new JSONObject().put("rest", "silent"), null));
        rejects("AMBIENT_UNAVAILABLE", () -> page.control("fusion/rules/set", new JSONObject().put("rule", "boss").put("enabled", true), null));
        check(page.control("fusion/rules/recent", new JSONObject(), null).getJSONArray("events").length() == 0, "Nothing recent");
    }

    static void arguments() throws Exception {
        Rig rig = rig();
        rig.hub.configure(new JSONObject().put("targetThreadId", MAIN).put("rules", rules()));
        String before = canonical(rig.config());
        JSONObject[] bad = {
            new JSONObject(), new JSONObject().put("rest", "silent").put("hourLimit", 1), new JSONObject().put("rule", "boss"),
            new JSONObject().put("enabled", true), new JSONObject().put("rest", "silent").put("enabled", true), new JSONObject().put("rule", "boss").put("enabled", "yes"),
            new JSONObject().put("rule", 7).put("enabled", true), new JSONObject().put("rest", 2), new JSONObject().put("rest", "silent").put("extra", 1),
            new JSONObject().put("hourLimit", 13), new JSONObject().put("hourLimit", -1), new JSONObject().put("hourLimit", 2.5), new JSONObject().put("hourLimit", "2"),
            new JSONObject().put("hourLimit", 2).put("expectedRevision", 1), new JSONObject().put("longTasks", "on"), new JSONObject().put("wakeWord", 1),
            new JSONObject().put("rest", "silent").put("expectedRevision", 0), new JSONObject().put("rest", "silent").put("expectedRevision", "1"),
            new JSONObject().put("defaultMode", "wake_agent"), new JSONObject().put("rules", new JSONArray()),
        };
        for (JSONObject spec : bad) rejects(FusionActions.INVALID, () -> rig.set(spec));
        check(canonical(rig.config()).equals(before), "No refused change touched the hub: the page cannot rewrite rules or any other hub setting");
        rejects(FusionActions.INVALID, () -> rig.page.control("fusion/rules/get", new JSONObject().put("x", 1), null));
        rejects(FusionActions.INVALID, () -> rig.page.control("fusion/apps/list", new JSONObject().put("x", 1), null));
        for (JSONObject spec : new JSONObject[]{new JSONObject().put("limit", 0), new JSONObject().put("limit", 51), new JSONObject().put("limit", "5"),
            new JSONObject().put("kind", "loud"), new JSONObject().put("since", 1)}) rejects(FusionActions.INVALID, () -> rig.page.control("fusion/rules/recent", spec, null));
        rejects("HAIPRO_ACTION_INVALID", () -> rig.page.control("fusion/rules/delete", new JSONObject(), null));
        JSONObject apps = rig.page.control("fusion/apps/list", new JSONObject(), null);
        check(apps.getString("schema").equals("haipro.fusion-apps/1") && apps.getJSONArray("apps").length() == 0 && apps.getString("panels").contains("panels"),
                "No separately installed apps yet; the answer says where the made ones are");
    }

    /** Loaded by name by the fusion family, with the production constructor, on a broker that has no HaiPro control. */
    static void family(File root) throws Exception {
        FusionActions.resolver = name -> {
            if (name.equals("FusionPageActions")) return FusionPageActions.class;
            throw new ClassNotFoundException(name);
        };
        FusionActions fusion = new FusionActions(new File(root, "haipro"));
        check(fusion.loadedGroups().equals(java.util.Set.of("rules", "apps")), "The page's group serves rules and apps: " + fusion.loadedGroups());
        JSONObject got = fusion.control("fusion/rules/get", new JSONObject(), null);
        check(got.getString("schema").equals("haipro.fusion-rules/1") && !got.getBoolean("available"), "Without HaiPro control there is no hub, and still an answer");
        check(fusion.control("fusion/apps/list", null, null).getJSONArray("apps").length() == 0, "A null spec is an empty one");
        rejects(FusionActions.GROUP_UNAVAILABLE, () -> fusion.control("fusion/saved/list", new JSONObject(), null));
        rejects(FusionActions.GROUP_UNAVAILABLE, () -> fusion.control("fusion/ledger/get", new JSONObject(), null));
        // The group adds no section to the snapshot: the page pulls, nothing is pushed.
        JSONObject snapshot = fusion.control("fusion/status", new JSONObject(), null);
        for (String section : new String[]{"tasks", "counts", "budget", "saved", "fleet", "field", "sidekey", "rules"}) check(!snapshot.has(section), "No " + section + " section from this group");
        check(new File(new File(root, "haipro"), "fusion-rules.json").exists(), "Its tally file is <runtime>/haipro/fusion-rules.json");
        // Once the notch's group publishes its budget, the page's answer shows it: the group joined the feed at start().
        check(got.getJSONObject("budget").getString("source").equals("default") && got.getJSONObject("today").isNull("notch"), "Before that: the default, no notch");
        fusion.feed().register("budget", () -> new JSONObject().put("hourLimit", 5).put("hourUsed", 0).put("dayGrown", 1).put("daySilenced", 2));
        JSONObject published = fusion.feed().await(snapshot.getLong("seq"), 5_000);
        check(published.has("budget"), "The feed published the section: " + published);
        JSONObject live = fusion.control("fusion/rules/get", new JSONObject(), null);
        check(live.getJSONObject("budget").getInt("hourLimit") == 5 && live.getJSONObject("budget").getString("source").equals("notch")
                && live.getJSONObject("today").getJSONObject("notch").getInt("silenced") == 2, "The running feed's budget reaches the view: " + live.getJSONObject("budget"));
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
