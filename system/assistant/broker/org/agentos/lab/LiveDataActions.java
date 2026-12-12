// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.TreeSet;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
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
    static final String SCENE = "morph.scene", CONTEXT = "morph.context";
    private Map<String, JSONObject> topics = new LinkedHashMap<>();
    /** Last intended island transition, including a tombstone after clear. Same atomic file as the pair. */
    private JSONObject morph;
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
        pending = stateFile.isFile(); // an empty snapshot can be a clear not delivered before the restart
    }

    /** LiveDataDelivery (the Live Policy Bus file transport) by name, so host tests compile without it. */
    private static Sink defaultSink() throws Exception {
        Class<?> type = Class.forName("org.agentos.lab.LiveDataDelivery");
        return (Sink) type.getDeclaredMethod("sink", String.class).invoke(null, DELIVERY_DIR);
    }

    @Override
    public synchronized JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec.optJSONObject("args") != null ? spec.optJSONObject("args") : spec;
        long now = clock.getAsLong();
        switch (action) {
            case "livedata/set": return set(args, now);
            case "livedata/clear": return clear(args.optString("topic", ""), now);
            case "livedata/get": case "livedata/list": case "livedata/status": {
                JSONObject synced = sync(now);
                if (!synced.getBoolean("ok")) return synced;
                if (action.equals("livedata/get")) {
                    String topic = args.optString("topic", "");
                    if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
                    return new JSONObject().put("ok", true).put("topic", topic)
                            .put("entry", topics.containsKey(topic) ? copy(topics.get(topic)) : JSONObject.NULL);
                }
                if (action.equals("livedata/list")) return synced.put("count", topics.size()).put("topics", copy(new JSONObject(topics)));
                return synced;
            }
            default: return refused("UNKNOWN_ACTION", action);
        }
    }

    private static JSONObject copy(JSONObject obj) throws JSONException { return new JSONObject(obj.toString()); }

    private static boolean managed(String topic) { return SCENE.equals(topic) || CONTEXT.equals(topic); }

    private static JSONObject entry(Object value, long now, long ttl, String source) throws JSONException {
        return new JSONObject().put("value", value).put("at", now).put("ttlMs", ttl).put("source", source);
    }

    private JSONObject set(JSONObject args, long now) throws Exception {
        String topic = args.optString("topic", "");
        if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
        if (managed(topic)) return refused("SCENE_TOPIC_MANAGED", "use livemorph/trigger or livemorph/clear");
        if (!args.has("value") || args.isNull("value")) return clear(topic, now);
        Object value = args.get("value");
        if (value instanceof String && args.optBoolean("json", false)) {
            try { value = new JSONTokener((String) value).nextValue(); } catch (JSONException e) { return refused("BAD_VALUE", "value is not JSON"); }
            if (value == null || value == JSONObject.NULL) return clear(topic, now);
        }
        if (jsonLength(value) > MAX_VALUE_CHARS) return refused("VALUE_TOO_LARGE", "at most " + MAX_VALUE_CHARS + " characters of JSON");
        long ttl = Math.max(0, Math.min(MAX_TTL_MS, args.optLong("ttlMs", 0)));
        String source = args.optString("source", "agent").replaceAll("[^A-Za-z0-9_.:-]", "");
        if (source.isEmpty()) source = "agent";
        JSONObject item = copy(entry(value, now, ttl, source.substring(0, Math.min(32, source.length()))));
        Map<String, JSONObject> next = live(now);
        next.put(topic, item); // an independent write releases any prior scene ownership
        return commit(next, null, now).put("topic", topic).put("entry", copy(item));
    }

    private JSONObject clear(String topic, long now) throws Exception {
        if (managed(topic)) return refused("SCENE_TOPIC_MANAGED", "use livemorph/clear");
        Map<String, JSONObject> next = live(now);
        if (topic.isEmpty()) next.clear();
        else {
            if (!TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", "topic must match " + TOPIC.pattern());
            next.remove(topic);
        }
        return commit(next, null, now).put("topic", topic.isEmpty() ? "*" : topic).put("entry", JSONObject.NULL);
    }

    /** Internal API. Production calls use the same installed family and lock as ordinary livedata writers. */
    synchronized JSONObject putScene(JSONObject scene, JSONObject context, JSONObject data, boolean island, long now, long ttl) throws Exception {
        Map<String, JSONObject> next = live(now);
        discardOwned(next, morph);
        JSONObject stamp = new JSONObject().put("sceneId", boot + "-" + (seq + 1)).put("generation", seq + 1)
                .put("op", island ? "show" : "clear");
        JSONObject value = copy(scene).put("sceneId", stamp.getString("sceneId")).put("generation", seq + 1)
                .put("islandRequested", island);
        next.put(SCENE, entry(value, now, ttl, "livemorph").put("sceneId", stamp.getString("sceneId")).put("generation", seq + 1));
        next.put(CONTEXT, entry(copy(context), now, ttl, "livemorph").put("sceneId", stamp.getString("sceneId")).put("generation", seq + 1));
        for (Iterator<String> it = data.keys(); it.hasNext();) {
            String topic = it.next();
            if (managed(topic) || !TOPIC.matcher(topic).matches()) return refused("BAD_TOPIC", topic);
            if (data.isNull(topic)) return refused("BAD_VALUE", topic);
            Object extra = data.get(topic);
            if (jsonLength(extra) > MAX_VALUE_CHARS) return refused("VALUE_TOO_LARGE", topic);
            next.put(topic, copy(entry(extra, now, ttl, "livemorph"))
                    .put("sceneId", stamp.getString("sceneId")).put("generation", seq + 1));
        }
        JSONObject result = commit(next, stamp, now);
        if (result.optBoolean("ok")) result.put("active", active(now));
        return result;
    }

    private static boolean owned(JSONObject item, JSONObject stamp) {
        return item != null && stamp != null && item.optString("sceneId").equals(stamp.optString("sceneId"))
                && item.optLong("generation", -1) == stamp.optLong("generation", -2);
    }

    private static void discardOwned(Map<String, JSONObject> next, JSONObject stamp) {
        if (stamp != null) next.entrySet().removeIf(e -> owned(e.getValue(), stamp));
    }

    synchronized JSONObject clearScene(String expectedId, long expectedGeneration, List<String> extras, long now) throws Exception {
        Map<String, JSONObject> next = live(now);
        JSONObject scene = next.get(SCENE);
        if (expectedId != null && (scene == null || morph == null || !expectedId.equals(morph.optString("sceneId"))
                || expectedGeneration != morph.optLong("generation", -1))) {
            return refused("LIVE_MORPH_STALE", "the active scene has changed");
        }
        JSONArray cleared = new JSONArray(), skipped = new JSONArray();
        for (String name : extras) if (!managed(name) && next.containsKey(name) && !owned(next.get(name), morph)) skipped.put(name);
        if (scene != null) {
            for (String key : next.keySet()) if (managed(key) || owned(next.get(key), morph)) cleared.put(key);
            next.remove(SCENE);
            next.remove(CONTEXT);
            discardOwned(next, morph);
        }
        JSONObject answer = scene != null || next.size() != topics.size() ? commit(next, null, now) : sync(now);
        if (!answer.optBoolean("ok")) return answer;
        return answer.put("cleared", scene != null).put("topics", cleared).put("skippedTopics", skipped)
                .put("failedTopics", new JSONArray());
    }

    /** Rebuild active from the one durable snapshot. No reads of livemorph/state.json for these values. */
    synchronized JSONObject sceneState(long now) throws Exception {
        JSONObject answer = sync(now);
        if (!answer.optBoolean("ok")) return answer;
        return answer.put("active", active(now));
    }

    /** Read-only preflight. Do not publish expired values separately from a following scene transaction. */
    synchronized Object active(long now) throws JSONException {
        Map<String, JSONObject> current = live(now);
        if (!current.containsKey(SCENE)) return JSONObject.NULL;
        return copy(current.get(SCENE).getJSONObject("value")).put("context", copy(current.get(CONTEXT).getJSONObject("value")));
    }

    private JSONObject status() throws JSONException {
        return new JSONObject().put("ok", true).put("schema", SCHEMA).put("seq", seq).put("boot", boot)
                .put("topics", topics.size()).put("delivered", !pending).put("deliveryPending", pending)
                .put("morph", morph == null ? JSONObject.NULL : copy(morph))
                .put("error", lastError.isEmpty() ? JSONObject.NULL : lastError);
    }

    private Map<String, JSONObject> live(long now) {
        Map<String, JSONObject> next = new LinkedHashMap<>();
        for (Map.Entry<String, JSONObject> e : topics.entrySet()) {
            JSONObject item = e.getValue();
            long ttl = item.optLong("ttlMs");
            if (ttl <= 0 || now < item.optLong("at") + ttl) next.put(e.getKey(), item);
        }
        sanitizePair(next);
        return next;
    }

    /** Older versions could die between writes. A partial or mismatched pair must never become active. */
    private static void sanitizePair(Map<String, JSONObject> next) {
        JSONObject a = next.get(SCENE), b = next.get(CONTEXT);
        if (a == null && b == null) return;
        if (a == null || b == null || a.optJSONObject("value") == null || b.optJSONObject("value") == null
                || a.optLong("ttlMs") != b.optLong("ttlMs") || a.optLong("at") != b.optLong("at")) {
            next.remove(SCENE);
            next.remove(CONTEXT);
        }
    }

    private JSONObject sync(long now) throws Exception {
        Map<String, JSONObject> next = live(now);
        if (next.size() != topics.size()) return commit(next, null, now);
        if (pending) flush(document(topics, morph, seq, now).toString().getBytes(StandardCharsets.UTF_8));
        return status();
    }

    private JSONObject document(Map<String, JSONObject> entries, JSONObject transition, long revision, long now) throws JSONException {
        return new JSONObject().put("schema", SCHEMA).put("seq", revision).put("boot", boot).put("at", now)
                .put("morph", transition == null ? JSONObject.NULL : transition).put("topics", new JSONObject(entries));
    }

    synchronized JSONObject snapshot() throws JSONException { return copy(document(topics, morph, seq, clock.getAsLong())); }

    private JSONObject commit(Map<String, JSONObject> next, JSONObject transition, long now) throws JSONException {
        if (next.size() > MAX_TOPICS) return refused("TOO_MANY_TOPICS", "at most " + MAX_TOPICS + " topics");
        if (transition == null) {
            transition = morph;
            if (topics.containsKey(SCENE) && !next.containsKey(SCENE)) {
                transition = new JSONObject().put("sceneId", morph == null ? boot + "-legacy" : morph.optString("sceneId"))
                        .put("generation", seq + 1).put("op", "clear");
            }
        }
        byte[] bytes = document(next, transition, seq + 1, now).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024 * 1024) return refused("DOCUMENT_TOO_LARGE", "live bus exceeds 1 MiB");
        try {
            persist(bytes);
        } catch (IOException e) {
            return refused("LIVE_DATA_STORE_FAILED", "could not persist the live data snapshot");
        }
        topics = next;
        morph = transition;
        seq++;
        pending = true;
        flush(bytes);
        return status();
    }

    private void flush(byte[] bytes) {
        try {
            if (sink.deliver(bytes)) { pending = false; lastError = ""; }
            else lastError = "DELIVERY_PENDING";
        } catch (Exception e) {
            lastError = "DELIVERY_FAILED: " + e.getClass().getSimpleName();
        }
    }

    private void restore() {
        try {
            if (!stateFile.isFile()) return;
            JSONObject doc = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
            seq = Math.max(0, doc.optLong("seq", 0));
            morph = doc.optJSONObject("morph");
            JSONObject saved = doc.optJSONObject("topics");
            if (saved == null) return;
            for (Iterator<String> names = saved.keys(); names.hasNext();) {
                String name = names.next();
                if (topics.size() >= MAX_TOPICS) break;
                JSONObject item = saved.optJSONObject(name);
                if (TOPIC.matcher(name).matches() && item != null && !item.isNull("value")) topics.put(name, item);
            }
            checkRestoredScene();
            sanitizePair(topics);
        } catch (IOException | JSONException e) {
            topics.clear();
            morph = null;
        }
    }

    /** The two pre-transaction writes had separate timestamps. Only join them if the old content hash agrees. */
    private void checkRestoredScene() throws JSONException {
        JSONObject a = topics.get(SCENE), b = topics.get(CONTEXT);
        if (a == null && b == null) return;
        JSONObject scene = a == null ? null : a.optJSONObject("value");
        JSONObject context = b == null ? null : b.optJSONObject("value");
        if (scene != null && context != null && a.optLong("ttlMs") == b.optLong("ttlMs")) {
            if (morph != null) {
                if (owned(scene, morph) && owned(a, morph) && owned(b, morph) && a.optLong("at") == b.optLong("at")) return;
            } else if (!scene.has("sceneId") && !scene.has("generation") && !a.has("sceneId") && !b.has("sceneId")
                    && !a.has("generation") && !b.has("generation")) {
                String expected = sha256(scene.optString("scene") + "\n" + scene.optString("title") + "\n" + canonical(context)).substring(0, 16);
                if (expected.equals(scene.optString("hash"))) {
                    long start = Math.min(a.optLong("at"), b.optLong("at"));
                    a.put("at", start);
                    b.put("at", start);
                    return;
                }
            }
        }
        // No usable pair. Do not let any tagged metadata make this look like a committed show.
        discardOwned(topics, morph);
        topics.remove(SCENE);
        topics.remove(CONTEXT);
        morph = null;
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

    private void persist(byte[] bytes) throws IOException {
        File dir = stateFile.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, ".bus.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        // Rename is the commit point. As in LivePolicyHosts, sync the directory where the filesystem supports it.
        try (FileChannel channel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException unsupported) {
            // The renamed document must still be reflected in memory.
        }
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
