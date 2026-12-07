package org.agentos.lab;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The first-party (P0) event sources: which producer may publish each source, how a producer's raw
 * fields become a bounded payload, the stable match and dedupe keys, and the loop guards.
 *
 * <p>Producers stay thin: they send the fields they observed. This class is the one place that decides
 * the schema, so every field is clipped here before the bus sees it (the bus would otherwise refuse a
 * payload above 8 KiB and the event would be lost). Like the bus, it never reads a payload to decide
 * whether an event matters. The content it inspects is limited to safety rules: producer identity (Taku's
 * own packages and tasks) to stop event loops, sensitive packages, one-time codes in text messages (which
 * are dropped, never stored), and a fixed keyword category for text messages that becomes the match key.
 */
final class ProactiveEventSources {
    static final String NOTIFICATION = "notification", LOCATION_ARRIVAL = "location_arrival", CALENDAR = "calendar",
            SUBAGENT = "subagent", MEMORY_NUDGE = "memory_nudge";
    /** Android device sources, observed by the Assistant app (system UID) and published in process order. */
    static final String SCREENSHOT = "screenshot", FILE_DOWNLOAD = "file_download", SMS = "sms", DEVICE_CONTEXT = "device_context",
            MISSED_CALL = "missed_call";
    /**
     * HaiPro sources produced inside the broker: heartbeat rounds, signed remote-node receipts/events, and the
     * outcome of agent work this phone delegated to one of the owner's machines (`delegate/start`).
     */
    static final String HEARTBEAT = "heartbeat", REMOTE_BRIDGE = "remote_bridge", REMOTE_DELEGATE = "remote_delegate";
    /** HaiPro ambient perception routed to the single chat by {@link AmbientEventHub} (match key `wake` or `inject`). */
    static final String AMBIENT = "ambient";
    /** Every first-party source, in the order `events/status` lists them. */
    static final String[] SOURCES = {NOTIFICATION, LOCATION_ARRIVAL, CALENDAR, SUBAGENT, MEMORY_NUDGE,
            SCREENSHOT, FILE_DOWNLOAD, SMS, DEVICE_CONTEXT, MISSED_CALL, HEARTBEAT, REMOTE_BRIDGE, REMOTE_DELEGATE, AMBIENT};
    /** The task service itself. Only in-process code may use it; the native socket refuses it. */
    static final String BROKER = "broker";
    static final String MEMORY_APP = "org.agentos.memory", ARRIVAL_APP = "org.agentos.environment.arrival",
            ASSISTANT_APP = "org.agentos.assistant", PROACTIVITY_APP = "org.agentos.proactivity";

    /** Source -> the only producer identities allowed to publish it. Identity comes from the integration layer. */
    static final Map<String, Set<String>> PRODUCERS = Map.ofEntries(
            Map.entry(NOTIFICATION, Set.of(MEMORY_APP)),
            Map.entry(LOCATION_ARRIVAL, Set.of(ARRIVAL_APP)),
            Map.entry(CALENDAR, Set.of(ASSISTANT_APP)),
            Map.entry(SUBAGENT, Set.of(BROKER)),
            Map.entry(MEMORY_NUDGE, Set.of(MEMORY_APP, PROACTIVITY_APP)),
            Map.entry(SCREENSHOT, Set.of(ASSISTANT_APP)),
            Map.entry(FILE_DOWNLOAD, Set.of(ASSISTANT_APP)),
            Map.entry(SMS, Set.of(ASSISTANT_APP)),
            Map.entry(DEVICE_CONTEXT, Set.of(ASSISTANT_APP)),
            Map.entry(MISSED_CALL, Set.of(ASSISTANT_APP)),
            Map.entry(HEARTBEAT, Set.of(BROKER)),
            Map.entry(REMOTE_BRIDGE, Set.of(BROKER)),
            Map.entry(REMOTE_DELEGATE, Set.of(BROKER)),
            Map.entry(AMBIENT, Set.of(BROKER)));

    /**
     * Sources that carry other apps' messages or the user's whereabouts, schedule and memory. Only the
     * user surface may bind them (silent buffers included): an agent cannot grant itself a feed of the
     * user's notifications. `subagent` reports the assistant's own tasks and stays open to agents.
     * HaiPro `heartbeat` (rounds that start autonomous work) and `remote_bridge` (content from other
     * machines) are user grants too: an agent cannot schedule its own autonomy or a feed from outside.
     * `remote_delegate` is like `subagent`: it only reports the outcome of work the assistant itself
     * delegated with `delegate/start`, so an agent may wait for it.
     * `ambient` carries the same private content after the owner's rules picked it.
     */
    static final Set<String> USER_GRANT = Set.of(NOTIFICATION, LOCATION_ARRIVAL, CALENDAR, MEMORY_NUDGE,
            SCREENSHOT, FILE_DOWNLOAD, SMS, DEVICE_CONTEXT, MISSED_CALL, HEARTBEAT, REMOTE_BRIDGE, AMBIENT);

    /**
     * Sees every perception event after its source's normalization and safety rules (HaiPro ambient hub).
     * Runs on the producer's thread before the bus routes the event; must not throw. The hub's own
     * `ambient` source and the broker's `subagent`, `heartbeat` and `remote_bridge` are never shown to it.
     */
    interface AmbientSink { void observed(String source, String matchKey, JSONObject payload, long now); }
    static volatile AmbientSink ambientSink;
    static final Set<String> AMBIENT_INPUTS = Set.of(NOTIFICATION, LOCATION_ARRIVAL, CALENDAR, SCREENSHOT, FILE_DOWNLOAD, SMS,
            DEVICE_CONTEXT, MISSED_CALL);

    static void toAmbient(String source, String matchKey, JSONObject payload, long now) {
        AmbientSink sink = ambientSink;
        if (sink == null || !AMBIENT_INPUTS.contains(source)) return;
        try { sink.observed(source, matchKey, new JSONObject(payload.toString()), now); }
        catch (Exception failure) { System.err.println("Ambient sink: " + failure.getMessage()); }
    }

    /**
     * Sources whose bindings may carry sender selectors ({@code allowSenders}, {@code allowPatterns},
     * {@code denySenders}, {@code denyPatterns}), and the match keys that are delivered only to a binding
     * whose allow list names the sender: a personal text message or a call from an unknown number reaches
     * nobody unless the user listed that sender.
     */
    static final Set<String> SELECTOR_SOURCES = Set.of(NOTIFICATION, SMS, MISSED_CALL);
    static final Map<String, Set<String>> SENDER_GRANT_KEYS = Map.of(SMS, Set.of("personal"), MISSED_CALL, Set.of("unknown"));
    static final String[] SELECTOR_FIELDS = {"allowSenders", "allowPatterns", "denySenders", "denyPatterns"};
    static final int MAX_SELECTOR_ENTRIES = 32, MAX_SELECTOR_LENGTH = 120;

    /** Device signals the `device_context` source accepts, with their two states. */
    static final Map<String, Set<String>> DEVICE_SIGNALS = Map.of(
            "charging", Set.of("connected", "disconnected"),
            "bluetooth_audio", Set.of("connected", "disconnected"),
            "car_bluetooth", Set.of("connected", "disconnected"),
            "driving", Set.of("started", "stopped"));

    /** `file_download` categories that are announced; images, videos, packages and unknown types are not. */
    static final Set<String> DOWNLOAD_CATEGORIES = Set.of("document", "pdf", "spreadsheet", "presentation", "text", "audio", "archive");

    /** Package prefixes of Taku itself. Their notifications never become events (wake -> notify -> wake). */
    static final String[] TAKU_PACKAGE_PREFIXES = {"org.agentos.", "org.taku."};
    static final Set<String> TAKU_PACKAGES = Set.of("org.agentos", "org.taku");

    /** Task outcomes that are not a task finishing: TaskBroker control records and declined event proposals. */
    static final Set<String> NOT_TERMINAL = Set.of("control", "declined");

    static final int MAX_TITLE = 200, MAX_TEXT = 1000, MAX_NAME = 120, MAX_SUMMARY = 1000, MAX_ATTENDEES = 10;
    static final long CALENDAR_LEAD_MS = 15 * 60_000L;

    private ProactiveEventSources() {}

    static boolean firstParty(String source) { return PRODUCERS.containsKey(source); }

    /** The registry as data, for `events/status`: which producer may publish each source and who may bind it. */
    static JSONArray describe() throws Exception {
        JSONArray out = new JSONArray();
        for (String source : SOURCES) {
            JSONObject row = new JSONObject().put("source", source).put("producers", new JSONArray(PRODUCERS.get(source).stream().sorted().toList()))
                    .put("bindableBy", USER_GRANT.contains(source) ? "user" : "user_or_agent");
            if (SELECTOR_SOURCES.contains(source)) row.put("selectors", new JSONArray(SELECTOR_FIELDS));
            if (SENDER_GRANT_KEYS.containsKey(source)) row.put("senderGrantKeys", new JSONArray(SENDER_GRANT_KEYS.get(source).stream().sorted().toList()));
            out.put(row);
        }
        return out;
    }

    static boolean userGrantOnly(String source) { return USER_GRANT.contains(source); }

    static boolean allowed(String producer, String source) {
        Set<String> producers = PRODUCERS.get(source);
        return producers != null && producers.contains(producer);
    }

    static boolean takuPackage(String pkg) {
        if (pkg == null) return false;
        if (TAKU_PACKAGES.contains(pkg)) return true;
        for (String prefix : TAKU_PACKAGE_PREFIXES) if (pkg.startsWith(prefix)) return true;
        return false;
    }

    /** A skipped publication: a loop guard or a non-event, never an error the producer should retry. */
    static JSONObject skipped(String reason) throws Exception {
        return new JSONObject().put("skipped", true).put("reason", reason).put("deliveries", 0);
    }

    /**
     * Publish one first-party event. {@code producer} is the identity the integration layer verified
     * (signed package from the event-source provider, or {@link #BROKER} in process).
     */
    static JSONObject publish(ProactiveEventBus bus, String producer, String source, JSONObject fields, long now) throws Exception {
        return publish(bus, null, producer, source, fields, now);
    }

    /**
     * Same, with the {@code device_context} debounce gate. A device transition is not published here:
     * it waits in {@code gate} until it settles and {@link #publishSettled} releases it from the bus timer.
     */
    static JSONObject publish(ProactiveEventBus bus, DeviceContextGate gate, String producer, String source, JSONObject fields, long now) throws Exception {
        if (!firstParty(source)) throw new IllegalArgumentException("EVENT_SOURCE_INVALID");
        if (!allowed(producer, source)) throw new SecurityException("EVENT_PRODUCER_NOT_AUTHORIZED");
        JSONObject in = fields == null ? new JSONObject() : fields;
        Normalized event;
        switch (source) {
            case NOTIFICATION: event = notification(in); break;
            case LOCATION_ARRIVAL: event = arrival(in); break;
            case CALENDAR: event = calendar(in, now); break;
            case MEMORY_NUDGE: event = nudge(producer, in); break;
            case SCREENSHOT: event = screenshot(in); break;
            case FILE_DOWNLOAD: event = download(in); break;
            case SMS: event = sms(in); break;
            case MISSED_CALL: event = missedCall(in); break;
            case DEVICE_CONTEXT: return deviceContext(gate, producer, in, now);
            case HEARTBEAT: event = HeartbeatEvaluator.normalize(in); break;
            case REMOTE_BRIDGE: event = RemoteNodeBridge.normalize(in); break;
            case REMOTE_DELEGATE: event = remoteDelegate(in); break;
            case AMBIENT: event = AmbientEventHub.normalizeDelivery(in); break;
            default: event = subagent(in); break;
        }
        if (event.skip != null) return skipped(event.skip);
        toAmbient(source, event.matchKey, event.payload, now);
        return bus.publish(ProactiveEventBus.Producer.firstParty(producer, event.origin), source, event.matchKey, event.dedupeKey, event.payload);
    }

    /** What one source makes of its fields. {@code origin} is a conversation the event must never wake. */
    record Normalized(String matchKey, String dedupeKey, JSONObject payload, String origin, String skip) {
        static Normalized skip(String reason) { return new Normalized(null, null, null, null, reason); }
    }

    // ---------------------------------------------------------------- notification

    static Normalized notification(JSONObject in) throws Exception {
        String pkg = in.optString("packageName");
        if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+") || pkg.length() > MAX_NAME) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        // Taku's own notifications (assistant replies, Memory nudges, task status) would wake the agent that caused them.
        if (takuPackage(pkg)) return Normalized.skip("taku_self");
        String title = clip(in.optString("title"), MAX_TITLE, false), text = clip(in.optString("text"), MAX_TEXT, true);
        if (title.isEmpty() && text.isEmpty()) return Normalized.skip("empty");
        long postedAt = in.optLong("postedAt");
        JSONObject payload = new JSONObject().put("packageName", pkg).put("appName", clip(in.optString("appName", pkg), MAX_NAME, false))
                .put("title", title).put("text", text).put("postedAt", postedAt);
        String conversation = clip(in.optString("conversation"), MAX_NAME, false), group = clip(in.optString("group"), MAX_NAME, false);
        if (!conversation.isEmpty()) payload.put("conversation", conversation);
        if (!group.isEmpty()) payload.put("group", group);
        int length = in.optString("text").length();
        if (length > text.length()) payload.put("textTruncated", true).put("textLength", length);
        // Same notification key with the same words is the same event (a repost or an update that changed nothing visible).
        String identity = in.optString("key", Long.toString(postedAt));
        return new Normalized(pkg, "n:" + digest(pkg + "\n" + identity + "\n" + title + "\n" + text), payload, null, null);
    }

    // ---------------------------------------------------------------- location arrival

    static Normalized arrival(JSONObject in) throws Exception {
        String eventId = in.optString("eventId"), placeId = in.optString("placeId");
        if (eventId.isEmpty() || placeId.isEmpty() || eventId.length() > 128 || placeId.length() > 128) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        JSONObject payload = new JSONObject().put("placeId", clip(placeId, 128, false)).put("watchId", clip(in.optString("watchId"), 128, false))
                .put("arrivedAt", in.optLong("arrivedAtMs"));
        if (in.has("latitude") && in.has("longitude"))
            payload.put("center", new JSONObject().put("latitude", round(in.getDouble("latitude"), 3)).put("longitude", round(in.getDouble("longitude"), 3)));
        if (in.has("radiusMeters")) payload.put("radiusMeters", Math.round(in.getDouble("radiusMeters")));
        return new Normalized(key(placeId, "place-"), "arrival:" + printable(eventId), payload, null, null);
    }

    // ---------------------------------------------------------------- calendar

    static Normalized calendar(JSONObject in, long now) throws Exception {
        long eventId = in.optLong("eventId", -1), begin = in.optLong("begin", -1);
        if (eventId < 0 || begin <= 0) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        // The producer scans ahead; anything that already started or is beyond the lead window is not an approaching meeting.
        if (begin < now - 60_000 || begin > now + CALENDAR_LEAD_MS + 60_000) return Normalized.skip("outside_window");
        JSONObject payload = new JSONObject().put("eventId", eventId).put("title", clip(in.optString("title"), MAX_TITLE, false))
                .put("begin", begin).put("end", in.optLong("end", begin)).put("allDay", in.optBoolean("allDay"))
                .put("startsInMinutes", Math.max(0, (begin - now + 59_999) / 60_000));
        for (String field : new String[]{"location", "organizer", "calendarName"}) {
            String value = clip(in.optString(field), field.equals("location") ? MAX_TITLE : MAX_NAME, false);
            if (!value.isEmpty()) payload.put(field, value);
        }
        JSONArray attendees = in.optJSONArray("attendees"), shown = new JSONArray();
        int total = attendees == null ? 0 : attendees.length();
        for (int i = 0; i < total && shown.length() < MAX_ATTENDEES; i++) {
            JSONObject a = attendees.optJSONObject(i);
            if (a == null) continue;
            JSONObject row = new JSONObject();
            String name = clip(a.optString("name"), 80, false), email = clip(a.optString("email"), MAX_NAME, false), status = clip(a.optString("status"), 20, false);
            if (!name.isEmpty()) row.put("name", name);
            if (!email.isEmpty()) row.put("email", email);
            if (!status.isEmpty()) row.put("status", status);
            if (row.length() > 0) shown.put(row);
        }
        if (total > 0) payload.put("attendees", shown).put("attendeeCount", total);
        long calendarId = in.optLong("calendarId", -1);
        String matchKey = calendarId >= 0 ? "cal-" + calendarId : "cal-unknown";
        return new Normalized(matchKey, "cal:" + eventId + ":" + begin, payload, null, null);
    }

    // ---------------------------------------------------------------- memory nudges and accepted Proactivity hints

    static Normalized nudge(String producer, JSONObject in) throws Exception {
        if (PROACTIVITY_APP.equals(producer)) {
            String candidate = in.optString("candidateId"), observer = in.optString("observerId");
            if (candidate.isEmpty() || observer.isEmpty() || candidate.length() > 128) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
            JSONObject payload = new JSONObject().put("origin", "proactivity").put("candidateId", clip(candidate, 128, false))
                    .put("observerId", clip(observer, 128, false)).put("sourcePackage", clip(in.optString("sourcePackage"), MAX_NAME, false))
                    .put("policyRevision", in.optLong("policyRevision")).put("acceptedAt", in.optLong("acceptedAt"))
                    .put("recordCount", in.optInt("recordCount"));
            return new Normalized(key("proactivity:" + observer, "proactivity:"), "hint:" + printable(candidate), payload, null, null);
        }
        long id = in.optLong("nudgeId", -1);
        String kind = in.optString("kind");
        if (id <= 0 || !kind.matches("[a-z][a-z0-9_]{0,31}")) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String body = in.optString("body");
        JSONObject payload = new JSONObject().put("origin", "memory").put("nudgeId", id).put("kind", kind)
                .put("title", clip(in.optString("title"), MAX_TITLE, false)).put("summary", clip(body, MAX_SUMMARY, true))
                .put("createdAt", in.optLong("createdAt"));
        String anchor = clip(in.optString("anchor"), MAX_NAME, false);
        if (!anchor.isEmpty()) payload.put("anchor", anchor);
        if (body.length() > MAX_SUMMARY) payload.put("summaryTruncated", true);
        return new Normalized("memory:" + kind, "nudge:" + id, payload, null, null);
    }

    // ---------------------------------------------------------------- sub-agent / background task completion

    static Normalized subagent(JSONObject in) throws Exception {
        String taskId = in.optString("taskId"), status = in.optString("status");
        if (!taskId.matches("[0-9]{1,19}") || !status.matches("[a-z][a-z_-]{0,31}")) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        if (NOT_TERMINAL.contains(status)) return Normalized.skip("not_terminal");
        // A turn the bus itself started never reports back: otherwise A wakes on B's completion, B on A's, forever.
        if (in.optBoolean("eventWake")) return Normalized.skip("event_wake");
        String normalized = status.equals("invalid-record") ? "failed" : status;
        String thread = in.optString("threadId");
        JSONObject payload = new JSONObject().put("taskId", taskId).put("status", normalized)
                .put("summary", clip(in.optString("summary"), MAX_SUMMARY, true)).put("parentTaskId", clip(in.optString("parentTaskId"), 40, false))
                .put("threadId", thread.matches("[a-f0-9-]{36}") ? thread : "").put("finishedAt", in.optLong("finishedAt"));
        if (in.optString("summary").length() > MAX_SUMMARY) payload.put("summaryTruncated", true);
        // The finishing conversation never hears about itself.
        return new Normalized(normalized.replace('-', '_'), "task:" + taskId + ":" + normalized, payload, thread.matches("[a-f0-9-]{36}") ? thread : null, null);
    }

    /**
     * The end of one delegated run on the owner's machine. Match key is the node ID (bind `*` for every
     * machine); one event per task, turn and final state (a multi-turn native run ends once per turn, so turn 2's
     * "completed" is news even after turn 1's; the first turn keeps its original key). The summary comes from the other
     * machine: untrusted data.
     */
    static Normalized remoteDelegate(JSONObject in) throws Exception {
        String taskId = in.optString("taskId"), nodeId = in.optString("nodeId"), status = in.optString("status");
        if (!taskId.matches("dg_[0-9a-f]{8,32}") || !nodeId.matches("[a-z0-9][a-z0-9_-]{0,31}")
                || !Set.of("completed", "failed", "cancelled").contains(status)) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String thread = in.optString("threadId");
        JSONObject payload = new JSONObject().put("origin", "remote_delegate").put("taskId", taskId).put("nodeId", nodeId)
                .put("nodeLabel", clip(in.optString("nodeLabel"), 80, false)).put("title", clip(in.optString("title"), MAX_TITLE, false))
                .put("status", status).put("summary", clip(in.optString("summary"), MAX_SUMMARY, true))
                .put("notice", clip(in.optString("notice"), 300, false)).put("elapsedMs", Math.max(0, in.optLong("elapsedMs")))
                .put("runner", clip(in.optString("runner"), 64, false)).put("threadId", thread.matches("[a-f0-9-]{36}") ? thread : "")
                .put("finishedAt", in.optLong("finishedAt"));
        // Who did the work and where (the chat's delegation card): provider family, model, effort, runtime and its thread.
        String provider = in.optString("provider"), effort = in.optString("effort"), backend = in.optString("backend");
        String model = in.optString("model"), remoteThread = in.optString("remoteThreadId");
        payload.put("provider", Set.of("claude", "codex", "gemini", "auto").contains(provider) ? provider : "")
                .put("model", model.matches("[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,79}") ? model : "")
                .put("effort", Set.of("low", "medium", "high", "max").contains(effort) ? effort : "")
                .put("backend", Set.of("t3", "cli").contains(backend) ? backend : "")
                .put("remoteThreadId", remoteThread.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}") ? remoteThread : "")
                .put("startedAtMs", Math.max(0, in.optLong("startedAtMs"))).put("finishedAtMs", Math.max(0, in.optLong("finishedAtMs")));
        if (in.optString("summary").length() > MAX_SUMMARY) payload.put("summaryTruncated", true);
        Object rawTurn = in.opt("turn");
        int turn = rawTurn instanceof Number n && n.intValue() == n.doubleValue() && n.intValue() >= 1 && n.intValue() <= 200 ? n.intValue() : 1;
        payload.put("turn", turn);
        String project = in.optString("projectId");
        if (project.matches("proj_[0-9a-f]{16}")) payload.put("projectId", project);
        return new Normalized(nodeId, "delegate:" + taskId + (turn > 1 ? ":t" + turn : "") + ":" + status, payload, null, null);
    }

    // ---------------------------------------------------------------- screenshot

    /**
     * A new image in the screenshots collection. Only metadata: the image itself stays in MediaStore and
     * an agent that needs it reads it through the normal, permission-checked media path.
     */
    static Normalized screenshot(JSONObject in) throws Exception {
        long mediaId = in.optLong("mediaId", -1);
        if (mediaId <= 0) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String relativePath = clip(in.optString("relativePath"), MAX_NAME, false);
        if (!relativePath.toLowerCase(Locale.ROOT).contains("screenshots")) return Normalized.skip("not_screenshot");
        String owner = in.optString("ownerPackage"), app = in.optString("appPackage");
        // Taku's own captures (notebook, agent screen reads) would turn every agent screenshot into a wake.
        if (takuPackage(owner) || takuPackage(app)) return Normalized.skip("taku_self");
        if (SensitiveAppPolicy.isSensitivePackage(app) || SensitiveAppPolicy.isSensitivePackage(owner)) return Normalized.skip("sensitive_app");
        JSONObject payload = new JSONObject().put("mediaId", mediaId).put("uri", "content://media/external/images/media/" + mediaId)
                .put("displayName", clip(in.optString("displayName"), MAX_NAME, false)).put("relativePath", relativePath)
                .put("takenAt", in.optLong("takenAt")).put("width", Math.max(0, in.optInt("width"))).put("height", Math.max(0, in.optInt("height")))
                .put("sizeBytes", Math.max(0, in.optLong("sizeBytes")));
        boolean appKnown = validPackage(app);
        if (appKnown) payload.put("appPackage", app);
        String appLabel = clip(in.optString("appLabel"), MAX_NAME, false);
        if (!appLabel.isEmpty()) payload.put("appLabel", appLabel);
        return new Normalized(appKnown ? app : "unknown_app", "shot:" + mediaId, payload, null, null);
    }

    // ---------------------------------------------------------------- file download

    /** A finished file in Downloads. Metadata only; the task service never opens the file. */
    static Normalized download(JSONObject in) throws Exception {
        long mediaId = in.optLong("mediaId", -1);
        String name = in.optString("displayName");
        if (mediaId <= 0 || name.isBlank()) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        if (in.optBoolean("pending")) return Normalized.skip("pending");
        String owner = in.optString("ownerPackage");
        if (takuPackage(owner)) return Normalized.skip("taku_self");
        if (SensitiveAppPolicy.isSensitivePackage(owner)) return Normalized.skip("sensitive_app");
        String mime = in.optString("mimeType").toLowerCase(Locale.ROOT);
        if (!mime.matches("[a-z0-9.+-]{1,40}/[a-z0-9.+_-]{1,80}")) mime = "application/octet-stream";
        String category = downloadCategory(mime, name);
        if (!DOWNLOAD_CATEGORIES.contains(category)) return Normalized.skip("unsupported_type");
        long size = Math.max(0, in.optLong("sizeBytes"));
        String displayName = clip(name, MAX_NAME, false);
        JSONObject payload = new JSONObject().put("mediaId", mediaId).put("uri", "content://media/external/downloads/" + mediaId)
                .put("displayName", displayName).put("mimeType", mime).put("category", category).put("sizeBytes", size)
                .put("relativePath", clip(in.optString("relativePath", "Download/"), MAX_NAME, false)).put("addedAt", in.optLong("addedAt"));
        if (validPackage(owner)) payload.put("ownerPackage", owner);
        // The same row seen again is one event; a row whose name or size changed (a replaced file) is a new one.
        return new Normalized(category, "dl:" + mediaId + ":" + digest(name + "\n" + size + "\n" + mime).substring(0, 16), payload, null, null);
    }

    static String downloadCategory(String mime, String name) {
        String extension = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (mime.equals("application/pdf") || extension.equals("pdf")) return "pdf";
        if (mime.contains("spreadsheet") || mime.contains("excel") || mime.equals("text/csv") || Set.of("xls", "xlsx", "csv", "ods", "numbers").contains(extension)) return "spreadsheet";
        if (mime.contains("presentation") || mime.contains("powerpoint") || Set.of("ppt", "pptx", "odp", "key").contains(extension)) return "presentation";
        if (mime.contains("msword") || mime.contains("wordprocessing") || mime.contains("opendocument.text") || mime.equals("application/rtf")
                || Set.of("doc", "docx", "odt", "rtf", "pages", "epub").contains(extension)) return "document";
        if (mime.startsWith("audio/") || Set.of("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr").contains(extension)) return "audio";
        if (mime.contains("zip") || mime.contains("compressed") || mime.contains("x-tar") || mime.contains("x-7z") || mime.contains("x-rar")
                || Set.of("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz").contains(extension)) return "archive";
        if (mime.equals("text/plain") || mime.equals("text/markdown") || Set.of("txt", "md").contains(extension)) return "text";
        if (mime.startsWith("image/")) return "image";
        if (mime.startsWith("video/")) return "video";
        if (mime.equals("application/vnd.android.package-archive") || extension.equals("apk")) return "package";
        return "other";
    }

    // ---------------------------------------------------------------- sms

    /**
     * A received text message. One-time codes never pass: {@link OneTimeCodeFilter} drops them before
     * anything is stored (the Assistant's receiver drops them before the call too). The category is the
     * match key; a `personal` message is delivered only to a binding whose allow list names the sender.
     */
    static Normalized sms(JSONObject in) throws Exception {
        String sender = in.optString("sender").trim(), body = in.optString("body");
        if (sender.isEmpty() || sender.length() > 64) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        if (OneTimeCodeFilter.matches(body) || OneTimeCodeFilter.matches(sender)) return Normalized.skip("one_time_code");
        String text = clip(body, MAX_TEXT, true);
        if (text.isEmpty()) return Normalized.skip("empty");
        String category = smsCategory(body);
        long receivedAt = in.optLong("receivedAt");
        JSONObject payload = new JSONObject().put("sender", clip(sender, 64, false)).put("category", category).put("body", text).put("receivedAt", receivedAt);
        String contact = clip(in.optString("contactName"), MAX_NAME, false);
        if (!contact.isEmpty()) payload.put("contactName", contact);
        if (body.length() > text.length()) payload.put("bodyTruncated", true).put("bodyLength", body.length());
        return new Normalized(category, "sms:" + digest(sender + "\n" + receivedAt + "\n" + body), payload, null, null);
    }

    private static final Pattern SMS_BILL = Pattern.compile("账单|帳單|还款|還款|扣款|消费|消費|余额|餘額|缴费|繳費|话费|話費|欠费|欠費|bill|statement|payment due|amount due|charged|invoice|balance");
    private static final Pattern SMS_DELIVERY = Pattern.compile("快递|快遞|包裹|派送|签收|簽收|物流|驿站|驛站|配送|运单|運單|parcel|package|delivered|delivery|shipment|shipped|tracking|courier");
    private static final Pattern SMS_TRAVEL = Pattern.compile("航班|登机|登機|值机|值機|列车|列車|车次|車次|高铁|高鐵|火车|火車|酒店|入住|行程|出行|flight|boarding|gate|train|hotel|check-in|itinerary|reservation|booking");
    private static final Pattern SMS_NOTICE = Pattern.compile("通知|提醒|公告|预约|預約|notice|reminder|appointment|alert|scheduled");

    /** Mechanical keyword category of a message; anything else is `personal`. */
    static String smsCategory(String body) {
        String lower = body == null ? "" : body.toLowerCase(Locale.ROOT);
        if (SMS_BILL.matcher(lower).find()) return "bill";
        if (SMS_DELIVERY.matcher(lower).find()) return "delivery";
        if (SMS_TRAVEL.matcher(lower).find()) return "travel";
        if (SMS_NOTICE.matcher(lower).find()) return "notice";
        return "personal";
    }

    // ---------------------------------------------------------------- missed call

    /**
     * A missed call from the system call log. Withheld and unknown numbers are dropped; a number that is
     * not a contact is keyed `unknown` and delivered only to a binding whose allow list names it.
     */
    static Normalized missedCall(JSONObject in) throws Exception {
        long callId = in.optLong("callId", -1);
        if (callId <= 0) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String number = in.optString("number").trim(), presentation = in.optString("presentation", "allowed");
        if (!"allowed".equals(presentation) || number.isEmpty() || number.equals("-1") || number.equals("-2")) return Normalized.skip("anonymous");
        if (number.length() > 40) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String contact = clip(in.optString("contactName"), MAX_NAME, false);
        boolean known = in.optBoolean("contactKnown") && !contact.isEmpty();
        JSONObject payload = new JSONObject().put("callId", callId).put("number", clip(number, 40, false)).put("contactKnown", known)
                .put("at", in.optLong("at"));
        if (known) payload.put("contactName", contact);
        int rings = in.optInt("ringSeconds", -1);
        if (rings >= 0) payload.put("ringSeconds", Math.min(rings, 600));
        return new Normalized(known ? "contact" : "unknown", "call:" + callId, payload, null, null);
    }

    // ---------------------------------------------------------------- device context

    /** Record a raw device state in the gate; the event follows from {@link #publishSettled} once it held. */
    static JSONObject deviceContext(DeviceContextGate gate, String producer, JSONObject in, long now) throws Exception {
        if (gate == null) throw new IllegalStateException("EVENT_SOURCE_UNAVAILABLE");
        String signal = in.optString("signal"), state = in.optString("state");
        Set<String> states = DEVICE_SIGNALS.get(signal);
        if (states == null || !states.contains(state)) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String device = in.optString("deviceId");
        if (!device.isEmpty() && !device.matches("[a-f0-9]{8,64}")) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        JSONObject payload = new JSONObject().put("signal", signal).put("state", state).put("changedAt", in.optLong("changedAt", now));
        String plug = in.optString("plugType");
        if (signal.equals("charging") && Set.of("ac", "usb", "wireless", "dock").contains(plug)) payload.put("plugType", plug);
        String name = clip(in.optString("deviceName"), 80, false);
        if (signal.endsWith("bluetooth_audio") || signal.equals("car_bluetooth")) {
            if (!name.isEmpty()) payload.put("deviceName", name);
            if (!device.isEmpty()) payload.put("deviceId", device.substring(0, Math.min(16, device.length())));
        }
        String channel = signal + (device.isEmpty() ? "" : ":" + device);
        String verdict = gate.observe(new DeviceContextGate.Observation(producer, channel, state, signal + "." + state, payload, now));
        return skipped(verdict).put("settleMs", DeviceContextGate.SETTLE_MS);
    }

    /** Publish the device transitions that settled. Called from the bus timer; a failure only drops that transition. */
    static int publishSettled(ProactiveEventBus bus, DeviceContextGate gate, long now) {
        int published = 0;
        for (DeviceContextGate.Transition transition : gate.due(now)) {
            DeviceContextGate.Observation o = transition.observation();
            try {
                JSONObject payload = new JSONObject(o.payload().toString()).put("previousState", transition.previous()).put("settledAt", transition.settledAt());
                toAmbient(DEVICE_CONTEXT, o.matchKey(), payload, now);
                bus.publish(ProactiveEventBus.Producer.firstParty(o.producer(), null), DEVICE_CONTEXT, o.matchKey(),
                        "ctx:" + digest(o.channel()).substring(0, 12) + ":" + o.state() + ":" + transition.settledAt(), payload);
                published++;
            } catch (Exception failure) {
                System.err.println("Device context event not published: " + failure.getMessage());
            }
        }
        return published;
    }

    // ---------------------------------------------------------------- sender selectors

    /**
     * Validate a binding's selector lists. Returns the normalized lists (empty lists omitted), or throws.
     * Senders match a whole field case-insensitively; patterns are globs ({@code *} any run, {@code ?} one
     * character) over the same fields. Matching is mechanical: no field is interpreted.
     */
    static JSONObject selectors(String source, JSONObject spec, JSONObject before) throws Exception {
        JSONObject out = new JSONObject();
        boolean any = false;
        for (String field : SELECTOR_FIELDS) {
            Object raw = spec.has(field) ? spec.opt(field) : before == null ? null : before.opt(field);
            if (raw == null || raw == JSONObject.NULL) continue;
            if (!(raw instanceof JSONArray list) || list.length() > MAX_SELECTOR_ENTRIES) throw new IllegalArgumentException("EVENT_SELECTOR_INVALID");
            JSONArray clean = new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                Object entry = list.get(i);
                if (!(entry instanceof String text)) throw new IllegalArgumentException("EVENT_SELECTOR_INVALID");
                String value = ProactiveEventBus.line(text, MAX_SELECTOR_LENGTH);
                if (value.isEmpty() || field.endsWith("Patterns") && value.replace("*", "").replace("?", "").isEmpty())
                    throw new IllegalArgumentException("EVENT_SELECTOR_INVALID");
                clean.put(value);
            }
            if (clean.length() == 0) continue;
            any = true;
            out.put(field, clean);
        }
        if (any && !SELECTOR_SOURCES.contains(source)) throw new IllegalArgumentException("EVENT_SELECTOR_UNSUPPORTED");
        return out;
    }

    /** The sender and title fields a selector compares, per source. */
    static List<String> selectorValues(String source, JSONObject payload) {
        List<String> values = new ArrayList<>();
        String[] fields = switch (source) {
            case NOTIFICATION -> new String[]{"title", "conversation"};
            case SMS -> new String[]{"sender", "contactName"};
            case MISSED_CALL -> new String[]{"number", "contactName"};
            default -> new String[0];
        };
        for (String field : fields) {
            String value = payload.optString(field).trim();
            if (!value.isEmpty()) values.add(value.toLowerCase(Locale.ROOT));
        }
        return values;
    }

    /**
     * Whether {@code binding} takes this event: deny lists win, then a non-empty allow list must match, and
     * a sender-grant key (personal SMS, unknown caller) needs an allow-list match even without one.
     */
    static boolean selects(JSONObject binding, String source, String matchKey, Object payload) {
        boolean grantKey = SENDER_GRANT_KEYS.getOrDefault(source, Set.of()).contains(matchKey);
        if (!SELECTOR_SOURCES.contains(source)) return true;
        boolean hasAllow = binding.has("allowSenders") || binding.has("allowPatterns");
        boolean hasDeny = binding.has("denySenders") || binding.has("denyPatterns");
        if (!hasAllow && !hasDeny && !grantKey) return true;
        List<String> values = payload instanceof JSONObject object ? selectorValues(source, object) : List.of();
        if (matchesAny(values, binding.optJSONArray("denySenders"), false) || matchesAny(values, binding.optJSONArray("denyPatterns"), true)) return false;
        if (!hasAllow) return !grantKey;
        return matchesAny(values, binding.optJSONArray("allowSenders"), false) || matchesAny(values, binding.optJSONArray("allowPatterns"), true);
    }

    private static boolean matchesAny(List<String> values, JSONArray entries, boolean glob) {
        if (entries == null) return false;
        for (int i = 0; i < entries.length(); i++) {
            String entry = entries.optString(i).toLowerCase(Locale.ROOT);
            for (String value : values) if (glob ? globMatch(entry, value) : normalizedSender(entry).equals(normalizedSender(value))) return true;
        }
        return false;
    }

    /** Senders compare without spaces and dashes so "+86 138-0000-0000" equals "+8613800000000". */
    private static String normalizedSender(String value) {
        return value.replaceAll("[\\s()-]", "");
    }

    /** Linear-time glob match ({@code *} and {@code ?}); no regular expression is built from user text. */
    static boolean globMatch(String pattern, String text) {
        int p = 0, t = 0, star = -1, mark = 0;
        while (t < text.length()) {
            if (p < pattern.length() && (pattern.charAt(p) == '?' || pattern.charAt(p) == text.charAt(t))) { p++; t++; }
            else if (p < pattern.length() && pattern.charAt(p) == '*') { star = p++; mark = t; }
            else if (star >= 0) { p = star + 1; t = ++mark; }
            else return false;
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }

    /**
     * Fields of a finished TaskBroker task, read from its directory (request, state, result). Never
     * throws for a damaged record: a record that cannot be read reports nothing.
     */
    static JSONObject taskFields(File directory, String outcome, long now) throws Exception {
        JSONObject request = readJson(new File(directory, "request.json")), state = readJson(new File(directory, "state.json"));
        String result = readText(new File(directory, "result.txt"));
        String summary = result.isBlank() ? state.optString("message") : result;
        return new JSONObject().put("taskId", directory.getName()).put("status", outcome == null ? "" : outcome.trim())
                .put("summary", summary).put("parentTaskId", request.optString("parentTaskId"))
                .put("threadId", request.optString("conversationId")).put("finishedAt", now)
                .put("eventWake", request.has("eventWake") || "agent_control".equals(request.optString("kind")));
    }

    // ---------------------------------------------------------------- helpers

    /** Control characters removed (newlines kept only in body text), trimmed, cut to {@code max} with an ellipsis. */
    static String clip(String value, int max, boolean multiline) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(c -> {
            if (c == '\n' && multiline) out.append('\n');
            else if (Character.isISOControl(c)) out.append(' ');
            else out.appendCodePoint(c);
        });
        String text = out.toString().trim();
        if (text.length() <= max) return text;
        int cut = max - 1;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + "…";
    }

    static boolean validPackage(String pkg) {
        return pkg != null && pkg.length() <= MAX_NAME && pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
    }

    /** {@code value} as a match key when it is one, otherwise a stable hashed key with {@code prefix}. */
    static String key(String value, String prefix) {
        if (value.length() <= 120 && value.matches("[A-Za-z0-9_.:@/+=-]+")) return value;
        return prefix + digest(value).substring(0, 16);
    }

    static String printable(String value) {
        return value.matches("[\\x21-\\x7e]{1,150}") ? value : digest(value);
    }

    static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 16; i++) hex.append(String.format("%02x", hash[i]));
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static double round(double value, int places) {
        if (!Double.isFinite(value)) return 0;
        return new BigDecimal(value).setScale(places, RoundingMode.HALF_UP).doubleValue();
    }

    private static JSONObject readJson(File file) {
        String text = readText(file);
        try { return text.isEmpty() ? new JSONObject() : new JSONObject(text); } catch (Exception damaged) { return new JSONObject(); }
    }

    private static String readText(File file) {
        try {
            if (!file.isFile() || file.length() > 2_097_152) return "";
            return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Exception unreadable) {
            return "";
        }
    }
}
