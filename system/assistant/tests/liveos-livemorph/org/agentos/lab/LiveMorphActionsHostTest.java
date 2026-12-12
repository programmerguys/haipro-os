// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host test for {@code livemorph/*} (LiveMorphActions) on the real {@code livedata/*} family (LiveDataActions with a
 * recording sink): trigger writes morph.* atomically and signals the island and the Agent; the same scene and context
 * inside the cooldown is throttled; status, schedule (off by default, once a day inside its window, the events gate)
 * and clear; failing signals never fail a call; state survives a restart; the family is registered in the seam.
 */
public final class LiveMorphActionsHostTest {
    private static int checks;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    static final class Sink implements LiveDataActions.Sink {
        final List<JSONObject> delivered = new ArrayList<>();
        boolean ready = true;
        @Override public boolean deliver(byte[] utf8) {
            if (!ready) return false;
            delivered.add(new JSONObject(new String(utf8, StandardCharsets.UTF_8)));
            return true;
        }
        JSONObject topics() { return delivered.get(delivered.size() - 1).getJSONObject("topics"); }
    }

    static final class Signals implements LiveMorphActions.Signals {
        final List<String> island = new ArrayList<>();
        final List<JSONObject> morphs = new ArrayList<>();
        final List<JSONObject> wakes = new ArrayList<>();
        boolean failIsland;
        boolean throwWake;
        JSONObject ack;
        @Override public JSONObject receipt() { return ack; }
        @Override public boolean island(String op, JSONObject morph) {
            island.add(op);
            morphs.add(morph);
            return !failIsland;
        }
        @Override public JSONObject wake(JSONObject event) {
            if (throwWake) throw new IllegalStateException("HAIPRO_UNAVAILABLE");
            wakes.add(event);
            return new JSONObject().put("results", new JSONArray().put(new JSONObject().put("action", "wake")));
        }
    }

    static JSONObject call(LiveMorphActions family, String action, JSONObject args) throws Exception {
        return family.control(action, new JSONObject().put("args", args), "conv");
    }

    static JSONObject flight() {
        return new JSONObject().put("code", "NH968").put("from", "HND").put("to", "PVG").put("gate", "112").put("boardsAt", 1_796_850_000_000L);
    }

    public static void main(String[] args) throws Exception {
        registration();
        transactionTests();
        oldBrokerUpgrade();
        File root = Files.createTempDirectory("livemorph").toFile();
        ZoneId zone = ZoneId.of("Asia/Tokyo");
        long[] now = {ZonedDateTime.of(2026, 12, 12, 6, 0, 0, 0, zone).toInstant().toEpochMilli()};
        Sink sink = new Sink();
        LiveDataActions data = new LiveDataActions(new File(root, "livedata"), sink, () -> now[0]);
        LiveMorphActions.Bus bus = () -> data;
        Signals signals = new Signals();
        LiveMorphActions family = new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000);

        // ---- defaults
        JSONObject s0 = call(family, "livemorph/status", new JSONObject());
        check(s0.getBoolean("ok") && s0.isNull("active"), "no scene at first: " + s0);
        check(!s0.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled")
                && !s0.getJSONObject("schedule").getJSONObject("evening").getBoolean("enabled")
                && !s0.getJSONObject("schedule").getJSONObject("events").getBoolean("enabled"), "every automatic rule is off by default");
        check(s0.getJSONArray("recent").length() == 0, "no history");

        // ---- validation
        check("LIVE_MORPH_BAD_SCENE".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "party")).getString("code")), "unknown scene");
        check("LIVE_MORPH_BAD_CONTEXT".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("context", "[1]")).getString("code")), "context array");
        check("LIVE_MORPH_BAD_CONTEXT".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("context", "{nope")).getString("code")), "context not JSON");
        check("LIVE_MORPH_CONTEXT_TOO_LARGE".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus")
                .put("context", new JSONObject().put("x", "y".repeat(5000)))).getString("code")), "context too large");
        check("LIVE_MORPH_BAD_ORIGIN".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("origin", "root")).getString("code")), "origin");
        check("LIVE_MORPH_EVENTS_OFF".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("origin", "event")).getString("code")),
                "event triggers refused while the events switch is off");
        check(sink.delivered.isEmpty() && signals.island.isEmpty(), "a refused trigger writes and signals nothing");

        // ---- trigger: morph.* in one bus document each, island shown, no wake unless asked
        JSONObject t1 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().toString()).put("island", true));
        check(t1.getBoolean("ok") && t1.getBoolean("triggered") && !t1.getBoolean("throttled"), "trigger: " + t1);
        check(t1.getBoolean("delivered"), "delivered to the app's bus");
        check(sink.delivered.size() == 1, "no partial scene delivery");
        JSONObject topics = sink.topics();
        JSONObject scene = topics.getJSONObject("morph.scene");
        check(scene.getJSONObject("value").getString("scene").equals("flight") && scene.getJSONObject("value").getString("title").equals("东京 NH968 出发"), "morph.scene");
        check(scene.getString("source").equals("livemorph") && scene.getLong("ttlMs") == LiveMorphActions.DEFAULT_TTL_MS, "source and default ttl");
        check(topics.getJSONObject("morph.context").getJSONObject("value").getString("gate").equals("112"), "morph.context holds the context object");
        check(signals.island.equals(List.of("show")), "island asked once");
        check(signals.morphs.get(0).getString("scene").equals("flight") && signals.morphs.get(0).getJSONObject("context").getString("code").equals("NH968"), "island gets the morph");
        check(t1.getJSONObject("island").getBoolean("sent") && !t1.getJSONObject("wake").getBoolean("requested") && signals.wakes.isEmpty(), "no wake unless asked");
        String hash = t1.getString("hash");
        check(hash.matches("[0-9a-f]{16}"), "hash");
        JSONObject active = call(family, "livemorph/status", new JSONObject()).getJSONObject("active");
        check(active.getString("scene").equals("flight") && active.getBoolean("island") && active.getString("hash").equals(hash), "status shows the active scene");

        // ---- throttle: same scene + same context (keys in another order) inside the cooldown
        int deliveries = sink.delivered.size();
        now[0] += 10_000;
        JSONObject reordered = new JSONObject().put("boardsAt", 1_796_850_000_000L).put("gate", "112").put("to", "PVG").put("from", "HND").put("code", "NH968");
        JSONObject t2 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发").put("context", reordered));
        check(t2.getBoolean("ok") && t2.getBoolean("throttled") && !t2.getBoolean("triggered"), "throttled: " + t2);
        check(t2.getString("hash").equals(hash) && t2.getLong("retryInMs") == 50_000, "same hash whatever the key order; retry in the rest of the cooldown");
        check(sink.delivered.size() == deliveries && signals.island.size() == 1, "a throttled trigger writes and signals nothing");
        // a changed payload is a new trigger at once
        JSONObject t3 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().put("gate", "114")).put("wakeAgent", true));
        check(t3.getBoolean("triggered") && !t3.getString("hash").equals(hash), "changed context fires: " + t3);
        check(sink.topics().getJSONObject("morph.context").getJSONObject("value").getString("gate").equals("114"), "new context on the bus");
        // wake: one standard ambient event
        check(signals.wakes.size() == 1 && t3.getJSONObject("wake").getBoolean("sent"), "wake sent");
        JSONObject event = signals.wakes.get(0);
        check(event.getString("source").equals("livemorph") && event.getString("priority").equals("high") && event.getString("category").equals("proactive_morph"), "event shape " + event);
        check(event.getJSONObject("metadata").getString("schema").equals(LiveMorphActions.TASK_SCHEMA) && event.getString("dedupeKey").equals("livemorph:" + t3.getString("hash")), "task schema and dedupe key");
        check(event.getString("summary").contains("src/livehome/subpages/") && event.getString("summary").length() <= 1000, "summary names the standard loop");
        // force skips the cooldown
        now[0] += 1_000;
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().put("gate", "114")).put("force", true)).getBoolean("triggered"), "force");
        // after the cooldown the same payload fires again
        now[0] += 61_000;
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发").put("context", flight())).getBoolean("triggered"),
                "fires again after the cooldown");

        // ---- failing signals never fail the call
        signals.failIsland = true;
        signals.throwWake = true;
        JSONObject t4 = call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("title", "25 分钟深度专注")
                .put("context", new JSONObject().put("minutes", 25)).put("wakeAgent", true));
        check(t4.getBoolean("ok") && t4.getBoolean("triggered"), "trigger ok with failing signals: " + t4);
        check(!t4.getJSONObject("island").getBoolean("sent") && t4.getJSONObject("island").getString("error").equals("SIGNAL_NOT_DELIVERED"), "island failure reported");
        check(!t4.getJSONObject("wake").getBoolean("sent") && t4.getJSONObject("wake").getString("error").contains("HAIPRO_UNAVAILABLE"), "wake failure reported");
        check(sink.topics().getJSONObject("morph.scene").getJSONObject("value").getString("scene").equals("focus"), "data written anyway");
        signals.failIsland = false;
        signals.throwWake = false;

        // ---- status: newest first, outcomes recorded
        JSONObject s1 = call(family, "livemorph/status", new JSONObject().put("limit", 3));
        JSONArray recent = s1.getJSONArray("recent");
        check(recent.length() == 3 && recent.getJSONObject(0).getString("scene").equals("focus"), "newest first, limited: " + recent);
        JSONObject all = call(family, "livemorph/status", new JSONObject().put("limit", 30));
        boolean sawThrottle = false;
        for (int n = 0; n < all.getJSONArray("recent").length(); n++) sawThrottle |= all.getJSONArray("recent").getJSONObject(n).getString("outcome").equals("throttled");
        check(sawThrottle, "throttled triggers are in the history");

        // ---- clear: morph.* and the scene's own topics, island down, cooldowns forgotten
        call(family, "livemorph/trigger", new JSONObject().put("scene", "focus")
                .put("data", new JSONObject().put("focus.session", new JSONObject().put("minutes", 25))));
        JSONObject c1 = call(family, "livemorph/clear", new JSONObject().put("topics", new JSONArray().put("focus.session")));
        check(c1.getBoolean("ok") && c1.getBoolean("cleared"), "clear: " + c1);
        check(!sink.topics().has("morph.scene") && !sink.topics().has("morph.context") && !sink.topics().has("focus.session"), "topics gone from the bus");
        check(signals.island.get(signals.island.size() - 1).equals("clear") && c1.getJSONObject("island").getBoolean("sent"), "island taken down");
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "no active scene");
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("title", "25 分钟深度专注")
                .put("context", new JSONObject().put("minutes", 25))).getBoolean("triggered"), "cleared cooldowns: the same scene can start again at once");
        check("LIVE_MORPH_BAD_TOPICS".equals(call(family, "livemorph/clear", new JSONObject().put("topics", new JSONArray().put("Bad Topic"))).getString("code")), "bad extra topic");
        check(call(family, "livemorph/clear", new JSONObject()).getBoolean("cleared"), "a rejected clear left the re-triggered scene active; a valid clear ends it");
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "no active scene after the valid clear");
        check(!call(family, "livemorph/clear", new JSONObject()).getBoolean("cleared"), "clearing twice: nothing was active");

        // ---- an active scene ends with its ttl
        call(family, "livemorph/trigger", new JSONObject().put("scene", "custom").put("ttlMs", 120_000));
        check(!call(family, "livemorph/status", new JSONObject()).isNull("active"), "custom active");
        now[0] += 121_000;
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "expired with its ttl");

        // ---- schedule
        check("LIVE_MORPH_BAD_SCHEDULE".equals(call(family, "livemorph/schedule", new JSONObject().put("morning", new JSONObject().put("at", "7:30"))).getString("code")), "HH:MM");
        check("LIVE_MORPH_BAD_SCHEDULE".equals(call(family, "livemorph/schedule", new JSONObject().put("enabled", true)).getString("code")), "enabled:true is not a shortcut");
        JSONObject sc = call(family, "livemorph/schedule", new JSONObject().put("morning", new JSONObject().put("enabled", true).put("at", "07:30").put("title", "早安简报"))
                .put("events", new JSONObject().put("enabled", true)));
        check(sc.getBoolean("ok") && sc.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled"), "morning on: " + sc);
        check(!sc.getJSONObject("schedule").getJSONObject("evening").getBoolean("enabled"), "evening still off");
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "custom").put("origin", "event").put("title", "日历事件")).getBoolean("triggered"), "events on: accepted");
        // tick before 07:30 → nothing; at 07:31 → fires once with wake; again → nothing; next day after the window → nothing
        long day = ZonedDateTime.of(2026, 12, 13, 7, 0, 0, 0, zone).toInstant().toEpochMilli();
        now[0] = day;
        check(family.tick().isEmpty(), "not yet 07:30");
        int wakesBefore = signals.wakes.size();
        now[0] = day + 31 * 60_000L;
        List<JSONObject> fired = family.tick();
        check(fired.size() == 1 && fired.get(0).getBoolean("triggered") && fired.get(0).getString("scene").equals("morning"), "morning fires: " + fired);
        check(fired.get(0).getJSONObject("active").getString("title").equals("早安简报") && fired.get(0).getJSONObject("active").getString("origin").equals("schedule"), "rule title and origin");
        check(signals.wakes.size() == wakesBefore + 1 && fired.get(0).getJSONObject("island").getBoolean("sent"), "scheduled trigger shows the island and signals the Agent");
        now[0] += 5 * 60_000L;
        check(family.tick().isEmpty(), "once a day");
        now[0] = ZonedDateTime.of(2026, 12, 14, 11, 0, 0, 0, zone).toInstant().toEpochMilli();
        check(family.tick().isEmpty(), "a phone that was off at 07:30 does not brief the morning at 11:00");
        JSONObject off = call(family, "livemorph/schedule", new JSONObject().put("enabled", false));
        check(!off.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled") && !off.getJSONObject("schedule").getJSONObject("events").getBoolean("enabled"), "all off at once");

        // ---- restart keeps the state; a damaged file starts clean
        call(family, "livemorph/trigger", new JSONObject().put("scene", "evening").put("title", "晚间复盘"));
        LiveMorphActions reopened = new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000);
        JSONObject s2 = call(reopened, "livemorph/status", new JSONObject());
        check(s2.getJSONObject("active").getString("title").equals("晚间复盘") && s2.getJSONArray("recent").length() > 0, "survives a restart: " + s2);
        check(call(reopened, "livemorph/trigger", new JSONObject().put("scene", "evening").put("title", "晚间复盘")).getBoolean("throttled"), "cooldowns survive a restart");
        Files.write(new File(root, "livemorph/state.json").toPath(), "{damaged".getBytes(StandardCharsets.UTF_8));
        check(call(new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000), "livemorph/status", new JSONObject())
                .getJSONObject("active").getString("title").equals("晚间复盘"), "bus wins over damaged auxiliary history");
        check("UNKNOWN_ACTION".equals(family.control("livemorph/nope", new JSONObject(), null).getString("code")), "unknown action");

        // ---- canonical JSON
        check(LiveMorphActions.canonical(new JSONObject().put("b", 1).put("a", new JSONArray().put(new JSONObject().put("z", true).put("y", "x"))))
                .equals("{\"a\":[{\"y\":\"x\",\"z\":true}],\"b\":1}"), "canonical sorts keys at every depth");

        System.out.println("liveos-livemorph host test: " + checks + " checks passed");
    }

    static void oldBrokerUpgrade() throws Exception {
        File root = Files.createTempDirectory("old-bus").toFile();
        File file = new File(root, "bus.json");
        JSONObject scene = new JSONObject().put("scene", "flight").put("title", "Demo").put("hash", "0d8296c0f38cbcb9");
        JSONObject topics = new JSONObject().put("other", new JSONObject().put("value", 1))
                .put("morph.scene", new JSONObject().put("at", 1000).put("value", scene).put("ttlMs", 50))
                .put("morph.context", new JSONObject().put("at", 1012).put("value", new JSONObject().put("gate", "112").put("from", "HND")).put("ttlMs", 50));
        JSONObject doc = new JSONObject().put("schema", LiveDataActions.SCHEMA).put("seq", 4).put("topics", topics);
        Files.write(file.toPath(), doc.toString().getBytes(StandardCharsets.UTF_8));
        LiveDataActions restored = new LiveDataActions(root, new Sink(), () -> 1012L);
        check(restored.sceneState(1012L).getJSONObject("active").getJSONObject("context").getString("gate").equals("112"), "old pair with different timestamps survives");
        check(restored.sceneState(1051L).isNull("active") && restored.snapshot().getJSONObject("topics").length() == 1, "both expire at earlier timestamp");
        topics.getJSONObject("morph.context").getJSONObject("value").put("gate", "999");
        Files.write(file.toPath(), doc.toString().getBytes(StandardCharsets.UTF_8));
        LiveDataActions wrong = new LiveDataActions(root, new Sink(), () -> 1012L);
        check(wrong.sceneState(1012L).isNull("active") && wrong.snapshot().getJSONObject("topics").length() == 1, "wrong hash discards only pair");
        topics.remove("morph.scene");
        Files.write(file.toPath(), doc.toString().getBytes(StandardCharsets.UTF_8));
        check(new LiveDataActions(root, new Sink(), () -> 1012L).snapshot().getJSONObject("topics").length() == 1, "no orphan");
    }

    static void transactionTests() throws Exception {
        for (int initial : new int[] {0, 62, 63, 64}) {
            File root = Files.createTempDirectory("scene-tx").toFile();
            File dir = new File(root, "data");
            Sink sink = new Sink();
            Signals signals = new Signals();
            long[] now = {1_000_000L};
            LiveDataActions data = new LiveDataActions(dir, sink, () -> now[0]);
            LiveMorphActions family = new LiveMorphActions(new File(root, "morph"), () -> data, signals, () -> now[0], ZoneId.of("UTC"), 1_000);
            for (int i = 0; i < initial; i++) call(data, "livedata/set", new JSONObject().put("topic", "t" + i).put("value", i));
            sink.delivered.clear();
            JSONObject spec = new JSONObject().put("scene", "flight").put("context", flight()).put("wakeAgent", true);
            JSONObject result = call(family, "livemorph/trigger", spec);
            boolean fits = initial <= 62;
            check(result.getBoolean("ok") == fits, "capacity " + initial + ": " + result);
            check(sink.delivered.size() == (fits ? 1 : 0), "one or zero deliveries");
            check(signals.island.size() == (fits ? 1 : 0) && signals.wakes.size() == (fits ? 1 : 0), "signals follow durable write");
            check(data.snapshot().getLong("seq") == initial + (fits ? 1 : 0), "advance once on success only");
            LiveDataActions reopened = new LiveDataActions(dir, new Sink(), () -> now[0]);
            JSONObject disk = reopened.snapshot().getJSONObject("topics");
            check(disk.has("morph.scene") == fits && disk.has("morph.context") == fits, "no persisted orphan");
            if (!fits) {
                check(result.getString("code").equals("LIVE_MORPH_DATA_FAILED")
                        && result.getJSONObject("livedata").getString("code").equals("TOO_MANY_TOPICS"), "capacity failure");
                continue;
            }
            check(sink.topics().has("morph.scene") && sink.topics().has("morph.context"), "first delivery contains both");
            JSONObject first = result.getJSONObject("active");
            JSONObject old = new JSONObject().put("sceneId", first.getString("sceneId")).put("generation", first.getLong("generation"));
            JSONObject next = call(family, "livemorph/trigger", spec.put("force", true));
            check(next.getBoolean("ok") && sink.delivered.size() == 2, "replace pair even at full capacity");
            check(!first.getString("sceneId").equals(next.getString("sceneId")), "force re-trigger creates a new identity");
            check(call(family, "livemorph/clear", old).getString("code").equals("LIVE_MORPH_STALE"), "late clear refused");
            check(sink.delivered.size() == 2 && signals.island.size() == 2, "late clear has no effect");
            JSONObject expected = new JSONObject().put("sceneId", next.getString("sceneId")).put("generation", next.getLong("generation"));
            signals.ack = new JSONObject(old.toString()).put("result", "posted").put("op", "show");
            check(!call(family, "livemorph/status", new JSONObject()).getJSONObject("island").getBoolean("received"), "stale ack ignored");
            signals.ack = new JSONObject(expected.toString()).put("result", "posted").put("op", "show");
            JSONObject ack = call(family, "livemorph/status", new JSONObject()).getJSONObject("island");
            check(ack.getBoolean("received") && ack.isNull("presented"), "post ack not a display proof");
            // Fail persistence for a replacement and a clear. No write is observable in memory or after restart.
            File blocker = new File(dir, ".bus.json.tmp");
            check(blocker.mkdir(), "block staging");
            check(!call(family, "livemorph/trigger", new JSONObject().put("scene", "focus")).getBoolean("ok"), "failed replacement");
            check(!call(family, "livemorph/clear", expected).getBoolean("ok"), "failed clear");
            check(sink.delivered.size() == 2 && signals.island.size() == 2, "no delivery after failed write");
            check(call(family, "livemorph/status", new JSONObject()).getJSONObject("active").getString("sceneId")
                    .equals(next.getString("sceneId")), "active unchanged");
            check(new LiveDataActions(dir, new Sink(), () -> now[0]).snapshot().getLong("seq") == initial + 2, "durable sequence unchanged");
            check(blocker.delete(), "unblock staging");
            sink.ready = false;
            JSONObject clear = call(family, "livemorph/clear", expected);
            check(clear.getBoolean("ok") && clear.getBoolean("deliveryPending") && !clear.getJSONObject("island").getBoolean("sent"), "clear waits for delivery");
            Sink retry = new Sink();
            LiveDataActions restart = new LiveDataActions(dir, retry, () -> now[0]);
            LiveMorphActions resumed = new LiveMorphActions(new File(root, "morph"), () -> restart, signals, () -> now[0], ZoneId.of("UTC"), 1_000);
            resumed.tick();
            check(retry.delivered.size() == 1 && retry.topics().length() == initial, "replay clear, including empty document");
            check(signals.island.equals(List.of("show", "show", "clear")), "retry only the final signal");
            check(call(resumed, "livemorph/status", new JSONObject()).isNull("active"), "cleared scene never resurrects");
            if (initial == 0) {
                JSONObject added = call(resumed, "livemorph/trigger", new JSONObject().put("scene", "custom")
                        .put("data", new JSONObject().put("extra", 1).put("other", 2)));
                call(restart, "livedata/set", new JSONObject().put("topic", "extra").put("value", 3));
                JSONObject cleared = call(resumed, "livemorph/clear", new JSONObject().put("sceneId", added.getString("sceneId"))
                        .put("generation", added.getLong("generation")).put("topics", new JSONArray().put("extra")));
                check(cleared.getJSONArray("skippedTopics").length() == 1 && retry.topics().getJSONObject("extra").getInt("value") == 3
                        && !retry.topics().has("other"), "clear cannot delete another writer's value");
                check(!call(restart, "livedata/set", new JSONObject().put("topic", "morph.scene").put("value", 1)).getBoolean("ok"), "pair is managed");
            }
        }
    }

    static JSONObject call(LiveDataActions family, String action, JSONObject args) throws Exception {
        return family.control(action, new JSONObject().put("args", args), "conv");
    }

    /** The seam: livemorph/* is a registered family with four actions, served by LiveMorphActions. */
    static void registration() {
        check("LiveMorphActions".equals(LiveOsFamilies.FAMILIES.get("livemorph/")), "family registered");
        for (String action : List.of("livemorph/trigger", "livemorph/status", "livemorph/schedule", "livemorph/clear")) {
            check(LiveOsFamilies.owns(action), "owned: " + action);
        }
        check(!LiveOsFamilies.owns("livemorph/nope"), "unregistered action not owned");
        check(LiveOsFamilies.Family.class.isAssignableFrom(LiveMorphActions.class), "is a family");
    }
}
