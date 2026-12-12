// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * {@code livemorph/*}: Proactive context triggers of the Living OS ({@code haipro.livemorph/1}). A scene the owner is
 * in (a flight to catch, a focus session, the morning, the evening) becomes, in one call, live data every live
 * surface reads, SystemUI's own camera-cutout island, and optionally a structured signal to the on-device Agent.
 *
 * <ul>
 *   <li>{@code livemorph/trigger {scene, title?, context?, island?=true, wakeAgent?=false, ttlMs?, origin?, force?}}:
 *       <ol>
 *         <li>writes {@code morph.scene} ({@code {scene, title, hash, at, until, origin}}) and {@code morph.context} (the
 *             context object) in a single transaction ({@link LiveDataActions}: one atomic bus document, on screen
 *             in about a second, nothing compiled);</li>
 *         <li>{@code island}: asks TakuAgent to post the scene as a {@code taku.island.v2} activity, SystemUI's island
 *             ({@link Signals#island}; on the phone an {@code am broadcast} to a receiver guarded by
 *             {@code android.permission.DUMP}, see LiveMorphSignals);</li>
 *         <li>{@code wakeAgent}: hands a {@code livemorph} perception event to the ambient hub ({@link Signals#wake}),
 *             whose owner rules, quiet hours, cooldown and hourly budget still decide whether a turn starts;</li>
 *       </ol>
 *       The same scene with the same title and context (its {@code hash}) inside {@link #cooldownMs} is
 *       {@code throttled}: nothing is written or signalled again ({@code force: true} skips this).</li>
 *   <li>{@code livemorph/status {limit?}}: the active scene, the schedule and the latest triggers (newest first).</li>
 *   <li>{@code livemorph/schedule {morning?:{enabled?, at?, title?}, evening?:{…}, events?:{enabled?}, enabled?}}: the
 *       automatic triggers, all off until the owner turns one on. A morning or evening rule fires once a day within
 *       {@link #RULE_WINDOW_MS} after its time ({@link #tick}); {@code events} gates triggers with
 *       {@code origin: "event"} (other automations), which are refused while it is off. {@code enabled: false} turns
 *       every rule off at once.</li>
 *   <li>{@code livemorph/clear {topics?}}: ends the scene: clears {@code morph.*} (and up to 16 extra topics the scene
 *       wrote, e.g. {@code trip.flight}), asks TakuAgent to take its island down, forgets the cooldowns.</li>
 * </ul>
 *
 * <p>State ({@code <haipro>/livemorph/state.json}, replaced atomically) survives a broker restart. A signal that
 * fails never fails the call: the data is written, and the answer says which signal did not go out.
 */
final class LiveMorphActions implements LiveOsFamilies.Family {
    static final String SCHEMA = "haipro.livemorph/1";
    static final String TASK_SCHEMA = "haipro.livemorph-task/1";
    static final String TOPIC_SCENE = "morph.scene";
    static final String TOPIC_CONTEXT = "morph.context";
    static final String SOURCE = "livemorph";
    static final List<String> SCENES = List.of("flight", "focus", "morning", "evening", "custom");
    static final Set<String> ORIGINS = Set.of("agent", "user", "schedule", "event", "livelab");
    static final long DEFAULT_COOLDOWN_MS = 5 * 60_000L;
    static final long DEFAULT_TTL_MS = 12 * 60 * 60_000L;
    static final long MIN_TTL_MS = 60_000L;
    static final long MAX_TTL_MS = LiveDataActions.MAX_TTL_MS;
    static final long RULE_WINDOW_MS = 2 * 60 * 60_000L;
    static final int MAX_TITLE_CHARS = 80;
    static final int MAX_CONTEXT_CHARS = 4 * 1024;
    static final int MAX_RECENT = 30;
    static final int MAX_EXTRA_TOPICS = 16;
    static final Pattern CLOCK = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");

    /** Resolve outside the family constructor; no public batch entry point. */
    interface Bus { LiveDataActions get() throws Exception; }

    /** What leaves the broker; a recorder in host tests. */
    interface Signals {
        /** {@code op} {@code show} (with the morph) or {@code clear}. True when Android took the request. */
        boolean island(String op, JSONObject morph) throws Exception;

        /** App acknowledgment of an asynchronous broadcast. Never evidence of a visible frame. */
        default JSONObject receipt() throws Exception { return null; }

        /** Hands one standard ambient event to the hub; answers its decision. */
        JSONObject wake(JSONObject event) throws Exception;
    }

    private final File stateFile;
    private final Bus bus;
    private final Signals signals;
    private final LongSupplier clock;
    private final ZoneId zone;
    final long cooldownMs;

    private long lastSent = -1;
    private JSONObject schedule = defaultSchedule();
    private final List<JSONObject> recent = new ArrayList<>();
    /** hash → when it last fired. */
    private final Map<String, Long> fired = new LinkedHashMap<>();

    LiveMorphActions(File haiproDirectory) throws Exception {
        this(new File(haiproDirectory, "livemorph"), () -> (LiveDataActions) LiveOsFamilies.installedFamily("livedata/"), defaultSignals(),
                System::currentTimeMillis, ZoneId.systemDefault(), DEFAULT_COOLDOWN_MS);
        Thread ticker = new Thread(this::tickLoop, "haipro-livemorph-schedule");
        ticker.setDaemon(true);
        ticker.start();
    }

    LiveMorphActions(File stateDirectory, Bus bus, Signals signals, LongSupplier clock, ZoneId zone, long cooldownMs) {
        this.stateFile = new File(stateDirectory, "state.json");
        this.bus = bus;
        this.signals = signals;
        this.clock = clock;
        this.zone = zone;
        this.cooldownMs = Math.max(0, cooldownMs);
        restore();
    }

    /** LiveMorphSignals (am broadcast + the ambient hub) by name, so host tests compile without them. */
    private static Signals defaultSignals() throws Exception {
        Class<?> type = Class.forName("org.agentos.lab.LiveMorphSignals");
        java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        return (Signals) constructor.newInstance();
    }

    @Override
    public synchronized JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec.optJSONObject("args") != null ? spec.optJSONObject("args") : spec;
        switch (action) {
            case "livemorph/trigger": return trigger(args);
            case "livemorph/status": return status(args.optInt("limit", 10));
            case "livemorph/schedule": return schedule(args);
            case "livemorph/clear": return clear(args);
            default: return refused("UNKNOWN_ACTION", action);
        }
    }

    // ------------------------------------------------------------------------------------------------ trigger

    private JSONObject trigger(JSONObject args) throws Exception {
        String scene = args.optString("scene", "");
        if (!SCENES.contains(scene)) return refused("LIVE_MORPH_BAD_SCENE", "scene must be one of " + String.join(", ", SCENES));
        String origin = args.optString("origin", "agent");
        if (!ORIGINS.contains(origin)) return refused("LIVE_MORPH_BAD_ORIGIN", "origin must be one of " + new TreeSet<>(ORIGINS));
        if (origin.equals("event") && !schedule.getJSONObject("events").optBoolean("enabled")) {
            return refused("LIVE_MORPH_EVENTS_OFF", "event triggers are off; the owner turns them on with livemorph/schedule {events:{enabled:true}}");
        }
        String title = clip(args.optString("title", "").trim(), MAX_TITLE_CHARS);
        if (title.isEmpty()) title = defaultTitle(scene);
        Object raw = args.opt("context");
        JSONObject context;
        if (raw == null || raw == JSONObject.NULL) context = new JSONObject();
        else if (raw instanceof JSONObject) context = (JSONObject) raw;
        else if (raw instanceof String) {
            try {
                Object parsed = new JSONTokener((String) raw).nextValue();
                if (!(parsed instanceof JSONObject)) return refused("LIVE_MORPH_BAD_CONTEXT", "context must be a JSON object");
                context = (JSONObject) parsed;
            } catch (JSONException e) {
                return refused("LIVE_MORPH_BAD_CONTEXT", "context is not JSON");
            }
        } else return refused("LIVE_MORPH_BAD_CONTEXT", "context must be a JSON object");
        String canonicalContext = canonical(context);
        if (canonicalContext.length() > MAX_CONTEXT_CHARS) return refused("LIVE_MORPH_CONTEXT_TOO_LARGE", "at most " + MAX_CONTEXT_CHARS + " characters of JSON");
        JSONObject data = args.has("data") ? args.optJSONObject("data") : new JSONObject();
        if (data == null || data.length() > MAX_EXTRA_TOPICS)
            return refused("LIVE_MORPH_BAD_TOPICS", "data must be an object with at most " + MAX_EXTRA_TOPICS + " values");
        boolean island = args.optBoolean("island", true);
        boolean wake = args.optBoolean("wakeAgent", false);
        boolean force = args.optBoolean("force", false);
        long ttl = Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, args.optLong("ttlMs", DEFAULT_TTL_MS)));
        String hash = sha256(scene + "\n" + title + "\n" + canonicalContext + (data.length() == 0 ? "" : "\n" + canonical(data))).substring(0, 16);
        long now = clock.getAsLong();
        LiveDataActions store = bus.get();
        Object previous = store.active(now);
        JSONObject prior = previous instanceof JSONObject ? (JSONObject) previous : null;
        Long last = fired.get(hash);
        if (prior != null && hash.equals(prior.optString("hash"))) last = prior.optLong("at");
        if (!force && last != null && now - last < cooldownMs) {
            remember(new JSONObject().put("at", now).put("scene", scene).put("title", title).put("hash", hash).put("origin", origin)
                    .put("outcome", "throttled"));
            return new JSONObject().put("ok", true).put("triggered", false).put("throttled", true).put("scene", scene).put("hash", hash)
                    .put("retryInMs", cooldownMs - (now - last)).put("active", previous).put("historySaved", saveHistory())
                    .put("hint", "the same scene and context fired " + (now - last) / 1000 + " s ago; nothing was written or signalled again");
        }

        JSONObject sceneValue = new JSONObject().put("scene", scene).put("title", title).put("hash", hash).put("at", now)
                .put("until", now + ttl).put("origin", origin);
        JSONObject wrote = store.putScene(sceneValue, context, data, island, now, ttl);
        if (!wrote.optBoolean("ok")) return dataFailed(wrote);
        JSONObject active = wrote.getJSONObject("active");
        JSONObject islandOut = signal(wrote, island || (prior != null && prior.optBoolean("islandRequested", true)));
        active.put("island", island && islandOut.optBoolean("sent"));
        JSONObject wakeOut = new JSONObject().put("requested", wake).put("sent", false);
        if (wake) {
            try {
                JSONObject decision = signals.wake(wakeEvent(scene, title, hash, context, origin));
                wakeOut.put("sent", true).put("decision", decision == null ? JSONObject.NULL : decision);
            } catch (Exception e) {
                wakeOut.put("error", e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + clip(e.getMessage(), 120)));
            }
        }

        fired.remove(hash);
        fired.put(hash, now);
        for (Iterator<Map.Entry<String, Long>> it = fired.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() >= cooldownMs || fired.size() > 64) it.remove();
        }
        remember(new JSONObject().put("at", now).put("scene", scene).put("title", title).put("hash", hash).put("origin", origin)
                .put("outcome", "triggered").put("island", islandOut.getBoolean("sent")).put("wake", wakeOut.getBoolean("sent")));
        return new JSONObject().put("ok", true).put("triggered", true).put("throttled", false).put("scene", scene).put("hash", hash)
                .put("active", active).put("delivered", wrote.getBoolean("delivered")).put("deliveryPending", wrote.getBoolean("deliveryPending"))
                .put("seq", wrote.getLong("seq")).put("sceneId", active.getString("sceneId")).put("generation", active.getLong("generation"))
                .put("topics", new JSONArray(List.of(TOPIC_SCENE, TOPIC_CONTEXT))).put("historySaved", saveHistory())
                .put("island", islandOut).put("wake", wakeOut);
    }

    private static JSONObject dataFailed(JSONObject answer) throws JSONException {
        return refused("LIVE_MORPH_DATA_FAILED", "livedata refused: " + answer.optString("code", "?") + " " + answer.optString("message", ""))
                .put("livedata", answer);
    }

    /** The ambient event a {@code wakeAgent} trigger hands the hub (AmbientEventHub's standard shape). */
    static JSONObject wakeEvent(String scene, String title, String hash, JSONObject context, String origin) throws JSONException {
        String summary = "Proactive Morph (" + TASK_SCHEMA + "): scene " + scene + ", context " + clip(canonical(context), 600)
                + ". Live data morph.scene/morph.context is set. Standard loop (haipro-live-os skill, references/livemorph.md): "
                + "offer the owner a live subpage for this scene under src/livehome/subpages/, then livemorph/clear when it ends.";
        return new JSONObject().put("source", SOURCE).put("category", "proactive_morph").put("channel", scene)
                .put("title", clip("Proactive · " + title, 200)).put("summary", clip(summary, 1000)).put("priority", "high")
                .put("dedupeKey", "livemorph:" + hash)
                .put("metadata", new JSONObject().put("schema", TASK_SCHEMA).put("scene", scene).put("hash", hash).put("origin", origin));
    }

    // ------------------------------------------------------------------------------------------------ clear

    private JSONObject clear(JSONObject args) throws Exception {
        List<String> topics = new ArrayList<>();
        JSONArray extra = args.optJSONArray("topics");
        if (args.has("topics") && extra == null) return refused("LIVE_MORPH_BAD_TOPICS", "topics must be an array");
        if (extra != null) {
            if (extra.length() > MAX_EXTRA_TOPICS) return refused("LIVE_MORPH_BAD_TOPICS", "at most " + MAX_EXTRA_TOPICS + " extra topics");
            for (int n = 0; n < extra.length(); n++) {
                String topic = extra.optString(n, "");
                if (!LiveDataActions.TOPIC.matcher(topic).matches()) return refused("LIVE_MORPH_BAD_TOPICS", "bad topic " + clip(topic, 70));
                if (!topics.contains(topic)) topics.add(topic);
            }
        }
        String expected = args.has("sceneId") ? args.optString("sceneId", "") : null;
        if ((expected == null) != !args.has("generation")) return refused("LIVE_MORPH_STALE", "pass sceneId and generation together");
        long now = clock.getAsLong();
        JSONObject answer = bus.get().clearScene(expected, args.optLong("generation", -1), topics, now);
        if (!answer.optBoolean("ok")) return "LIVE_MORPH_STALE".equals(answer.optString("code")) ? answer : dataFailed(answer);
        boolean cleared = answer.getBoolean("cleared");
        JSONObject islandOut = signal(answer, cleared);
        fired.clear();
        remember(new JSONObject().put("at", now).put("outcome", "cleared").put("island", islandOut.getBoolean("sent")));
        return answer.put("island", islandOut).put("historySaved", saveHistory());
    }

    /** Only send the latest durable generation after delivery of the pair or tombstone. */
    private JSONObject signal(JSONObject state, boolean request) throws JSONException {
        JSONObject stamp = state.optJSONObject("morph");
        JSONObject out = new JSONObject().put("requested", request).put("sent", false);
        if (!request || stamp == null) return out;
        if (!state.optBoolean("delivered")) return out.put("error", "DELIVERY_PENDING");
        JSONObject active = state.optJSONObject("active");
        JSONObject payload = active == null ? new JSONObject() : new JSONObject(active.toString());
        payload.put("sceneId", stamp.getString("sceneId")).put("generation", stamp.getLong("generation"));
        send(out, () -> signals.island(stamp.getString("op"), payload));
        if (out.optBoolean("sent")) lastSent = stamp.getLong("generation");
        return out;
    }

    private JSONObject acknowledgment(JSONObject stamp) throws JSONException {
        JSONObject out = new JSONObject().put("sent", false).put("received", false).put("presented", JSONObject.NULL);
        if (stamp == null) return out;
        out.put("sent", lastSent == stamp.getLong("generation"));
        try {
            JSONObject ack = signals.receipt();
            if (ack != null && stamp.getString("sceneId").equals(ack.optString("sceneId"))
                    && stamp.getLong("generation") == ack.optLong("generation")
                    && stamp.getString("op").equals(ack.optString("op"))) {
                out.put("sent", true).put("received", true).put("result", clip(ack.optString("result"), 64));
            }
        } catch (Exception failed) {
            out.put("error", "RECEIPT_UNAVAILABLE");
        }
        return out;
    }

    private interface Send { boolean run() throws Exception; }

    private static void send(JSONObject out, Send send) throws JSONException {
        try {
            boolean sent = send.run();
            out.put("sent", sent);
            if (!sent) out.put("error", "SIGNAL_NOT_DELIVERED");
        } catch (Exception e) {
            out.put("error", e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + clip(e.getMessage(), 120)));
        }
    }

    // ------------------------------------------------------------------------------------------------ status, schedule

    private JSONObject status(int limit) throws Exception {
        int n = Math.max(1, Math.min(MAX_RECENT, limit));
        JSONArray latest = new JSONArray();
        for (int i = recent.size() - 1; i >= 0 && latest.length() < n; i--) latest.put(recent.get(i));
        JSONObject view = bus.get().sceneState(clock.getAsLong());
        if (!view.optBoolean("ok")) return dataFailed(view);
        JSONObject ack = acknowledgment(view.optJSONObject("morph"));
        JSONObject active = view.optJSONObject("active");
        if (active != null) active.put("island", active.optBoolean("islandRequested", true) && ack.optBoolean("sent"));
        return new JSONObject().put("ok", true).put("schema", SCHEMA).put("active", active == null ? JSONObject.NULL : active)
                .put("island", ack).put("deliveryPending", view.getBoolean("deliveryPending")).put("seq", view.getLong("seq"))
                .put("schedule", schedule).put("recent", latest).put("cooldownMs", cooldownMs).put("scenes", new JSONArray(SCENES))
                .put("zone", zone.getId());
    }

    private JSONObject schedule(JSONObject args) throws Exception {
        JSONObject next = new JSONObject(schedule.toString());
        if (args.has("enabled")) {
            if (args.optBoolean("enabled", true)) return refused("LIVE_MORPH_BAD_SCHEDULE", "enabled may only be false (all rules off); turn rules on one by one");
            for (String rule : List.of("morning", "evening", "events")) next.getJSONObject(rule).put("enabled", false);
        }
        for (String rule : List.of("morning", "evening")) {
            JSONObject change = args.optJSONObject(rule);
            if (change == null) continue;
            JSONObject into = next.getJSONObject(rule);
            if (change.has("at")) {
                String at = change.optString("at", "");
                if (!CLOCK.matcher(at).matches()) return refused("LIVE_MORPH_BAD_SCHEDULE", rule + ".at must be HH:MM (24 h)");
                into.put("at", at);
            }
            if (change.has("title")) into.put("title", clip(change.optString("title", "").trim(), MAX_TITLE_CHARS));
            if (change.has("enabled")) into.put("enabled", change.optBoolean("enabled"));
        }
        JSONObject events = args.optJSONObject("events");
        if (events != null && events.has("enabled")) next.getJSONObject("events").put("enabled", events.optBoolean("enabled"));
        schedule = next;
        save();
        return new JSONObject().put("ok", true).put("schedule", schedule).put("zone", zone.getId());
    }

    static JSONObject defaultSchedule() {
        try {
            return new JSONObject()
                    .put("morning", new JSONObject().put("enabled", false).put("at", "07:30").put("title", "").put("lastRun", ""))
                    .put("evening", new JSONObject().put("enabled", false).put("at", "21:30").put("title", "").put("lastRun", ""))
                    .put("events", new JSONObject().put("enabled", false));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Fires each enabled morning/evening rule once a day, within {@link #RULE_WINDOW_MS} after its time (a phone that
     * was off at 07:30 does not brief the morning at 23:00). Answers the trigger results, one per rule that fired.
     */
    synchronized List<JSONObject> tick() throws Exception {
        JSONObject view = bus.get().sceneState(clock.getAsLong());
        JSONObject stamp = view.optJSONObject("morph");
        if (stamp != null && !acknowledgment(stamp).optBoolean("received")) signal(view, true);
        List<JSONObject> out = new ArrayList<>();
        ZonedDateTime now = Instant.ofEpochMilli(clock.getAsLong()).atZone(zone);
        LocalDate today = now.toLocalDate();
        for (String rule : List.of("morning", "evening")) {
            JSONObject r = schedule.getJSONObject(rule);
            if (!r.optBoolean("enabled") || today.toString().equals(r.optString("lastRun"))) continue;
            ZonedDateTime at = today.atTime(LocalTime.parse(r.optString("at", rule.equals("morning") ? "07:30" : "21:30"))).atZone(zone);
            long since = now.toInstant().toEpochMilli() - at.toInstant().toEpochMilli();
            if (since < 0 || since > RULE_WINDOW_MS) continue;
            r.put("lastRun", today.toString());
            save();
            JSONObject context = new JSONObject().put("rule", rule).put("date", today.toString()).put("at", r.optString("at"));
            out.add(trigger(new JSONObject().put("scene", rule).put("title", r.optString("title", "")).put("context", context)
                    .put("island", true).put("wakeAgent", true).put("origin", "schedule")));
        }
        return out;
    }

    private void tickLoop() {
        while (true) {
            try {
                Thread.sleep(60_000L);
                tick();
            } catch (InterruptedException stop) {
                return;
            } catch (Exception e) {
                System.err.println("HaiPro livemorph schedule: " + e);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ state

    private void remember(JSONObject entry) {
        recent.add(entry);
        while (recent.size() > MAX_RECENT) recent.remove(0);
    }

    private void restore() {
        try {
            if (!stateFile.isFile()) return;
            JSONObject doc = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
            JSONObject saved = doc.optJSONObject("schedule");
            if (saved != null) {
                for (String rule : List.of("morning", "evening", "events")) {
                    JSONObject r = saved.optJSONObject(rule);
                    if (r == null) continue;
                    JSONObject into = schedule.getJSONObject(rule);
                    into.put("enabled", r.optBoolean("enabled"));
                    if (!rule.equals("events")) {
                        if (CLOCK.matcher(r.optString("at", "")).matches()) into.put("at", r.optString("at"));
                        into.put("title", clip(r.optString("title", ""), MAX_TITLE_CHARS)).put("lastRun", r.optString("lastRun", ""));
                    }
                }
            }
            JSONArray list = doc.optJSONArray("recent");
            for (int n = 0; list != null && n < list.length(); n++) if (list.optJSONObject(n) != null) remember(list.getJSONObject(n));
            JSONObject f = doc.optJSONObject("fired");
            if (f != null) for (Iterator<String> it = f.keys(); it.hasNext(); ) {
                String key = it.next();
                fired.put(key, f.optLong(key));
            }
        } catch (IOException | JSONException damaged) {
            schedule = defaultSchedule();
            recent.clear();
            fired.clear();
        }
    }

    /** This optional journal must not turn an already committed scene into an apparent failure. */
    private boolean saveHistory() {
        try { save(); return true; }
        catch (IOException | JSONException failed) { return false; }
    }

    private void save() throws IOException, JSONException {
        JSONObject f = new JSONObject();
        for (Map.Entry<String, Long> e : fired.entrySet()) f.put(e.getKey(), e.getValue());
        JSONObject doc = new JSONObject().put("schema", SCHEMA).put("schedule", schedule)
                .put("recent", new JSONArray(recent)).put("fired", f);
        File dir = stateFile.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, ".state.json.tmp");
        Files.write(tmp.toPath(), doc.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    static String defaultTitle(String scene) {
        switch (scene) {
            case "flight": return "航班出发";
            case "focus": return "专注模式";
            case "morning": return "早安";
            case "evening": return "晚间";
            default: return "当前场景";
        }
    }

    /** JSON text with every object's keys sorted, so the same content always hashes the same. */
    static String canonical(Object value) throws JSONException {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            TreeSet<String> keys = new TreeSet<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            for (String key : keys) {
                if (!first) out.append(',');
                first = false;
                out.append(JSONObject.quote(key)).append(':').append(canonical(object.get(key)));
            }
            return out.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder out = new StringBuilder("[");
            for (int n = 0; n < array.length(); n++) {
                if (n > 0) out.append(',');
                out.append(canonical(array.get(n)));
            }
            return out.append(']').toString();
        }
        String text = new JSONArray().put(value).toString();
        return text.substring(1, text.length() - 1);
    }

    static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format("%02x", b & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String clip(String text, int max) {
        if (text == null) return "";
        return text.codePointCount(0, text.length()) <= max ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }

    private static JSONObject refused(String code, String message) throws JSONException {
        return new JSONObject().put("ok", false).put("code", code).put("message", message);
    }
}
