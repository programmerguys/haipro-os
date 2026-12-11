// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * {@code livedata/*}: the broker's half of the Living OS live data bus ({@code haipro.live-data/1}). An Agent moves a
 * live surface's numbers here (a flight's gate, a countdown, focus state, the island's line) without touching its
 * code: {@code liveui/*} writes a surface once, {@code livedata/set} updates it in about a second.
 *
 * <ul>
 *   <li>{@code livedata/set {topic, value, ttlMs?}}: {@code value} is any JSON value; {@code null} clears the topic.</li>
 *   <li>{@code livedata/get {topic}}, {@code livedata/list}, {@code livedata/clear {topic?}} (no topic: all),
 *       {@code livedata/status}.</li>
 * </ul>
 *
 * <p>The whole bus is one small document, kept in {@code <haipro>/livedata/bus.json} (it survives a broker restart)
 * and delivered by rename to TakuAgent's {@code files/live_data/bus.json} (LiveDataBridgeModule.kt follows it). Each
 * delivery has a larger {@code seq}; a new broker process has a new {@code boot}, so a reader re-aligns. A delivery
 * that cannot happen yet (the app never ran, so its directory is missing) is retried on the next call.
 *
 * <p>Limits mirror the app (LiveDataBus.kt, src/liveshell/liveDataStore.ts): topic {@code [a-z][a-z0-9_.-]{0,63}},
 * at most 64 topics, a value of at most 8 KB of JSON, a ttl of at most 7 days.
 */
final class LiveDataActions implements LiveOsFamilies.Family {
    static final String SCHEMA = "haipro.live-data/1";
    static final String DELIVERY_DIR = "/data/user/0/org.agentos.agent/files/live_data";
    static final Pattern TOPIC = Pattern.compile("[a-z][a-z0-9_.-]{0,63}");
    static final int MAX_TOPICS = 64;
    static final int MAX_VALUE_CHARS = 8 * 1024;
    static final long MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000;

    /** Where a snapshot goes: the file transport on the phone, a recorder in host tests. */
    interface Sink {
        /** Delivers once; false when it should be retried later. */
        boolean deliver(byte[] utf8) throws Exception;
    }

    private final File stateFile;
    private final Sink sink;
    private final LongSupplier clock;
    private final String boot = Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
    private final Map<String, JSONObject> topics = new LinkedHashMap<>();
    private long seq;
    private boolean pending;
    private String lastError = "";

    LiveDataActions(File haiproDirectory) throws Exception {
        this(new File(haiproDirectory, "livedata"), defaultSink(), System::currentTimeMillis);
    }

    LiveDataActions(File stateDirectory, Sink sink, LongSupplier clock) {
        this.stateFile = new File(stateDirectory, "bus.json");
        this.sink = sink;
        this.clock = clock;
        restore();
        pending = !topics.isEmpty();
    }

    /** LiveDataDelivery (the Live Policy Bus file transport) by name, so host tests compile without it. */
    private static Sink defaultSink() throws Exception {
        Class<?> type = Class.forName("org.agentos.lab.LiveDataDelivery");
        return (Sink) type.getDeclaredMethod("sink", String.class).invoke(null, DELIVERY_DIR);
    }

    @Override
    public synchronized JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec.optJSONObject("args") != null ? spec.optJSONObject("args") : spec;
        dropExpired();
        switch (action) {
            case "livedata/set": return set(args);
            case "livedata/get": return get(args.optString("topic", ""));
            case "livedata/list": return list();
            case "livedata/clear": return clear(args.optString("topic", ""));
            case "livedata/status": flush(); return status();
            default: return refused("UNKNOWN_ACTION", action);
        }
    }

    private JSONObject set(JSONObject args) throws Exception {
        String topic = args.optString("topic", "");
        if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
        if (!args.has("value") || args.isNull("value")) {
            topics.remove(topic);
            return changed(topic, null);
        }
        Object value = args.get("value");
        if (value instanceof String && args.optBoolean("json", false)) {
            try { value = new JSONTokener((String) value).nextValue(); } catch (JSONException e) { return refused("BAD_VALUE", "value is not JSON"); }
        }
        if (jsonLength(value) > MAX_VALUE_CHARS) return refused("VALUE_TOO_LARGE", "at most " + MAX_VALUE_CHARS + " characters of JSON");
        if (!topics.containsKey(topic) && topics.size() >= MAX_TOPICS) return refused("TOO_MANY_TOPICS", "at most " + MAX_TOPICS + " topics");
        long ttl = Math.max(0, Math.min(MAX_TTL_MS, args.optLong("ttlMs", 0)));
        String source = args.optString("source", "agent").replaceAll("[^A-Za-z0-9_.:-]", "");
        if (source.isEmpty()) source = "agent";
        JSONObject entry = new JSONObject().put("value", value).put("at", clock.getAsLong()).put("ttlMs", ttl)
                .put("source", source.substring(0, Math.min(32, source.length())));
        topics.remove(topic);
        topics.put(topic, entry);
        return changed(topic, entry);
    }

    private JSONObject get(String topic) throws JSONException {
        if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
        JSONObject entry = topics.get(topic);
        return new JSONObject().put("ok", true).put("topic", topic).put("entry", entry == null ? JSONObject.NULL : entry);
    }

    private JSONObject list() throws JSONException {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, JSONObject> e : topics.entrySet()) out.put(e.getKey(), e.getValue());
        return new JSONObject().put("ok", true).put("topics", out).put("count", topics.size());
    }

    private JSONObject clear(String topic) throws Exception {
        if (topic.isEmpty()) {
            topics.clear();
            return changed("*", null);
        }
        if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
        topics.remove(topic);
        return changed(topic, null);
    }

    private JSONObject changed(String topic, JSONObject entry) throws Exception {
        seq++;
        persist();
        pending = true;
        flush();
        return new JSONObject().put("ok", true).put("topic", topic).put("entry", entry == null ? JSONObject.NULL : entry)
                .put("seq", seq).put("delivered", !pending).put("error", lastError.isEmpty() ? JSONObject.NULL : lastError);
    }

    private JSONObject status() throws JSONException {
        return new JSONObject().put("ok", true).put("schema", SCHEMA).put("seq", seq).put("boot", boot)
                .put("topics", topics.size()).put("delivered", !pending).put("error", lastError.isEmpty() ? JSONObject.NULL : lastError);
    }

    /** The document the app reads. */
    JSONObject snapshot() throws JSONException {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, JSONObject> e : topics.entrySet()) out.put(e.getKey(), e.getValue());
        return new JSONObject().put("schema", SCHEMA).put("seq", seq).put("boot", boot).put("at", clock.getAsLong()).put("topics", out);
    }

    private void flush() {
        if (!pending) return;
        try {
            if (sink.deliver(snapshot().toString().getBytes(StandardCharsets.UTF_8))) { pending = false; lastError = ""; }
            else lastError = "DELIVERY_PENDING";
        } catch (Exception e) {
            lastError = "DELIVERY_FAILED: " + e.getClass().getSimpleName();
        }
    }

    private void dropExpired() throws JSONException {
        long now = clock.getAsLong();
        boolean dropped = false;
        for (Iterator<Map.Entry<String, JSONObject>> it = topics.entrySet().iterator(); it.hasNext(); ) {
            JSONObject entry = it.next().getValue();
            long ttl = entry.optLong("ttlMs", 0);
            if (ttl > 0 && now >= entry.optLong("at", 0) + ttl) { it.remove(); dropped = true; }
        }
        if (dropped) { seq++; pending = true; try { persist(); } catch (IOException | JSONException ignored) { /* retried on the next write */ } }
    }

    private void restore() {
        try {
            if (!stateFile.isFile()) return;
            JSONObject doc = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
            seq = Math.max(0, doc.optLong("seq", 0));
            JSONObject saved = doc.optJSONObject("topics");
            if (saved == null) return;
            for (Iterator<String> names = saved.keys(); names.hasNext(); ) {
                String name = names.next();
                if (topics.size() >= MAX_TOPICS) break;
                JSONObject entry = saved.optJSONObject(name);
                if (TOPIC.matcher(name).matches() && entry != null && entry.has("value")) topics.put(name, entry);
            }
        } catch (IOException | JSONException e) {
            topics.clear();
        }
    }

    private void persist() throws IOException, JSONException {
        File dir = stateFile.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, ".bus.json.tmp");
        Files.write(tmp.toPath(), snapshot().toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** JSON text length of [value]; Android's org.json has no valueToString, so it goes through an array. */
    private static int jsonLength(Object value) {
        String text = new org.json.JSONArray().put(value).toString();
        return text.length() - 2;
    }

    private static JSONObject refused(String code, String message) throws JSONException {
        return new JSONObject().put("ok", false).put("code", code).put("message", message);
    }
}
