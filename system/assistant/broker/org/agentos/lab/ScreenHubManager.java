package org.agentos.lab;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Unified Screen Hub: one protocol for every screen the owner's agent may look at and operate, whether it is
 * this phone's background screen or a Mac that opted in.
 *
 * <p>Eight calls, all through the {@code haipro} native op (open access: {@code screen/<name>} behind
 * {@code taku.root}; the agent-app: the gateway action {@code screens}, {@link #GUI_OPERATIONS} only):
 * {@code screen/list}, {@code screen/snapshot}, {@code screen/screenshot}, {@code screen/click},
 * {@code screen/type}, {@code screen/press}, {@code screen/scroll}, {@code screen/launch}. Every call except
 * {@code screen/list} names its {@code target}:
 * <ul>
 *   <li>{@code local:bg}: this phone's background screen, through a {@link LocalDriver} that wraps the existing
 *       dedicated-screen leases (TaskBroker attaches the device driver). Looking never grants input: a click,
 *       scroll or key goes through the same user-takeover gate as the workspace page, so it is refused while the
 *       agent holds the screen ({@code SCREEN_USER_CONTROL_REQUIRED}).</li>
 *   <li>{@code remote:<nodeId>}: a machine from {@code remote-nodes.json}, reached with the signed synchronous
 *       {@link RemoteNodeBridge#call} ({@code screen.info}, {@code screen.snapshot}, ... ). Each task must be listed
 *       for that node on the phone and enabled on the machine ({@code --tasks}); either side can refuse it.</li>
 * </ul>
 *
 * <p>Coordinates are normalized ({@code x}, {@code y} in 0..1 of the screen, the default) or, with
 * {@code space:"screen"}, integers in the target's {@code coordinateSpace} as {@code screen/list} reports it.
 * {@code screen/list} always answers: a machine that cannot be reached is listed {@code online:false} with its
 * error and its last known size, never failing the phone's own entry. Everything a machine returns is untrusted
 * outside content and is re-validated here (image bytes, sizes, element text).
 */
final class ScreenHubManager {
    static final String LOCAL_TARGET = "local:bg", REMOTE_PREFIX = "remote:", TASK_PREFIX = "screen.";
    static final List<String> OPERATIONS = List.of("snapshot", "screenshot", "click", "type", "press", "scroll", "launch");
    static final Set<String> ACTIONS = Set.of("screen/list", "screen/snapshot", "screen/screenshot", "screen/click", "screen/type",
            "screen/press", "screen/scroll", "screen/launch");
    /** What the agent-app's screen workspace may do (gateway action {@code screens}, operation = suffix). */
    static final Set<String> GUI_OPERATIONS = Set.of("list", "screenshot", "click", "type", "press", "scroll");
    static final Set<String> KEYS = Set.of("enter", "escape", "backspace", "tab", "space", "delete", "up", "down", "left", "right",
            "home", "end", "pageup", "pagedown", "back");
    static final Set<String> MODIFIERS = Set.of("cmd", "shift", "alt", "ctrl");
    static final int MAX_TEXT = 2000, MAX_SCROLL = 50, MAX_ELEMENTS = 400, DEFAULT_ELEMENTS = 200, MAX_COORDINATE = 100_000;
    static final int MIN_WIDTH = 320, MAX_WIDTH = 1600, MAX_REMOTE_NODES = 8;
    /** A screenshot as base64 text: a remote one is already bounded by the 64 KiB call answer; a local one by this. */
    static final int MAX_IMAGE_CHARS = 1_600_000;
    static final long LIST_TIMEOUT_MS = 6_000;
    private static final Pattern NODE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    private static final Pattern UUID = Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    private static final Pattern SCREEN_KEY = Pattern.compile("task-[a-f0-9]{20}");
    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
    /** An app name or bundle ID: letters, digits, spaces and a few separators, never starting with "-". */
    private static final Pattern APP = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} ._()&'+-]{0,99}");
    private static final Set<String> COMMON = Set.of("target");
    private static final Set<String> LEASE = Set.of("threadId", "screenKey", "generation");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "snapshot", Set.of("maxElements"),
            "screenshot", Set.of("maxWidth"),
            "click", Set.of("x", "y", "space", "button", "count"),
            "type", Set.of("text"),
            "press", Set.of("key", "modifiers"),
            "scroll", Set.of("x", "y", "space", "dx", "dy"),
            "launch", Set.of("app"));

    /**
     * This phone's background screen. {@code info} lists it; {@code run} performs one validated operation
     * ({@link #OPERATIONS}) with a request already checked by the hub: {@code lease} (optional exact lease),
     * {@code x}/{@code y} with {@code space}, {@code dx}/{@code dy}, {@code key}, {@code text} or {@code app}.
     * A driver refuses what it cannot do with {@code SCREEN_CAPABILITY_UNSUPPORTED}.
     */
    interface LocalDriver {
        /** {@code online}, {@code status}, {@code width}, {@code height}, {@code capabilities}, {@code screens} (leases). */
        JSONObject info() throws Exception;
        JSONObject run(String operation, JSONObject request) throws Exception;
    }

    final RemoteNodeBridge remote;
    private final LongSupplier clock;
    private final ExecutorService pool;
    private final Map<String, JSONObject> lastSeen = new HashMap<>();
    volatile LocalDriver local;
    /** How long `screen/list` waits for all machines together; tests shorten it. */
    volatile long listTimeoutMs = LIST_TIMEOUT_MS;

    ScreenHubManager(RemoteNodeBridge remote, LongSupplier clock) {
        this.remote = remote;
        this.clock = clock;
        this.pool = Executors.newFixedThreadPool(4, task -> {
            Thread thread = new Thread(task, "haipro-screen-hub");
            thread.setDaemon(true);
            return thread;
        });
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        String operation = action.substring("screen/".length());
        if (operation.equals("list")) {
            WorkItemStore.only(spec, Set.of());
            return list();
        }
        String target = string(spec, "target", "", "SCREEN_TARGET_INVALID");
        if (target.isEmpty()) throw new IllegalArgumentException("SCREEN_TARGET_REQUIRED");
        boolean isLocal = target.equals(LOCAL_TARGET);
        String nodeId = "";
        if (!isLocal) {
            if (!target.startsWith(REMOTE_PREFIX)) throw new IllegalArgumentException("SCREEN_TARGET_INVALID");
            nodeId = target.substring(REMOTE_PREFIX.length());
            if (!NODE.matcher(nodeId).matches()) throw new IllegalArgumentException("SCREEN_TARGET_INVALID");
        }
        java.util.HashSet<String> allowed = new java.util.HashSet<>(COMMON);
        allowed.addAll(FIELDS.get(operation));
        if (isLocal) allowed.addAll(LEASE);
        WorkItemStore.only(spec, allowed);
        JSONObject request = request(operation, spec);
        if (isLocal) {
            LocalDriver driver = local;
            if (driver == null) throw new IllegalStateException("SCREEN_LOCAL_UNAVAILABLE");
            JSONObject lease = lease(spec);
            if (lease != null) request.put("lease", lease);
            JSONObject answer = driver.run(operation, request);
            return finish(operation, target, answer == null ? new JSONObject() : answer, false);
        }
        JSONObject node = enabledNode(nodeId, TASK_PREFIX + operation);
        JSONObject answer = remote.call(node.getString("id"), TASK_PREFIX + operation, request);
        return finish(operation, target, answer, true).put("nodeId", node.getString("id")).put("label", node.optString("label"));
    }

    // ---------------------------------------------------------------- list

    /** This phone's background screen first, then every machine with {@code screen.info}, queried in parallel. */
    JSONObject list() throws Exception {
        JSONArray screens = new JSONArray(), errors = new JSONArray();
        LocalDriver driver = local;
        if (driver != null) {
            JSONObject entry = new JSONObject().put("target", LOCAL_TARGET).put("kind", "local");
            try {
                JSONObject info = driver.info();
                entry.put("online", info.optBoolean("online")).put("status", info.optString("status", "idle"));
                copySize(info, entry);
                entry.put("capabilities", capabilities(info.optJSONArray("capabilities"), null));
                if (info.optJSONArray("screens") != null) entry.put("screens", info.getJSONArray("screens"));
            } catch (Exception unavailable) {
                entry.put("online", false).put("status", "unavailable").put("error", code(unavailable)).put("capabilities", new JSONArray());
            }
            screens.put(entry);
        }
        List<JSONObject> nodes = new ArrayList<>();
        try {
            if (remote != null) for (JSONObject node : remote.configuredNodes())
                if (tasks(node).contains(TASK_PREFIX + "info") && nodes.size() < MAX_REMOTE_NODES) nodes.add(node);
        } catch (Exception broken) {
            // A broken node config must not hide this phone's own screen.
            errors.put(new JSONObject().put("target", "*").put("code", code(broken)));
        }
        List<Future<JSONObject>> answers = new ArrayList<>();
        for (JSONObject node : nodes) {
            String id = node.getString("id");
            answers.add(pool.submit(() -> remote.call(id, TASK_PREFIX + "info", new JSONObject())));
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(listTimeoutMs);
        for (int i = 0; i < nodes.size(); i++) {
            JSONObject node = nodes.get(i);
            String id = node.getString("id");
            JSONObject entry = new JSONObject().put("target", REMOTE_PREFIX + id).put("kind", "remote").put("nodeId", id)
                    .put("label", node.optString("label", id));
            try {
                JSONObject info = answers.get(i).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                entry.put("online", true).put("status", "online");
                copySize(info, entry);
                String platform = clip(info.optString("platform"), 32);
                if (!platform.isEmpty()) entry.put("platform", platform);
                entry.put("capabilities", capabilities(info.optJSONArray("capabilities"), tasks(node)));
                long now = clock.getAsLong();
                entry.put("lastSeenAt", now);
                synchronized (lastSeen) { lastSeen.put(id, new JSONObject(entry.toString())); }
            } catch (Exception failure) {
                answers.get(i).cancel(true);
                Throwable cause = failure instanceof java.util.concurrent.ExecutionException && failure.getCause() != null ? failure.getCause() : failure;
                String code = failure instanceof java.util.concurrent.TimeoutException ? "REMOTE_NODE_TIMEOUT"
                        : cause instanceof Exception ? code((Exception) cause) : "REMOTE_NODE_UNREACHABLE";
                entry.put("online", false).put("status", "offline").put("error", code).put("capabilities", new JSONArray());
                JSONObject known;
                synchronized (lastSeen) { known = lastSeen.get(id); }
                if (known != null) {
                    copySize(known, entry);
                    entry.put("lastSeenAt", known.optLong("lastSeenAt"));
                }
                errors.put(new JSONObject().put("target", REMOTE_PREFIX + id).put("code", code));
            }
            screens.put(entry);
        }
        JSONObject result = new JSONObject().put("schema", "haipro.screens/1").put("screens", screens);
        if (errors.length() > 0) result.put("errors", errors);
        return result;
    }

    // ---------------------------------------------------------------- requests

    /** The operation's input, validated once here for both drivers. */
    static JSONObject request(String operation, JSONObject spec) throws Exception {
        JSONObject out = new JSONObject();
        switch (operation) {
            case "snapshot":
                out.put("maxElements", integer(spec, "maxElements", DEFAULT_ELEMENTS, 1, MAX_ELEMENTS, "SCREEN_FIELD_INVALID"));
                break;
            case "screenshot":
                if (spec.has("maxWidth")) out.put("maxWidth", integer(spec, "maxWidth", 0, MIN_WIDTH, MAX_WIDTH, "SCREEN_FIELD_INVALID"));
                break;
            case "click": {
                point(spec, out, true);
                String button = string(spec, "button", "left", "SCREEN_BUTTON_INVALID");
                if (!button.equals("left") && !button.equals("right")) throw new IllegalArgumentException("SCREEN_BUTTON_INVALID");
                int count = integer(spec, "count", 1, 1, 2, "SCREEN_FIELD_INVALID");
                if (!button.equals("left")) out.put("button", button);
                if (count != 1) out.put("count", count);
                break;
            }
            case "type": {
                String text = string(spec, "text", "", "SCREEN_TEXT_INVALID");
                if (text.isEmpty() || text.length() > MAX_TEXT) throw new IllegalArgumentException("SCREEN_TEXT_INVALID");
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c < 0x20 && c != '\n' && c != '\t' || c == 0x7f) throw new IllegalArgumentException("SCREEN_TEXT_INVALID");
                }
                out.put("text", text);
                break;
            }
            case "press": {
                String key = string(spec, "key", "", "SCREEN_KEY_INVALID").toLowerCase(Locale.ROOT);
                if (!KEYS.contains(key) && !key.matches("[a-z0-9]")) throw new IllegalArgumentException("SCREEN_KEY_INVALID");
                out.put("key", key);
                if (spec.has("modifiers")) {
                    if (!(spec.opt("modifiers") instanceof JSONArray raw) || raw.length() > MODIFIERS.size()) throw new IllegalArgumentException("SCREEN_KEY_INVALID");
                    JSONArray modifiers = new JSONArray();
                    java.util.Set<String> seen = new java.util.HashSet<>();
                    for (int i = 0; i < raw.length(); i++) {
                        Object one = raw.opt(i);
                        if (!(one instanceof String) || !MODIFIERS.contains(one) || !seen.add((String) one)) throw new IllegalArgumentException("SCREEN_KEY_INVALID");
                        modifiers.put(one);
                    }
                    if (modifiers.length() > 0) out.put("modifiers", modifiers);
                }
                if (key.matches("[a-z0-9]") && !out.has("modifiers")) throw new IllegalArgumentException("SCREEN_KEY_INVALID");
                break;
            }
            case "scroll": {
                int dx = integer(spec, "dx", 0, -MAX_SCROLL, MAX_SCROLL, "SCREEN_SCROLL_INVALID");
                int dy = integer(spec, "dy", 0, -MAX_SCROLL, MAX_SCROLL, "SCREEN_SCROLL_INVALID");
                if (dx == 0 && dy == 0) throw new IllegalArgumentException("SCREEN_SCROLL_INVALID");
                out.put("dx", dx).put("dy", dy);
                if (spec.has("x") || spec.has("y")) point(spec, out, true);
                else if (spec.has("space")) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
                break;
            }
            case "launch": {
                String app = string(spec, "app", "", "SCREEN_APP_INVALID").trim();
                if (!APP.matcher(app).matches()) throw new IllegalArgumentException("SCREEN_APP_INVALID");
                out.put("app", app);
                break;
            }
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
        return out;
    }

    /** {@code x}/{@code y}: normalized 0..1 (default) or integer screen coordinates with {@code space:"screen"}. */
    private static void point(JSONObject spec, JSONObject out, boolean required) throws Exception {
        String space = string(spec, "space", "normalized", "SCREEN_POINT_INVALID");
        if (!space.equals("normalized") && !space.equals("screen")) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
        if (!spec.has("x") || !spec.has("y")) {
            if (required) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
            return;
        }
        Object x = spec.opt("x"), y = spec.opt("y");
        if (space.equals("normalized")) {
            out.put("x", fraction(x)).put("y", fraction(y));
        } else {
            out.put("x", pixel(x)).put("y", pixel(y)).put("space", "screen");
        }
    }

    private static double fraction(Object value) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
        double v = ((Number) value).doubleValue();
        if (Double.isNaN(v) || v < 0 || v > 1) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
        // Four decimals is finer than any real screen and keeps the request canonical.
        return Math.round(v * 10_000) / 10_000.0;
    }

    private static int pixel(Object value) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
        long v = ((Number) value).longValue();
        if (v < 0 || v > MAX_COORDINATE) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
        return (int) v;
    }

    private static JSONObject lease(JSONObject spec) throws Exception {
        if (!spec.has("threadId") && !spec.has("screenKey") && !spec.has("generation")) return null;
        String thread = string(spec, "threadId", "", "SCREEN_LEASE_INVALID"), key = string(spec, "screenKey", "", "SCREEN_LEASE_INVALID"),
                generation = string(spec, "generation", "", "SCREEN_LEASE_INVALID");
        if (!UUID.matcher(thread).matches() || !SCREEN_KEY.matcher(key).matches() || !UUID.matcher(generation).matches())
            throw new IllegalArgumentException("SCREEN_LEASE_INVALID");
        return new JSONObject().put("threadId", thread).put("screenKey", key).put("generation", generation);
    }

    // ---------------------------------------------------------------- answers

    /** A driver's answer in the hub's shape; a machine's answer is re-validated as untrusted content. */
    JSONObject finish(String operation, String target, JSONObject answer, boolean untrusted) throws Exception {
        JSONObject out = new JSONObject().put("target", target).put("operation", operation);
        if (untrusted) out.put("untrusted", true);
        switch (operation) {
            case "screenshot": return image(answer, out, untrusted);
            case "snapshot": return snapshot(answer, out);
            default: {
                if (answer.has("ok") && !answer.optBoolean("ok")) throw new IllegalStateException("SCREEN_ACTION_FAILED");
                out.put("ok", true);
                for (String field : new String[]{"x", "y", "screenX", "screenY"})
                    if (answer.opt(field) instanceof Number) out.put(field, answer.get(field));
                String app = clip(answer.optString("app"), 120);
                if (!app.isEmpty()) out.put("app", app);
                if (answer.opt("typed") instanceof Number) out.put("typed", answer.getInt("typed"));
                return out;
            }
        }
    }

    static JSONObject image(JSONObject answer, JSONObject out, boolean untrusted) throws Exception {
        String mime = answer.optString("mime");
        String data = answer.optString("data");
        if (!mime.equals("image/jpeg") && !mime.equals("image/png")) throw new IllegalStateException("SCREEN_IMAGE_INVALID");
        if (data.isEmpty() || data.length() > MAX_IMAGE_CHARS || data.length() % 4 != 0 || !BASE64.matcher(data).matches())
            throw new IllegalStateException("SCREEN_IMAGE_INVALID");
        byte[] head = Base64.getDecoder().decode(data.substring(0, Math.min(data.length(), 16)));
        boolean jpeg = head.length >= 3 && (head[0] & 0xff) == 0xff && (head[1] & 0xff) == 0xd8 && (head[2] & 0xff) == 0xff;
        boolean png = head.length >= 8 && (head[0] & 0xff) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G';
        if (mime.equals("image/jpeg") ? !jpeg : !png) throw new IllegalStateException("SCREEN_IMAGE_INVALID");
        int width = dimension(answer.opt("width")), height = dimension(answer.opt("height"));
        out.put("mime", mime).put("width", width).put("height", height).put("data", data)
                .put("bytes", data.length() / 4 * 3 - (data.endsWith("==") ? 2 : data.endsWith("=") ? 1 : 0));
        JSONObject space = answer.optJSONObject("coordinateSpace");
        if (space != null) out.put("coordinateSpace", new JSONObject().put("width", dimension(space.opt("width"))).put("height", dimension(space.opt("height"))));
        else out.put("coordinateSpace", new JSONObject().put("width", width).put("height", height));
        if (answer.opt("capturedAt") instanceof Number) out.put("capturedAt", SessionDirectory.millis(answer.get("capturedAt")));
        return out;
    }

    static JSONObject snapshot(JSONObject answer, JSONObject out) throws Exception {
        JSONArray raw = answer.optJSONArray("elements"), elements = new JSONArray();
        for (int i = 0; raw != null && i < raw.length() && elements.length() < MAX_ELEMENTS; i++) {
            JSONObject one = raw.optJSONObject(i);
            if (one == null) continue;
            JSONObject element = new JSONObject().put("role", clip(one.optString("role"), 64));
            for (String field : new String[]{"title", "value", "description"}) {
                String text = clip(one.optString(field), 200);
                if (!text.isEmpty()) element.put(field, text);
            }
            boolean placed = true;
            for (String field : new String[]{"x", "y", "w", "h"}) {
                Object value = one.opt(field);
                if (!(value instanceof Number) || Double.isNaN(((Number) value).doubleValue())) { placed = false; break; }
                double v = ((Number) value).doubleValue();
                if (v < -MAX_COORDINATE || v > MAX_COORDINATE) { placed = false; break; }
                element.put(field, Math.round(v * 10_000) / 10_000.0);
            }
            if (!placed) for (String field : new String[]{"x", "y", "w", "h"}) element.remove(field);
            if (one.opt("depth") instanceof Number) element.put("depth", Math.max(0, Math.min(32, one.getInt("depth"))));
            elements.put(element);
        }
        for (String field : new String[]{"app", "window", "status", "taskTitle", "controlOwner"}) {
            String text = clip(answer.optString(field), 200);
            if (!text.isEmpty()) out.put(field, text);
        }
        if (answer.opt("width") instanceof Number && answer.opt("height") instanceof Number)
            out.put("coordinateSpace", new JSONObject().put("width", dimension(answer.get("width"))).put("height", dimension(answer.get("height"))));
        out.put("elements", elements);
        if (raw != null && raw.length() > elements.length() || answer.optBoolean("truncated")) out.put("truncated", true);
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private JSONObject enabledNode(String id, String task) throws Exception {
        if (remote == null) throw new IllegalStateException("SCREEN_NO_NODE");
        JSONObject node = remote.configuredNode(id);
        if (!tasks(node).contains(task)) throw new SecurityException("SCREEN_NODE_NOT_ENABLED");
        return node;
    }

    private static Set<String> tasks(JSONObject node) {
        java.util.Set<String> out = new java.util.HashSet<>();
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) out.add(tasks.optString(i));
        return out;
    }

    /** The operations both sides allow: the driver's or machine's own list, narrowed to the phone's node tasks. */
    private static JSONArray capabilities(JSONArray reported, Set<String> phoneTasks) {
        JSONArray out = new JSONArray();
        java.util.Set<String> given = new java.util.HashSet<>();
        for (int i = 0; reported != null && i < reported.length(); i++) given.add(reported.optString(i));
        for (String operation : OPERATIONS) {
            if (reported != null && !given.contains(operation)) continue;
            if (phoneTasks != null && !phoneTasks.contains(TASK_PREFIX + operation)) continue;
            out.put(operation);
        }
        return out;
    }

    private static void copySize(JSONObject from, JSONObject to) throws Exception {
        if (from.opt("width") instanceof Number && from.opt("height") instanceof Number) {
            int width = from.optInt("width"), height = from.optInt("height");
            if (width >= 1 && width <= 16384 && height >= 1 && height <= 16384) {
                to.put("width", width).put("height", height).put("coordinateSpace", new JSONObject().put("width", width).put("height", height));
            }
        }
        if (from.opt("scale") instanceof Number) {
            double scale = from.optDouble("scale");
            if (scale > 0 && scale <= 8) to.put("scale", scale);
        }
    }

    private static int dimension(Object value) {
        if (!(value instanceof Number)) throw new IllegalStateException("SCREEN_IMAGE_INVALID");
        double v = ((Number) value).doubleValue();
        if (v != Math.rint(v) || v < 1 || v > 16384) throw new IllegalStateException("SCREEN_IMAGE_INVALID");
        return (int) v;
    }

    static String clip(String value, int max) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length() && out.length() < max; i++) {
            char c = value.charAt(i);
            out.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        String text = out.toString().strip();
        if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) text = text.substring(0, text.length() - 1);
        return text;
    }

    private static String string(JSONObject spec, String key, String fallback, String code) {
        if (!spec.has(key)) return fallback;
        Object value = spec.opt(key);
        if (!(value instanceof String)) throw new IllegalArgumentException(code);
        return (String) value;
    }

    private static int integer(JSONObject spec, String key, int fallback, int min, int max, String code) {
        if (!spec.has(key)) return fallback;
        Object value = spec.opt(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < min || ((Number) value).longValue() > max)
            throw new IllegalArgumentException(code);
        return ((Number) value).intValue();
    }

    static String code(Exception failure) {
        String message = failure.getMessage();
        return message != null && message.matches("[A-Z][A-Z0-9_:]{2,96}") ? message : "REMOTE_NODE_UNREACHABLE";
    }
}
