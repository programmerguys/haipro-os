package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Durable proactive event bus: bindings (source x matchKey subscriptions owned by one conversation), an
 * event log with idempotent deduplication, three delivery cadences, one-shot waits and cron bindings.
 *
 * <p>The bus is mechanical by design. It verifies the producer, deduplicates, runs timers and routes by
 * exact binding; it never reads what a payload says. What an event means is decided by the woken agent.
 * Every mutation is committed to {@link Persistence} before it becomes visible, so a broker restart resumes
 * pending timers, buffers, waits and half-created wake jobs. Methods are synchronized: tool calls, native
 * control requests and the TaskBroker loop share one instance.
 */
final class ProactiveEventBus {
    interface Persistence {
        /** The last committed state, or null when none exists yet. */
        JSONObject load() throws Exception;
        void save(JSONObject state) throws Exception;
    }

    /** Who is asking. Agents act only inside their own conversation; the user surface sees every conversation. */
    record Caller(boolean isUser, String threadId) {
        static Caller user() { return new Caller(true, null); }
        static Caller agent(String threadId) { requireThread(threadId); return new Caller(false, threadId); }
    }

    static final int VERSION = 1;
    static final String ANY_KEY = "*";
    static final String SOURCE_CRON = "cron", SOURCE_TIMER = "timer", SOURCE_THREAD = "thread";
    static final Set<String> RESERVED_SOURCES = Set.of(SOURCE_CRON, SOURCE_TIMER, SOURCE_THREAD);
    static final Set<String> CADENCES = Set.of("immediate", "batch", "silent_buffer");
    /** Permission modes any binding, wait or confirmed proposal may run with. `full` is never one of them. */
    static final Set<String> PERMISSION_MODES = Set.of("readOnly", "ask");
    /**
     * The only wakes that may also run `full`: a first-party delegate callback ({@link #delegateWake}), the one-shot
     * `remote_delegate` wait {@link RemoteDelegateManager} arms for a conversation that delegated work itself.
     */
    static final Set<String> DELEGATE_WAKE_PERMISSION_MODES = Set.of("readOnly", "ask", "full");
    static final long MAX_DEBOUNCE_MS = 10_000, IMMEDIATE_CEILING_MS = 30_000;
    static final long MIN_BATCH_MS = 10_000, MAX_BATCH_MS = 6 * 3_600_000L;
    static final long MIN_QUIET_MS = 5_000, MAX_QUIET_MS = 3_600_000L;
    static final long MIN_WAIT_MS = 60_000, MAX_WAIT_MS = 24 * 3_600_000L;
    static final long PROPOSAL_TTL_MS = 24 * 3_600_000L, CRON_CATCH_UP_MS = 30 * 60_000L;
    static final long MIN_SNOOZE_MS = 60_000, MAX_SNOOZE_MS = 24 * 3_600_000L;
    /** Wake states of a proposal that still waits for the user (asking now, or snoozed until later). */
    static final Set<String> OPEN_PROPOSAL = Set.of("proposed", "snoozed");
    static final long RETAIN_MS = 7 * 24 * 3_600_000L, PRUNE_EVERY_MS = 60_000;
    static final int MAX_EVENTS_PER_WAKE = 50, MAX_BUFFERED_PER_THREAD = 200;
    static final int MAX_BINDINGS_PER_THREAD = 32, MAX_BINDINGS = 256, MAX_EVENTS = 1000, MAX_DEDUPE = 4096;
    static final int MAX_PAYLOAD_BYTES = 8192, MAX_PAYLOAD_DEPTH = 8;
    static final int SOURCE_EVENTS_PER_MINUTE = 120, THREAD_EMITS_PER_HOUR = 30, AGENT_WAIT_WAKES_PER_DAY = 24;
    /** Above this size settled history is compacted away and new events are refused (backpressure), so the
     *  store never reaches the hard file limit and removals, clears and timers can always commit. */
    static final int SOFT_STORE_CHARS = 3_000_000;

    private final Persistence persistence;
    private final LongSupplier clock;
    private final ZoneId defaultZone;
    private JSONObject state;
    private long lastPrune;
    /** Producer rate windows are kept in memory only: a restart never needs to replay them. */
    private final Map<String, List<Long>> sourceWindows = new HashMap<>();

    ProactiveEventBus(Persistence persistence, LongSupplier clock, ZoneId defaultZone) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        this.defaultZone = defaultZone;
        JSONObject loaded = persistence.load();
        state = loaded == null ? empty() : validate(loaded);
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("nextSeq", 1).put("bindings", new JSONObject())
                .put("events", new JSONArray()).put("deliveries", new JSONArray()).put("dedupe", new JSONObject())
                .put("wakes", new JSONArray()).put("emits", new JSONObject()).put("agentWakes", new JSONObject());
    }

    private static JSONObject validate(JSONObject loaded) throws Exception {
        if (loaded.optInt("version") != VERSION) throw new IllegalStateException("EVENT_STORE_UNSUPPORTED_VERSION");
        for (String key : new String[]{"bindings", "dedupe", "emits", "agentWakes"}) loaded.getJSONObject(key);
        for (String key : new String[]{"events", "deliveries", "wakes"}) loaded.getJSONArray(key);
        loaded.getLong("nextSeq");
        return loaded;
    }

    // ---------------------------------------------------------------- validation helpers

    static void requireThread(String threadId) {
        if (threadId == null || !threadId.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("EVENT_THREAD_INVALID");
    }

    static String source(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_.-]{1,63}")) throw new IllegalArgumentException("EVENT_SOURCE_INVALID");
        return value;
    }

    static String matchKey(String value, boolean allowAny) {
        if (allowAny && ANY_KEY.equals(value)) return value;
        if (value == null || !value.matches("[A-Za-z0-9_.:@/+=-]{1,120}")) throw new IllegalArgumentException("EVENT_MATCH_KEY_INVALID");
        return value;
    }

    static String dedupeKey(String value) {
        if (value == null || value.isEmpty()) return "";
        if (value.length() > 200 || !value.matches("[\\x21-\\x7e]+")) throw new IllegalArgumentException("EVENT_DEDUPE_KEY_INVALID");
        return value;
    }

    /** One display line: control characters removed, bounded. Labels never carry event content. */
    static String line(String value, int max) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(c -> { if (!Character.isISOControl(c)) out.appendCodePoint(c); });
        String text = out.toString().trim();
        if (text.length() > max) throw new IllegalArgumentException("EVENT_TEXT_TOO_LONG");
        return text;
    }

    static Object payload(Object value) throws Exception {
        Object copy = value == null ? new JSONObject() : value;
        if (copy instanceof JSONObject object) copy = new JSONObject(object.toString());
        else if (copy instanceof JSONArray array) copy = new JSONArray(array.toString());
        else if (!(copy instanceof String || copy instanceof Number || copy instanceof Boolean || copy == JSONObject.NULL))
            throw new IllegalArgumentException("EVENT_PAYLOAD_INVALID");
        depth(copy, 0);
        if (ProactiveEventContext.canonical(copy).getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES)
            throw new IllegalArgumentException("EVENT_PAYLOAD_TOO_LARGE");
        return copy;
    }

    private static void depth(Object value, int level) throws Exception {
        if (level > MAX_PAYLOAD_DEPTH) throw new IllegalArgumentException("EVENT_PAYLOAD_TOO_DEEP");
        if (value instanceof JSONObject object) for (Iterator<String> it = object.keys(); it.hasNext(); ) depth(object.get(it.next()), level + 1);
        if (value instanceof JSONArray array) for (int i = 0; i < array.length(); i++) depth(array.get(i), level + 1);
    }

    private static long ranged(JSONObject spec, String key, long fallback, long min, long max) throws Exception {
        if (!spec.has(key) || spec.isNull(key)) return fallback;
        Object raw = spec.get(key);
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue()) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        long value = n.longValue();
        if (value != 0 && (value < min || value > max)) throw new IllegalArgumentException("EVENT_FIELD_OUT_OF_RANGE");
        return value;
    }

    private JSONObject doNotDisturb(Object raw) throws Exception {
        if (raw == null || raw == JSONObject.NULL) return null;
        if (!(raw instanceof JSONObject spec)) throw new IllegalArgumentException("EVENT_DND_INVALID");
        String start = spec.optString("start"), end = spec.optString("end"), zone = spec.optString("timeZone", defaultZone.getId());
        try { LocalTime.parse(start); LocalTime.parse(end); ZoneId.of(zone); }
        catch (Exception invalid) { throw new IllegalArgumentException("EVENT_DND_INVALID"); }
        if (start.length() != 5 || end.length() != 5 || start.equals(end)) throw new IllegalArgumentException("EVENT_DND_INVALID");
        return new JSONObject().put("start", start).put("end", end).put("timeZone", zone);
    }

    // ---------------------------------------------------------------- commit discipline

    private interface Change<T> { T apply(JSONObject next) throws Exception; }

    /** Mutate a copy, persist it, then publish it; a failed save leaves the previous state in force. */
    private <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        if (next.toString().length() > SOFT_STORE_CHARS) compact(next);
        persistence.save(next);
        state = next;
        return result;
    }

    private long seq(JSONObject next) throws Exception {
        long value = next.getLong("nextSeq");
        next.put("nextSeq", value + 1);
        return value;
    }

    // ---------------------------------------------------------------- bindings

    private static JSONObject owned(JSONObject next, Caller caller, String id) throws Exception {
        JSONObject binding = next.getJSONObject("bindings").optJSONObject(id == null ? "" : id);
        // Another conversation's binding is reported exactly like a missing one.
        if (binding == null || !caller.isUser() && !binding.getString("threadId").equals(caller.threadId()))
            throw new IllegalArgumentException("EVENT_BINDING_NOT_FOUND");
        return binding;
    }

    private static int bindingsOf(JSONObject next, String threadId) {
        int count = 0;
        for (Iterator<String> it = next.optJSONObject("bindings").keys(); it.hasNext(); )
            if (next.optJSONObject("bindings").optJSONObject(it.next()).optString("threadId").equals(threadId)) count++;
        return count;
    }

    /**
     * Create or update a binding. The user surface may preauthorize automatic wakes and choose `ask`
     * permission; an agent's persistent bindings always become proposals that the user confirms per wake,
     * and an agent may modify only bindings it created.
     */
    synchronized JSONObject setBinding(Caller caller, JSONObject spec) throws Exception {
        return change(next -> {
            long now = clock.getAsLong();
            String id = spec.optString("id");
            JSONObject before = id.isEmpty() ? null : owned(next, caller, id);
            if (before != null && !caller.isUser() && !"agent".equals(before.optString("createdBy")))
                throw new SecurityException("EVENT_BINDING_USER_OWNED");
            if (before != null && spec.has("expectedRevision") && spec.getLong("expectedRevision") != before.getLong("revision"))
                throw new IllegalStateException("EVENT_BINDING_STALE_REVISION");
            if (before != null && before.optBoolean("once")) throw new IllegalArgumentException("EVENT_WAIT_IMMUTABLE");
            String threadId = caller.isUser() ? (before != null ? before.getString("threadId") : spec.optString("threadId")) : caller.threadId();
            requireThread(threadId);
            JSONObject cronSpec = spec.optJSONObject("cron");
            boolean cronBinding = cronSpec != null || before != null && before.has("cron");
            String source = cronBinding ? SOURCE_CRON : source(spec.optString("source", before == null ? null : before.getString("source")));
            if (!cronBinding && (SOURCE_CRON.equals(source) || SOURCE_TIMER.equals(source)))
                throw new IllegalArgumentException("EVENT_SOURCE_RESERVED");
            if (before != null && !before.getString("source").equals(source)) throw new IllegalArgumentException("EVENT_BINDING_SOURCE_IMMUTABLE");
            if (!caller.isUser() && ProactiveEventSources.userGrantOnly(source)) throw new SecurityException("EVENT_SOURCE_USER_GRANT_REQUIRED");
            String cadence = spec.optString("cadence", before == null ? "immediate" : before.getString("cadence"));
            if (!CADENCES.contains(cadence)) throw new IllegalArgumentException("EVENT_CADENCE_INVALID");
            if (before == null) {
                if (next.getJSONObject("bindings").length() >= MAX_BINDINGS || bindingsOf(next, threadId) >= MAX_BINDINGS_PER_THREAD)
                    throw new IllegalStateException("EVENT_BINDING_CAPACITY");
                id = "bnd_" + seq(next);
            }
            String key = cronBinding ? id : matchKey(spec.optString("matchKey", before == null ? null : before.getString("matchKey")), true);
            String authorization = before == null ? "proposal" : before.getString("authorization");
            String permission = before == null ? "readOnly" : before.getString("permissionMode");
            if (caller.isUser()) {
                authorization = spec.optString("authorization", before == null ? "preauthorized" : authorization);
                permission = spec.optString("permissionMode", permission);
            } else if (spec.has("authorization") && !"proposal".equals(spec.optString("authorization")) || spec.has("permissionMode") && !"readOnly".equals(spec.optString("permissionMode"))) {
                throw new SecurityException("EVENT_AUTHORIZATION_USER_ONLY");
            }
            if (!Set.of("preauthorized", "proposal").contains(authorization)) throw new IllegalArgumentException("EVENT_AUTHORIZATION_INVALID");
            if (!PERMISSION_MODES.contains(permission)) throw new IllegalArgumentException("EVENT_PERMISSION_MODE_INVALID");
            JSONObject base = before == null ? new JSONObject() : before;
            long debounce = ranged(spec, "debounceMs", base.optLong("debounceMs"), 1, MAX_DEBOUNCE_MS);
            long batch = ranged(spec, "batchWindowMs", base.optLong("batchWindowMs"), MIN_BATCH_MS, MAX_BATCH_MS);
            long quiet = ranged(spec, "quietWindowMs", base.optLong("quietWindowMs"), MIN_QUIET_MS, MAX_QUIET_MS);
            if ("batch".equals(cadence) && batch == 0 && quiet == 0) batch = 60_000;
            JSONObject binding = new JSONObject().put("id", id).put("threadId", threadId).put("source", source).put("matchKey", key)
                    .put("cadence", cadence).put("debounceMs", "immediate".equals(cadence) ? debounce : 0)
                    .put("batchWindowMs", "batch".equals(cadence) ? batch : 0).put("quietWindowMs", "batch".equals(cadence) ? quiet : 0)
                    .put("authorization", authorization).put("permissionMode", permission)
                    .put("label", line(spec.has("label") ? spec.optString("label") : base.optString("label"), 80))
                    .put("instructions", spec.has("instructions") ? line(spec.optString("instructions"), 1000) : base.optString("instructions"))
                    .put("enabled", spec.has("enabled") ? spec.getBoolean("enabled") : base.optBoolean("enabled", true))
                    .put("once", false).put("createdBy", before == null ? (caller.isUser() ? "user" : "agent") : before.getString("createdBy"))
                    .put("createdAt", before == null ? now : before.getLong("createdAt")).put("updatedAt", now)
                    .put("revision", before == null ? 1 : before.getLong("revision") + 1);
            // Sender selectors (notification, sms, missed_call): an omitted list keeps its value, null or [] clears it.
            JSONObject selectors = ProactiveEventSources.selectors(source, spec, before);
            for (Iterator<String> it = selectors.keys(); it.hasNext(); ) {
                String field = it.next();
                binding.put(field, selectors.get(field));
            }
            Object dnd = spec.has("doNotDisturb") ? spec.opt("doNotDisturb") : base.opt("doNotDisturb");
            JSONObject window = doNotDisturb(dnd);
            if (window != null) binding.put("doNotDisturb", window);
            if (cronBinding) {
                JSONObject cron = cronSpec != null ? cronSpec : before.getJSONObject("cron");
                ProactiveCron schedule = ProactiveCron.parse(cron.optString("expr"), cron.optString("timeZone", defaultZone.getId()));
                long nextFire = schedule.next(now);
                binding.put("cron", new JSONObject().put("expr", schedule.expression).put("timeZone", schedule.zone.getId())
                        .put("nextFireAt", nextFire).put("lastFiredAt", before == null || !before.has("cron") ? 0 : before.getJSONObject("cron").optLong("lastFiredAt")));
            }
            next.getJSONObject("bindings").put(id, binding);
            if (!binding.getBoolean("enabled")) {
                String disabled = id;
                settle(next, d -> d.getString("bindingId").equals(disabled) && d.getString("state").equals("pending"), "dropped", "binding_disabled");
            }
            return new JSONObject(binding.toString());
        });
    }

    synchronized JSONObject deleteBinding(Caller caller, String id) throws Exception {
        return change(next -> {
            JSONObject binding = owned(next, caller, id);
            if (!caller.isUser() && !"agent".equals(binding.optString("createdBy"))) throw new SecurityException("EVENT_BINDING_USER_OWNED");
            int dropped = settle(next, d -> d.getString("bindingId").equals(id) && Set.of("pending", "buffered").contains(d.getString("state")), "dropped", "binding_deleted");
            next.getJSONObject("bindings").remove(id);
            return new JSONObject().put("deleted", id).put("droppedDeliveries", dropped);
        });
    }

    /** User-only: change whether a binding may wake its conversation by itself, and with which permission. */
    synchronized JSONObject authorize(String id, String authorization, String permissionMode, long expectedRevision) throws Exception {
        return change(next -> {
            JSONObject binding = owned(next, Caller.user(), id);
            if (expectedRevision > 0 && binding.getLong("revision") != expectedRevision) throw new IllegalStateException("EVENT_BINDING_STALE_REVISION");
            if (!Set.of("preauthorized", "proposal").contains(authorization)) throw new IllegalArgumentException("EVENT_AUTHORIZATION_INVALID");
            String permission = permissionMode == null || permissionMode.isEmpty() ? binding.getString("permissionMode") : permissionMode;
            if (!permissionModes(binding).contains(permission)) throw new IllegalArgumentException("EVENT_PERMISSION_MODE_INVALID");
            binding.put("authorization", authorization).put("permissionMode", permission).put("revision", binding.getLong("revision") + 1)
                    .put("updatedAt", clock.getAsLong());
            return new JSONObject(binding.toString());
        });
    }

    synchronized JSONArray listBindings(Caller caller, String threadFilter) throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        JSONObject bindings = state.getJSONObject("bindings");
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) {
            JSONObject binding = bindings.getJSONObject(it.next());
            String thread = binding.getString("threadId");
            if (!caller.isUser() && !thread.equals(caller.threadId())) continue;
            if (threadFilter != null && !threadFilter.isEmpty() && !thread.equals(threadFilter)) continue;
            JSONObject row = new JSONObject(binding.toString());
            int pending = 0, buffered = 0;
            long lastDelivered = 0;
            JSONArray deliveries = state.getJSONArray("deliveries");
            for (int i = 0; i < deliveries.length(); i++) {
                JSONObject d = deliveries.getJSONObject(i);
                if (!d.getString("bindingId").equals(binding.getString("id"))) continue;
                if (d.getString("state").equals("pending")) pending++;
                if (d.getString("state").equals("buffered")) buffered++;
                lastDelivered = Math.max(lastDelivered, d.optLong("createdAt"));
            }
            // When an event last reached this binding (deliveries are kept RETAIN_MS); cron bindings also carry cron.lastFiredAt.
            JSONObject cron = binding.optJSONObject("cron");
            long lastFired = Math.max(lastDelivered, cron == null ? 0 : cron.optLong("lastFiredAt"));
            rows.add(row.put("pending", pending).put("buffered", buffered).put("lastDeliveredAt", lastDelivered).put("lastTriggeredAt", lastFired));
        }
        rows.sort(Comparator.comparingLong(r -> r.optLong("createdAt")));
        return new JSONArray(rows);
    }

    // ---------------------------------------------------------------- publishing

    /**
     * Producer identity is assigned by the integration layer, never taken from a request body. A
     * first-party producer carries the verified identity ({@code id}) that {@link ProactiveEventSources}
     * authorizes per source; its {@code threadId} is the conversation the event originates from, which
     * the event never wakes (as an agent's own emission never wakes its own conversation).
     */
    record Producer(String kind, String threadId, String id) {
        static final String FIRST_PARTY = "firstParty";
        static Producer system() { return new Producer("system", null, ""); }
        static Producer thread(String threadId) { requireThread(threadId); return new Producer(SOURCE_THREAD, threadId, ""); }
        static Producer firstParty(String id, String originThread) {
            if (id == null || id.isEmpty()) throw new SecurityException("EVENT_PRODUCER_NOT_AUTHORIZED");
            return new Producer(FIRST_PARTY, originThread, id);
        }
    }

    /**
     * Route one event. With no matching binding nothing is stored. A repeated (source, matchKey,
     * dedupeKey) within the retention window returns the original event ID and creates no delivery.
     */
    synchronized JSONObject publish(Producer producer, String rawSource, String rawKey, String rawDedupe, Object rawPayload) throws Exception {
        String source = source(rawSource);
        if (producer.kind().equals("system") && RESERVED_SOURCES.contains(source)) throw new IllegalArgumentException("EVENT_SOURCE_RESERVED");
        if (producer.kind().equals(SOURCE_THREAD) && !SOURCE_THREAD.equals(source)) throw new IllegalArgumentException("EVENT_SOURCE_RESERVED");
        // First-party sources (notification, calendar, ...) come only from their verified producer: neither
        // the generic system surface nor an agent can forge a "notification" event.
        boolean firstParty = producer.kind().equals(Producer.FIRST_PARTY);
        if (ProactiveEventSources.firstParty(source) && !firstParty) throw new IllegalArgumentException("EVENT_SOURCE_RESERVED");
        if (firstParty && !ProactiveEventSources.allowed(producer.id(), source)) throw new SecurityException("EVENT_PRODUCER_NOT_AUTHORIZED");
        String key = matchKey(rawKey, false), dedupe = dedupeKey(rawDedupe);
        Object payload = payload(rawPayload);
        long now = clock.getAsLong();
        String dedupeId = dedupe.isEmpty() ? null : source + "\n" + key + "\n" + dedupe;
        if (dedupeId != null && state.getJSONObject("dedupe").has(dedupeId))
            return new JSONObject().put("duplicate", true).put("eventId", state.getJSONObject("dedupe").getJSONObject(dedupeId).getString("eventId")).put("deliveries", 0);
        if (producer.kind().equals("system") || firstParty) {
            List<Long> window = sourceWindows.computeIfAbsent(source, s -> new ArrayList<>());
            window.removeIf(at -> now - at >= 60_000);
            if (window.size() >= SOURCE_EVENTS_PER_MINUTE) throw new IllegalStateException("EVENT_RATE_LIMITED");
            window.add(now);
        }
        return change(next -> {
            if (producer.kind().equals(SOURCE_THREAD)) {
                JSONArray emits = next.getJSONObject("emits").optJSONArray(producer.threadId());
                JSONArray kept = new JSONArray();
                if (emits != null) for (int i = 0; i < emits.length(); i++) if (now - emits.getLong(i) < 3_600_000L) kept.put(emits.getLong(i));
                if (kept.length() >= THREAD_EMITS_PER_HOUR) throw new IllegalStateException("EVENT_RATE_LIMITED");
                next.getJSONObject("emits").put(producer.threadId(), kept.put(now));
            }
            JSONObject routed = route(next, producer, source, key, dedupe, payload, null, now);
            if (next.toString().length() > SOFT_STORE_CHARS) {
                compact(next);
                if (next.toString().length() > SOFT_STORE_CHARS) throw new IllegalStateException("EVENT_STORE_FULL");
            }
            return routed;
        });
    }

    /** Drop all settled history (diagnostics only); open deliveries, live wakes and their events stay. */
    private static void compact(JSONObject next) throws Exception {
        Set<String> open = Set.of("pending", "buffered", "waking", "proposing", "proposed");
        JSONArray deliveries = next.getJSONArray("deliveries"), keptDeliveries = new JSONArray();
        java.util.HashSet<String> needed = new java.util.HashSet<>();
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (open.contains(d.getString("state"))) { keptDeliveries.put(d); needed.add(d.getString("eventId")); }
        }
        JSONArray wakes = next.getJSONArray("wakes"), keptWakes = new JSONArray();
        for (int i = 0; i < wakes.length(); i++) {
            JSONObject wake = wakes.getJSONObject(i);
            if (!Set.of("materializing", "queued", "proposed", "snoozed", "confirmed").contains(wake.getString("state"))) continue;
            keptWakes.put(wake);
            JSONArray ids = wake.getJSONArray("eventIds");
            for (int j = 0; j < ids.length(); j++) needed.add(ids.getString(j));
        }
        JSONArray events = next.getJSONArray("events"), keptEvents = new JSONArray();
        for (int i = 0; i < events.length(); i++) if (needed.contains(events.getJSONObject(i).getString("id"))) keptEvents.put(events.getJSONObject(i));
        next.put("deliveries", keptDeliveries).put("wakes", keptWakes).put("events", keptEvents);
    }

    /** Store and deliver inside an open change. {@code onlyBinding} restricts cron and timer events to their own binding. */
    private JSONObject route(JSONObject next, Producer producer, String source, String key, String dedupe, Object payload,
            String onlyBinding, long now) throws Exception {
        // One delivery per conversation: its most exact enabled binding wins (exact key before `*`).
        Map<String, JSONObject> chosen = new LinkedHashMap<>();
        JSONObject bindings = next.getJSONObject("bindings");
        List<String> ids = new ArrayList<>();
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) ids.add(it.next());
        Collections.sort(ids, Comparator.comparingLong(ProactiveEventBus::idNumber));
        for (String id : ids) {
            JSONObject binding = bindings.getJSONObject(id);
            String bindingKey = binding.getString("matchKey");
            if (onlyBinding != null) {
                // Cron and timer events belong to exactly one binding, whatever it listens to otherwise.
                if (!onlyBinding.equals(id) || binding.optBoolean("consumed")) continue;
            } else {
                if (!binding.optBoolean("enabled") || binding.optBoolean("consumed")) continue;
                if (!binding.getString("source").equals(source)) continue;
                if (!bindingKey.equals(key) && !ANY_KEY.equals(bindingKey)) continue;
                // User-written sender selectors: exact or glob comparisons on named sender fields, never interpretation.
                if (!ProactiveEventSources.selects(binding, source, key, payload)) continue;
            }
            String thread = binding.getString("threadId");
            // An agent's own emission (or a first-party event about its own task) never wakes its own conversation.
            if (producer.threadId() != null && thread.equals(producer.threadId())) continue;
            JSONObject current = chosen.get(thread);
            if (current == null || ANY_KEY.equals(current.getString("matchKey")) && !ANY_KEY.equals(bindingKey)) chosen.put(thread, binding);
        }
        if (chosen.isEmpty()) return new JSONObject().put("duplicate", false).put("eventId", JSONObject.NULL).put("deliveries", 0);
        String eventId = "evt_" + seq(next);
        JSONObject event = new JSONObject().put("id", eventId).put("source", source).put("matchKey", key).put("dedupeKey", dedupe)
                .put("payload", payload).put("receivedAt", now).put("producer", new JSONObject().put("kind", producer.kind())
                        .put("threadId", producer.threadId() == null ? "" : producer.threadId()).put("id", producer.id() == null ? "" : producer.id()));
        next.getJSONArray("events").put(event);
        if (!dedupe.isEmpty()) next.getJSONObject("dedupe").put(source + "\n" + key + "\n" + dedupe, new JSONObject().put("eventId", eventId).put("at", now));
        for (JSONObject binding : chosen.values()) {
            boolean buffered = "silent_buffer".equals(binding.getString("cadence"));
            next.getJSONArray("deliveries").put(new JSONObject().put("id", seq(next)).put("eventId", eventId)
                    .put("bindingId", binding.getString("id")).put("threadId", binding.getString("threadId"))
                    .put("state", buffered ? "buffered" : "pending").put("createdAt", now).put("settledAt", 0).put("taskId", "").put("token", ""));
            if (binding.optBoolean("once")) binding.put("consumed", true).put("consumedAt", now);
            if (buffered) trimBuffer(next, binding.getString("threadId"), now);
        }
        return new JSONObject().put("duplicate", false).put("eventId", eventId).put("deliveries", chosen.size());
    }

    private static long idNumber(String id) {
        int cut = id.lastIndexOf('_');
        try { return Long.parseLong(id.substring(cut + 1)); } catch (Exception other) { return Long.MAX_VALUE; }
    }

    private static void trimBuffer(JSONObject next, String thread, long now) throws Exception {
        JSONArray deliveries = next.getJSONArray("deliveries");
        int count = 0;
        for (int i = deliveries.length() - 1; i >= 0; i--) {
            JSONObject d = deliveries.getJSONObject(i);
            if (!d.getString("threadId").equals(thread) || !d.getString("state").equals("buffered")) continue;
            if (++count > MAX_BUFFERED_PER_THREAD) d.put("state", "dropped").put("reason", "buffer_full").put("settledAt", now);
        }
    }

    private interface DeliveryFilter { boolean test(JSONObject delivery) throws Exception; }

    private int settle(JSONObject next, DeliveryFilter filter, String newState, String reason) throws Exception {
        JSONArray deliveries = next.getJSONArray("deliveries");
        int count = 0;
        long now = clock.getAsLong();
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (!filter.test(d)) continue;
            d.put("state", newState).put("settledAt", now);
            if (reason != null) d.put("reason", reason);
            count++;
        }
        return count;
    }

    // ---------------------------------------------------------------- one-shot waits

    /**
     * Wake this conversation once, on the next matching event or at the timeout (a synthetic `timer`
     * event). One wait per conversation; it may not shadow a standing binding on the same source and key.
     * Such a wait always runs `readOnly`: whatever it waits for may carry outside content.
     */
    synchronized JSONObject waitFor(Caller caller, String rawSource, String rawKey, long timeoutMs, String note) throws Exception {
        String thread = caller.isUser() ? null : caller.threadId();
        requireThread(thread);
        String source = source(rawSource);
        if (SOURCE_CRON.equals(source) || SOURCE_TIMER.equals(source)) throw new IllegalArgumentException("EVENT_SOURCE_RESERVED");
        if (!caller.isUser() && ProactiveEventSources.userGrantOnly(source)) throw new SecurityException("EVENT_SOURCE_USER_GRANT_REQUIRED");
        String key = matchKey(rawKey, true);
        if (timeoutMs < MIN_WAIT_MS || timeoutMs > MAX_WAIT_MS) throw new IllegalArgumentException("EVENT_WAIT_TIMEOUT_OUT_OF_RANGE");
        String text = line(note, 300);
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject binding = newWait(next, thread, source, key, now + timeoutMs, text, caller.isUser() ? "user" : "agent");
            return new JSONObject(binding.toString());
        });
    }

    /**
     * In-process only (neither the `events` tool nor the native op reaches it): the first-party delegate callback.
     * {@link RemoteDelegateManager} arms it for a conversation that started delegated work with `delegate/start`, so
     * the result wakes that conversation able to continue the work: it runs with {@code permissionMode} (`full`
     * by default) instead of `readOnly`. Only `remote_delegate` events reach it, and only the broker may publish
     * those; its timeout is the bus's own `timer` event. An open wait of the conversation on `remote_delegate`
     * (its own `events/wait`, or one armed before) becomes this callback: matchKey `*`, the later expiry. A wait
     * on any other source keeps the slot ({@code EVENT_WAIT_ALREADY_ACTIVE}), a standing binding on
     * `remote_delegate`/`*` keeps its own permission ({@code EVENT_WAIT_SHADOWS_BINDING}). The answer's
     * {@code reused} (not stored) says whether an open wait was taken over.
     */
    synchronized JSONObject waitForDelegate(String thread, long timeoutMs, String note, String permissionMode) throws Exception {
        requireThread(thread);
        if (timeoutMs < MIN_WAIT_MS || timeoutMs > MAX_WAIT_MS) throw new IllegalArgumentException("EVENT_WAIT_TIMEOUT_OUT_OF_RANGE");
        if (!DELEGATE_WAKE_PERMISSION_MODES.contains(permissionMode)) throw new IllegalArgumentException("EVENT_PERMISSION_MODE_INVALID");
        String text = line(note, 300), source = ProactiveEventSources.REMOTE_DELEGATE;
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject bindings = next.getJSONObject("bindings");
            JSONObject binding = null;
            for (Iterator<String> it = bindings.keys(); it.hasNext() && binding == null; ) {
                JSONObject b = bindings.getJSONObject(it.next());
                if (b.getString("threadId").equals(thread) && b.optBoolean("once") && !b.optBoolean("consumed") && b.getString("source").equals(source)) binding = b;
            }
            if (binding != null) {
                binding.put("matchKey", ANY_KEY).put("expiresAt", Math.max(binding.getLong("expiresAt"), now + timeoutMs))
                        .put("updatedAt", now).put("revision", binding.getLong("revision") + 1);
            } else {
                binding = newWait(next, thread, source, ANY_KEY, now + timeoutMs, text, "agent");
            }
            boolean reused = binding.getLong("revision") > 1;
            binding.put("permissionMode", permissionMode).put("delegateWake", true);
            return new JSONObject(binding.toString()).put("reused", reused);
        });
    }

    /** A new one-shot wait inside an open change: one per conversation, never shadowing a standing binding. Runs `readOnly`. */
    private JSONObject newWait(JSONObject next, String thread, String source, String key, long expiresAt, String text, String createdBy) throws Exception {
        long now = clock.getAsLong();
        JSONObject bindings = next.getJSONObject("bindings");
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) {
            JSONObject b = bindings.getJSONObject(it.next());
            if (!b.getString("threadId").equals(thread)) continue;
            if (b.optBoolean("once")) throw new IllegalStateException("EVENT_WAIT_ALREADY_ACTIVE");
            if (b.optBoolean("enabled") && b.getString("source").equals(source) && b.getString("matchKey").equals(key) && !"silent_buffer".equals(b.getString("cadence")))
                throw new IllegalStateException("EVENT_WAIT_SHADOWS_BINDING");
        }
        if (bindings.length() >= MAX_BINDINGS || bindingsOf(next, thread) >= MAX_BINDINGS_PER_THREAD) throw new IllegalStateException("EVENT_BINDING_CAPACITY");
        String id = "wait_" + seq(next);
        JSONObject binding = new JSONObject().put("id", id).put("threadId", thread).put("source", source).put("matchKey", key)
                .put("cadence", "immediate").put("debounceMs", 0).put("batchWindowMs", 0).put("quietWindowMs", 0)
                .put("authorization", "wait").put("permissionMode", "readOnly").put("label", text).put("instructions", "")
                .put("enabled", true).put("once", true).put("consumed", false).put("expiresAt", expiresAt)
                .put("createdBy", createdBy).put("createdAt", now).put("updatedAt", now).put("revision", 1);
        bindings.put(id, binding);
        return binding;
    }

    /**
     * Whether {@code binding} is a first-party delegate callback ({@link #waitForDelegate}). The marker alone is not
     * enough: it must still be a one-shot wait on `remote_delegate`, whose events only the broker may publish.
     * `setBinding` never copies the marker, so no user or agent binding can carry it.
     */
    static boolean delegateWake(JSONObject binding) {
        return binding != null && binding.optBoolean("delegateWake") && binding.optBoolean("once")
                && ProactiveEventSources.REMOTE_DELEGATE.equals(binding.optString("source"));
    }

    /** The permission modes a wake of {@code binding} may run with. */
    static Set<String> permissionModes(JSONObject binding) {
        return delegateWake(binding) ? DELEGATE_WAKE_PERMISSION_MODES : PERMISSION_MODES;
    }

    // ---------------------------------------------------------------- timers and wakes

    /** When the pending deliveries of a binding are due (mechanical timers only), or Long.MAX_VALUE. */
    long dueAt(JSONObject binding, long firstAt, long lastAt) throws Exception {
        String cadence = binding.getString("cadence");
        long due;
        if ("immediate".equals(cadence)) {
            long debounce = binding.optLong("debounceMs");
            due = debounce <= 0 ? firstAt : Math.min(lastAt + debounce, firstAt + IMMEDIATE_CEILING_MS);
        } else if ("batch".equals(cadence)) {
            long batch = binding.optLong("batchWindowMs"), quiet = binding.optLong("quietWindowMs");
            due = Long.MAX_VALUE;
            if (batch > 0) due = Math.min(due, firstAt + batch);
            if (quiet > 0) due = Math.min(due, lastAt + quiet);
            if (due == Long.MAX_VALUE) due = firstAt;
        } else return Long.MAX_VALUE;
        return binding.optBoolean("once") ? due : outsideDoNotDisturb(binding.optJSONObject("doNotDisturb"), due);
    }

    /** Push {@code at} to the end of the binding's do-not-disturb window when it falls inside it. */
    static long outsideDoNotDisturb(JSONObject window, long at) {
        if (window == null) return at;
        ZoneId zone = ZoneId.of(window.optString("timeZone"));
        LocalTime start = LocalTime.parse(window.optString("start")), end = LocalTime.parse(window.optString("end"));
        ZonedDateTime local = java.time.Instant.ofEpochMilli(at).atZone(zone);
        LocalTime time = local.toLocalTime();
        boolean overnight = start.isAfter(end);
        boolean inside = overnight ? !time.isBefore(start) || time.isBefore(end) : !time.isBefore(start) && time.isBefore(end);
        if (!inside) return at;
        ZonedDateTime until = local.with(end).withSecond(0).withNano(0);
        if (!until.isAfter(local)) until = until.plusDays(1);
        return until.toInstant().toEpochMilli();
    }

    /**
     * Advance every timer and turn due deliveries into wake records. Each returned wake is already
     * committed in state `materializing`, so the caller can create its TaskBroker job and then call
     * {@link #materialized}; after a crash {@link #unmaterialized()} returns it again. {@code allocate}
     * reserves a TaskBroker task ID for a given clock value.
     */
    synchronized List<JSONObject> flushDue(LongFunction<String> allocate) throws Exception {
        return change(next -> {
            long now = clock.getAsLong();
            if (now - lastPrune >= PRUNE_EVERY_MS) { prune(next, now); lastPrune = now; }
            expireProposals(next, now);
            fireCrons(next, now);
            expireWaits(next, now);
            List<JSONObject> created = new ArrayList<>();
            Map<String, long[]> windows = new LinkedHashMap<>();
            JSONArray deliveries = next.getJSONArray("deliveries");
            for (int i = 0; i < deliveries.length(); i++) {
                JSONObject d = deliveries.getJSONObject(i);
                if (!d.getString("state").equals("pending")) continue;
                long[] window = windows.computeIfAbsent(d.getString("bindingId"), k -> new long[]{Long.MAX_VALUE, 0});
                window[0] = Math.min(window[0], d.getLong("createdAt"));
                window[1] = Math.max(window[1], d.getLong("createdAt"));
            }
            List<Map.Entry<String, long[]>> ordered = new ArrayList<>(windows.entrySet());
            ordered.sort(Comparator.comparingLong(e -> e.getValue()[0]));
            for (Map.Entry<String, long[]> entry : ordered) {
                JSONObject binding = next.getJSONObject("bindings").optJSONObject(entry.getKey());
                if (binding == null) {
                    String gone = entry.getKey();
                    settle(next, d -> d.getString("bindingId").equals(gone) && d.getString("state").equals("pending"), "dropped", "binding_missing");
                    continue;
                }
                if (dueAt(binding, entry.getValue()[0], entry.getValue()[1]) > now) continue;
                String kind = kindFor(next, binding, now);
                if (blocked(next, binding, kind)) continue;
                created.add(createWake(next, binding, kind, allocate.apply(now), now));
            }
            return created;
        });
    }

    /** Whether a due binding wakes its conversation by itself or asks the user first. */
    private static String kindFor(JSONObject next, JSONObject binding, long now) throws Exception {
        return switch (binding.getString("authorization")) {
            case "preauthorized" -> "wake";
            case "wait" -> agentWaitBudget(next, binding.getString("threadId"), now) ? "wake" : "proposal";
            default -> "proposal";
        };
    }

    /** A conversation runs one event job at a time, and a binding has at most one open proposal. */
    private static boolean blocked(JSONObject next, JSONObject binding, String kind) throws Exception {
        JSONArray wakes = next.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++) {
            JSONObject wake = wakes.getJSONObject(i);
            String state = wake.getString("state");
            boolean running = wake.getString("kind").equals("wake") && Set.of("materializing", "queued").contains(state) || state.equals("confirmed");
            if (kind.equals("wake") && running && wake.getString("threadId").equals(binding.getString("threadId"))) return true;
            boolean open = wake.getString("kind").equals("proposal") && Set.of("materializing", "proposed", "snoozed").contains(state);
            if (kind.equals("proposal") && open && wake.getString("bindingId").equals(binding.getString("id"))) return true;
        }
        return false;
    }

    private JSONObject createWake(JSONObject next, JSONObject binding, String kind, String taskId, long now) throws Exception {
        String bindingId = binding.getString("id"), thread = binding.getString("threadId");
        JSONArray eventIds = new JSONArray();
        JSONArray deliveries = next.getJSONArray("deliveries");
        for (int i = 0; i < deliveries.length() && eventIds.length() < MAX_EVENTS_PER_WAKE; i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (!d.getString("bindingId").equals(bindingId) || !d.getString("state").equals("pending")) continue;
            d.put("state", kind.equals("wake") ? "waking" : "proposing").put("taskId", taskId);
            eventIds.put(d.getString("eventId"));
        }
        if (binding.optBoolean("once") && kind.equals("wake")) {
            JSONObject wakes = next.getJSONObject("agentWakes");
            JSONArray kept = new JSONArray(), past = wakes.optJSONArray(thread);
            if (past != null) for (int i = 0; i < past.length(); i++) if (now - past.getLong(i) < 86_400_000L) kept.put(past.getLong(i));
            wakes.put(thread, kept.put(now));
        }
        JSONObject wake = new JSONObject().put("taskId", taskId).put("kind", kind).put("state", "materializing")
                .put("bindingId", bindingId).put("threadId", thread).put("eventIds", eventIds).put("createdAt", now)
                .put("binding", new JSONObject(binding.toString()));
        next.getJSONArray("wakes").put(wake);
        if (binding.optBoolean("once")) next.getJSONObject("bindings").remove(bindingId);
        return new JSONObject(wake.toString());
    }

    private static boolean agentWaitBudget(JSONObject next, String thread, long now) throws Exception {
        JSONArray past = next.getJSONObject("agentWakes").optJSONArray(thread);
        int recent = 0;
        if (past != null) for (int i = 0; i < past.length(); i++) if (now - past.getLong(i) < 86_400_000L) recent++;
        return recent < AGENT_WAIT_WAKES_PER_DAY;
    }

    private void fireCrons(JSONObject next, long now) throws Exception {
        JSONObject bindings = next.getJSONObject("bindings");
        List<String> ids = new ArrayList<>();
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) ids.add(it.next());
        for (String id : ids) {
            JSONObject binding = bindings.getJSONObject(id);
            JSONObject cron = binding.optJSONObject("cron");
            if (cron == null) continue;
            long due = cron.optLong("nextFireAt", -1);
            if (due < 0 || due > now) continue;
            ProactiveCron schedule = ProactiveCron.parse(cron.getString("expr"), cron.getString("timeZone"));
            // Exactly once: the next fire time advances in the same commit that stores the event, and the
            // scheduled minute is the dedupe key, so a rewound clock cannot store the same minute twice.
            cron.put("nextFireAt", schedule.next(Math.max(now, due)));
            if (now - due > CRON_CATCH_UP_MS || !binding.optBoolean("enabled")) { cron.put("skippedAt", due); continue; }
            cron.put("lastFiredAt", due);
            String dedupe = "minute:" + due;
            String dedupeId = SOURCE_CRON + "\n" + id + "\n" + dedupe;
            if (next.getJSONObject("dedupe").has(dedupeId)) continue;
            JSONObject payload = new JSONObject().put("scheduledFor", java.time.Instant.ofEpochMilli(due).atZone(schedule.zone).toOffsetDateTime().toString())
                    .put("expr", schedule.expression).put("timeZone", schedule.zone.getId());
            route(next, new Producer(SOURCE_CRON, null, ""), SOURCE_CRON, id, dedupe, payload, id, now);
        }
    }

    private void expireWaits(JSONObject next, long now) throws Exception {
        JSONObject bindings = next.getJSONObject("bindings");
        List<String> ids = new ArrayList<>();
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) ids.add(it.next());
        for (String id : ids) {
            JSONObject binding = bindings.getJSONObject(id);
            if (!binding.optBoolean("once") || binding.optBoolean("consumed") || binding.optLong("expiresAt") > now) continue;
            // The timeout is an ordinary event on the binding's own path: the same delivery, wake and job.
            JSONObject payload = new JSONObject().put("waitId", id).put("timedOut", true).put("waitedFor",
                    new JSONObject().put("source", binding.getString("source")).put("matchKey", binding.getString("matchKey")))
                    .put("expiresAt", java.time.Instant.ofEpochMilli(binding.getLong("expiresAt")).toString());
            binding.put("timedOut", true);
            route(next, new Producer(SOURCE_TIMER, null, ""), SOURCE_TIMER, id, "timeout", payload, id, now);
        }
    }

    private void expireProposals(JSONObject next, long now) throws Exception {
        JSONArray wakes = next.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++) {
            JSONObject wake = wakes.getJSONObject(i);
            // The 24-hour answer window restarts when a snoozed proposal asks again; a snoozed one never expires.
            if (!wake.getString("state").equals("proposed") || now - wake.optLong("proposedAt", wake.getLong("createdAt")) < PROPOSAL_TTL_MS) continue;
            wake.put("state", "expired").put("settledAt", now);
            String task = wake.getString("taskId");
            settle(next, d -> d.getString("taskId").equals(task) && d.getString("state").equals("proposed"), "expired", "proposal_expired");
        }
    }

    synchronized List<JSONObject> unmaterialized() throws Exception {
        List<JSONObject> result = new ArrayList<>();
        JSONArray wakes = state.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++)
            if (wakes.getJSONObject(i).getString("state").equals("materializing")) result.add(new JSONObject(wakes.getJSONObject(i).toString()));
        return result;
    }

    private static JSONObject wakeIn(JSONObject next, String taskId) throws Exception {
        JSONArray wakes = next.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++) if (wakes.getJSONObject(i).getString("taskId").equals(taskId)) return wakes.getJSONObject(i);
        throw new IllegalArgumentException("EVENT_WAKE_NOT_FOUND");
    }

    /** The TaskBroker job of a wake now exists (a wake is queued, a proposal awaits the user). */
    synchronized void materialized(String taskId) throws Exception {
        change(next -> {
            JSONObject wake = wakeIn(next, taskId);
            if (!wake.getString("state").equals("materializing")) return null;
            boolean auto = wake.getString("kind").equals("wake");
            wake.put("state", auto ? "queued" : "proposed");
            if (!auto) wake.put("proposedAt", clock.getAsLong());
            settle(next, d -> d.getString("taskId").equals(taskId) && Set.of("waking", "proposing").contains(d.getString("state")), auto ? "woken" : "proposed", null);
            return null;
        });
    }

    /** Open TaskBroker jobs whose `done` marker the integration layer should watch. */
    synchronized List<String> runningTasks() throws Exception {
        List<String> result = new ArrayList<>();
        JSONArray wakes = state.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++)
            if (Set.of("queued", "confirmed").contains(wakes.getJSONObject(i).getString("state"))) result.add(wakes.getJSONObject(i).getString("taskId"));
        return result;
    }

    synchronized void taskFinished(String taskId, String outcome) throws Exception {
        change(next -> {
            JSONObject wake = wakeIn(next, taskId);
            if (Set.of("queued", "confirmed").contains(wake.getString("state")))
                wake.put("state", "finished").put("outcome", line(outcome, 40)).put("settledAt", clock.getAsLong());
            return null;
        });
    }

    /** User-only: run a proposal. Returns the wake so the caller can publish its job. */
    synchronized JSONObject confirm(String taskId, String permissionMode) throws Exception {
        return change(next -> {
            JSONObject wake = wakeIn(next, taskId);
            if (!OPEN_PROPOSAL.contains(wake.getString("state"))) throw new IllegalStateException("EVENT_PROPOSAL_NOT_OPEN");
            wake.remove("snoozeUntil");
            String permission = permissionMode == null || permissionMode.isEmpty() ? wake.getJSONObject("binding").getString("permissionMode") : permissionMode;
            if (!permissionModes(wake.getJSONObject("binding")).contains(permission)) throw new IllegalArgumentException("EVENT_PERMISSION_MODE_INVALID");
            wake.put("state", "confirmed").put("permissionMode", permission).put("settledAt", clock.getAsLong());
            settle(next, d -> d.getString("taskId").equals(taskId) && d.getString("state").equals("proposed"), "woken", null);
            return new JSONObject(wake.toString());
        });
    }

    synchronized JSONObject decline(String taskId) throws Exception {
        return change(next -> {
            JSONObject wake = wakeIn(next, taskId);
            if (!OPEN_PROPOSAL.contains(wake.getString("state"))) throw new IllegalStateException("EVENT_PROPOSAL_NOT_OPEN");
            wake.remove("snoozeUntil");
            wake.put("state", "declined").put("settledAt", clock.getAsLong());
            settle(next, d -> d.getString("taskId").equals(taskId) && d.getString("state").equals("proposed"), "declined", null);
            return new JSONObject(wake.toString());
        });
    }

    /**
     * User-only: ask again later. The proposal leaves the user's attention until {@code until} (epoch ms,
     * 1 minute to 24 hours ahead), then {@link #resurfaceDue} makes it `proposed` again with a fresh
     * 24-hour answer window. Its events stay reserved for it, so nothing is lost or duplicated meanwhile.
     */
    synchronized JSONObject snooze(String taskId, long until) throws Exception {
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject wake = wakeIn(next, taskId);
            if (!wake.getString("kind").equals("proposal") || !OPEN_PROPOSAL.contains(wake.getString("state")))
                throw new IllegalStateException("EVENT_PROPOSAL_NOT_OPEN");
            if (until < now + MIN_SNOOZE_MS || until > now + MAX_SNOOZE_MS) throw new IllegalArgumentException("EVENT_SNOOZE_OUT_OF_RANGE");
            wake.put("state", "snoozed").put("snoozeUntil", until).put("snoozedAt", now).put("snoozeCount", wake.optInt("snoozeCount") + 1);
            return new JSONObject(wake.toString());
        });
    }

    /** Snoozed proposals whose time came: they ask the user again. The caller refreshes their jobs and notifies. */
    synchronized List<JSONObject> resurfaceDue() throws Exception {
        long now = clock.getAsLong();
        boolean any = false;
        JSONArray current = state.getJSONArray("wakes");
        for (int i = 0; i < current.length() && !any; i++)
            any = current.getJSONObject(i).getString("state").equals("snoozed") && current.getJSONObject(i).optLong("snoozeUntil") <= now;
        if (!any) return List.of();
        return change(next -> {
            List<JSONObject> due = new ArrayList<>();
            JSONArray wakes = next.getJSONArray("wakes");
            for (int i = 0; i < wakes.length(); i++) {
                JSONObject wake = wakes.getJSONObject(i);
                if (!wake.getString("state").equals("snoozed") || wake.optLong("snoozeUntil") > now) continue;
                wake.put("state", "proposed").put("proposedAt", now).put("resurfacedAt", now).put("lastSnoozeUntil", wake.getLong("snoozeUntil"));
                wake.remove("snoozeUntil");
                due.add(new JSONObject(wake.toString()));
            }
            return due;
        });
    }

    synchronized JSONArray proposals(Caller caller) throws Exception {
        JSONArray result = new JSONArray();
        JSONArray wakes = state.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++) {
            JSONObject wake = wakes.getJSONObject(i);
            if (!OPEN_PROPOSAL.contains(wake.getString("state"))) continue;
            if (!caller.isUser() && !wake.getString("threadId").equals(caller.threadId())) continue;
            result.put(new JSONObject(wake.toString()));
        }
        return result;
    }

    /** A wake with its events, for the turn the wake started. */
    synchronized JSONObject wake(String taskId) throws Exception {
        JSONObject wake = new JSONObject(wakeIn(state, taskId).toString());
        JSONArray ids = wake.getJSONArray("eventIds"), events = new JSONArray();
        for (int i = 0; i < ids.length(); i++) {
            JSONObject event = event(state, ids.getString(i));
            if (event != null) events.put(event);
        }
        return wake.put("events", events).put("missingEvents", ids.length() - events.length());
    }

    private static JSONObject event(JSONObject from, String id) throws Exception {
        JSONArray events = from.getJSONArray("events");
        for (int i = events.length() - 1; i >= 0; i--) if (events.getJSONObject(i).getString("id").equals(id)) return new JSONObject(events.getJSONObject(i).toString());
        return null;
    }

    // ---------------------------------------------------------------- silent buffer

    /**
     * Buffered events for the next turn of a conversation, oldest first. Events already surfaced for the
     * same task token come again, so a retried task carries the same events. This does not change state.
     */
    synchronized JSONArray bufferForTurn(String thread, String token, int limit) throws Exception {
        requireThread(thread);
        JSONArray result = new JSONArray();
        JSONArray deliveries = state.getJSONArray("deliveries");
        for (int i = 0; i < deliveries.length() && result.length() < limit; i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (!d.getString("threadId").equals(thread)) continue;
            boolean again = token != null && !token.isEmpty() && d.getString("state").equals("surfaced") && d.getString("token").equals(token);
            if (!d.getString("state").equals("buffered") && !again) continue;
            JSONObject event = event(state, d.getString("eventId"));
            if (event != null) result.put(event.put("deliveryId", d.getLong("id")).put("bindingId", d.getString("bindingId")));
        }
        return result;
    }

    /** Whether this conversation has a binding or retained delivery history (so its context module stays present). */
    synchronized boolean knows(String thread) throws Exception {
        JSONObject bindings = state.getJSONObject("bindings");
        for (Iterator<String> it = bindings.keys(); it.hasNext(); ) if (bindings.getJSONObject(it.next()).getString("threadId").equals(thread)) return true;
        JSONArray deliveries = state.getJSONArray("deliveries");
        for (int i = 0; i < deliveries.length(); i++) if (deliveries.getJSONObject(i).getString("threadId").equals(thread)) return true;
        return false;
    }

    synchronized int bufferedCount(String thread) throws Exception {
        int count = 0;
        JSONArray deliveries = state.getJSONArray("deliveries");
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (d.getString("threadId").equals(thread) && d.getString("state").equals("buffered")) count++;
        }
        return count;
    }

    synchronized void markSurfaced(String thread, JSONArray deliveryIds, String token) throws Exception {
        if (deliveryIds == null || deliveryIds.length() == 0 || token == null || token.isEmpty()) return;
        java.util.HashSet<Long> ids = new java.util.HashSet<>();
        for (int i = 0; i < deliveryIds.length(); i++) ids.add(deliveryIds.getLong(i));
        change(next -> {
            JSONArray deliveries = next.getJSONArray("deliveries");
            long now = clock.getAsLong();
            for (int i = 0; i < deliveries.length(); i++) {
                JSONObject d = deliveries.getJSONObject(i);
                if (d.getString("threadId").equals(thread) && ids.contains(d.getLong("id")) && d.getString("state").equals("buffered"))
                    d.put("state", "surfaced").put("token", token).put("settledAt", now);
            }
            return null;
        });
    }

    /** Read (and optionally clear) a conversation's buffer through a tool or the user surface. */
    synchronized JSONObject readBuffer(Caller caller, String thread, int limit, boolean clear) throws Exception {
        String target = caller.isUser() ? thread : caller.threadId();
        requireThread(target);
        JSONArray events = bufferForTurn(target, null, Math.max(1, Math.min(limit, 100)));
        int remaining = bufferedCount(target) - events.length();
        if (clear && events.length() > 0) {
            java.util.HashSet<Long> ids = new java.util.HashSet<>();
            for (int i = 0; i < events.length(); i++) ids.add(events.getJSONObject(i).getLong("deliveryId"));
            change(next -> settle(next, d -> ids.contains(d.getLong("id")) && d.getString("state").equals("buffered"), "cleared", "read_and_cleared"));
        }
        return new JSONObject().put("threadId", target).put("events", events).put("remaining", remaining).put("cleared", clear ? events.length() : 0);
    }

    synchronized JSONObject clearBuffer(Caller caller, String thread, JSONArray eventIds) throws Exception {
        String target = caller.isUser() ? thread : caller.threadId();
        requireThread(target);
        java.util.HashSet<String> only = null;
        if (eventIds != null && eventIds.length() > 0) {
            only = new java.util.HashSet<>();
            for (int i = 0; i < eventIds.length(); i++) only.add(eventIds.getString(i));
        }
        java.util.HashSet<String> filter = only;
        int cleared = change(next -> settle(next, d -> d.getString("threadId").equals(target) && d.getString("state").equals("buffered")
                && (filter == null || filter.contains(d.getString("eventId"))), "cleared", "cleared"));
        return new JSONObject().put("threadId", target).put("cleared", cleared);
    }

    // ---------------------------------------------------------------- lifecycle

    /** A deleted or archived conversation loses its bindings, buffer and open proposals. */
    synchronized JSONObject purgeThread(String thread) throws Exception {
        requireThread(thread);
        return change(next -> {
            JSONObject bindings = next.getJSONObject("bindings");
            List<String> ids = new ArrayList<>();
            for (Iterator<String> it = bindings.keys(); it.hasNext(); ) {
                String id = it.next();
                if (bindings.getJSONObject(id).getString("threadId").equals(thread)) ids.add(id);
            }
            for (String id : ids) bindings.remove(id);
            int dropped = settle(next, d -> d.getString("threadId").equals(thread) && Set.of("pending", "buffered", "proposed").contains(d.getString("state")), "dropped", "thread_removed");
            JSONArray wakes = next.getJSONArray("wakes");
            for (int i = 0; i < wakes.length(); i++) {
                JSONObject wake = wakes.getJSONObject(i);
                if (wake.getString("threadId").equals(thread) && OPEN_PROPOSAL.contains(wake.getString("state"))) {
                    wake.remove("snoozeUntil");
                    wake.put("state", "declined").put("reason", "thread_removed");
                }
            }
            return new JSONObject().put("threadId", thread).put("bindingsRemoved", ids.size()).put("droppedDeliveries", dropped);
        });
    }

    /** Drop settled history past retention or capacity. Open deliveries and their events are always kept. */
    private void prune(JSONObject next, long now) throws Exception {
        Set<String> open = Set.of("pending", "buffered", "waking", "proposing", "proposed");
        JSONArray deliveries = next.getJSONArray("deliveries"), keptDeliveries = new JSONArray();
        java.util.HashSet<String> needed = new java.util.HashSet<>();
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject d = deliveries.getJSONObject(i);
            boolean keep = open.contains(d.getString("state")) || now - d.optLong("settledAt", now) < RETAIN_MS;
            if (keep) { keptDeliveries.put(d); needed.add(d.getString("eventId")); }
        }
        JSONArray wakes = next.getJSONArray("wakes"), keptWakes = new JSONArray();
        for (int i = 0; i < wakes.length(); i++) {
            JSONObject wake = wakes.getJSONObject(i);
            boolean live = Set.of("materializing", "queued", "proposed", "snoozed", "confirmed").contains(wake.getString("state"));
            if (live || now - wake.optLong("settledAt", wake.getLong("createdAt")) < RETAIN_MS) {
                keptWakes.put(wake);
                JSONArray ids = wake.getJSONArray("eventIds");
                for (int j = 0; j < ids.length(); j++) needed.add(ids.getString(j));
            }
        }
        JSONArray events = next.getJSONArray("events"), keptEvents = new JSONArray();
        int overflow = Math.max(0, events.length() - MAX_EVENTS);
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.getJSONObject(i);
            boolean required = needed.contains(event.getString("id"));
            if (required || i >= overflow && now - event.getLong("receivedAt") < RETAIN_MS) keptEvents.put(event);
        }
        JSONObject dedupe = next.getJSONObject("dedupe"), keptDedupe = new JSONObject();
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = dedupe.keys(); it.hasNext(); ) keys.add(it.next());
        keys.sort(Comparator.comparingLong(k -> -dedupe.optJSONObject(k).optLong("at")));
        for (String key : keys.subList(0, Math.min(keys.size(), MAX_DEDUPE)))
            if (now - dedupe.getJSONObject(key).getLong("at") < RETAIN_MS) keptDedupe.put(key, dedupe.get(key));
        next.put("deliveries", keptDeliveries).put("wakes", keptWakes).put("events", keptEvents).put("dedupe", keptDedupe);
    }

    synchronized JSONObject status() throws Exception {
        int pending = 0, buffered = 0, snoozed = 0;
        JSONArray deliveries = state.getJSONArray("deliveries");
        for (int i = 0; i < deliveries.length(); i++) {
            String s = deliveries.getJSONObject(i).getString("state");
            if (s.equals("pending")) pending++;
            if (s.equals("buffered")) buffered++;
        }
        JSONArray wakes = state.getJSONArray("wakes");
        for (int i = 0; i < wakes.length(); i++) if (wakes.getJSONObject(i).getString("state").equals("snoozed")) snoozed++;
        return new JSONObject().put("schema", "taku.events.status/1").put("bindings", state.getJSONObject("bindings").length())
                .put("events", state.getJSONArray("events").length()).put("pendingDeliveries", pending).put("bufferedDeliveries", buffered)
                .put("openProposals", proposals(Caller.user()).length()).put("snoozedProposals", snoozed)
                .put("limits", new JSONObject().put("bindingsPerConversation", MAX_BINDINGS_PER_THREAD).put("bindings", MAX_BINDINGS)
                        .put("payloadBytes", MAX_PAYLOAD_BYTES).put("eventsPerWake", MAX_EVENTS_PER_WAKE).put("bufferedPerConversation", MAX_BUFFERED_PER_THREAD)
                        .put("sourceEventsPerMinute", SOURCE_EVENTS_PER_MINUTE).put("conversationEmitsPerHour", THREAD_EMITS_PER_HOUR)
                        .put("agentWaitWakesPerDay", AGENT_WAIT_WAKES_PER_DAY).put("waitMs", new JSONArray().put(MIN_WAIT_MS).put(MAX_WAIT_MS))
                        .put("debounceMs", MAX_DEBOUNCE_MS).put("immediateCeilingMs", IMMEDIATE_CEILING_MS)
                        .put("batchWindowMs", new JSONArray().put(MIN_BATCH_MS).put(MAX_BATCH_MS)).put("quietWindowMs", new JSONArray().put(MIN_QUIET_MS).put(MAX_QUIET_MS))
                        .put("retentionMs", RETAIN_MS).put("proposalTtlMs", PROPOSAL_TTL_MS).put("cronCatchUpMs", CRON_CATCH_UP_MS)
                        .put("snoozeMs", new JSONArray().put(MIN_SNOOZE_MS).put(MAX_SNOOZE_MS)));
    }

    /** Recent event metadata (newest first) for diagnostics; payloads only when asked. */
    synchronized JSONArray log(int limit, boolean payloads) throws Exception {
        JSONArray events = state.getJSONArray("events"), result = new JSONArray();
        for (int i = events.length() - 1; i >= 0 && result.length() < Math.max(1, Math.min(limit, 200)); i--) {
            JSONObject event = new JSONObject(events.getJSONObject(i).toString());
            if (!payloads) event.remove("payload");
            result.put(event);
        }
        return result;
    }

    /** Test and recovery hook: a deep copy of the committed state. */
    synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }
}
