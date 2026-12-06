package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro ink boards ({@code inkboard/*}): step-by-step explainer boards the Agent draws for the owner and the
 * HaiPro InkBoard app ({@code org.haipro.inkboard}) plays back. One board is a title, a summary and up to
 * {@link #MAX_BEATS} beats; each beat has narration ({@code say}), the props it draws ({@code draw}), the
 * motions it plays on props already on the board ({@code motions}) and an optional checkpoint ({@code gate}).
 * The vocabulary is the phone-side subset of Renma's InkBoard Source DSL ({@link #TYPES}): no server compiler,
 * so props carry their own board coordinates ({@code at}) or sit on a container ({@code on}/{@code area}/{@code pos}),
 * and the app draws them in hand-drawn ink.
 *
 * <p>Every write is linted first ({@link #check}): unknown types or fields, missing or duplicate ids, a
 * reference to a prop that is not on the board yet, bad colors, numbers out of range. {@code inkboard/check}
 * returns every problem with its path, {@code inkboard/save} refuses with the first problem's code and writes
 * nothing, so neither the Agent nor the app ever sees a board that silently lost a prop. Same commit discipline
 * as {@link WorkItemStore}: change a copy, persist it, then publish it.
 */
final class InkboardStore {
    static final int VERSION = 1;
    static final String SCHEMA = "haipro.inkboard/1";
    static final int MAX_BOARDS = 60, MAX_BEATS = 24, MAX_DRAW = 32, MAX_MOTIONS = 24, MAX_ELEMENTS = 240, MAX_CHOICES = 6;
    static final int MAX_TITLE = 80, MAX_SUMMARY = 400, MAX_SAY = 400, MAX_LABEL = 60, MAX_TEXT = 160;
    /** The open-access provider accepts at most 48 000 characters per request; a stored board stays below that too. */
    static final int MAX_BOARD_BYTES = 48_000;
    static final double MAX_COORD = 10_000;
    static final String ID = "[A-Za-z0-9][A-Za-z0-9_.-]{0,47}", BOARD_ID = "[a-z0-9][a-z0-9_.-]{0,63}";

    static final Set<String> TYPES = Set.of("box", "note", "text", "badge", "callout", "circle_mark", "arrow",
            "device", "window", "packet", "token_key", "app_icon", "tap_ring", "person", "table");
    static final Set<String> CONTAINERS = Set.of("device", "window", "table");
    static final Set<String> COLORS = Set.of("ink", "accent", "muted"), FILLS = Set.of("none", "paper", "wash");
    static final Set<String> AREAS = Set.of("screen", "dock", "body", "button");
    static final Set<String> MOTIONS = Set.of("move", "fade", "pulse", "flip", "scale", "rotate");
    static final Set<String> EASINGS = Set.of("linear", "inQuad", "outQuad", "inOutQuad", "outCubic", "inOutCubic", "outBack");
    static final Set<String> GATE_ACTIONS = Set.of("continue", "focus", "ask");
    static final Set<String> COMMON = Set.of("id", "type", "at", "w", "h", "label", "color", "on", "area", "pos", "overlay");
    static final Map<String, Set<String>> FIELDS = new HashMap<>();
    static {
        FIELDS.put("box", Set.of("text", "shape", "size", "fill"));
        FIELDS.put("note", Set.of("text", "size"));
        FIELDS.put("text", Set.of("text", "size", "align"));
        FIELDS.put("badge", Set.of("text"));
        FIELDS.put("callout", Set.of("text", "size", "target"));
        FIELDS.put("circle_mark", Set.of("target", "pad"));
        FIELDS.put("arrow", Set.of("from", "to", "dashed", "bend"));
        FIELDS.put("device", Set.of("kind", "grid", "dock", "units", "lit"));
        FIELDS.put("window", Set.of("style", "title", "lines", "button", "rows"));
        FIELDS.put("packet", Set.of("style", "text"));
        FIELDS.put("token_key", Set.of("style", "scope", "back", "faceUp"));
        FIELDS.put("app_icon", Set.of("glyph", "badge", "size", "fill"));
        FIELDS.put("tap_ring", Set.of("r"));
        FIELDS.put("person", Set.of("pose"));
        FIELDS.put("table", Set.of("shape"));
    }
    static final Set<String> BOARD_FIELDS = Set.of("id", "title", "summary", "metaphor", "canvas", "beats");
    static final Set<String> BEAT_FIELDS = Set.of("id", "label", "say", "draw", "motions", "gate");
    static final Set<String> MOTION_FIELDS = Set.of("id", "type", "target", "with", "delayMs", "durMs", "easing", "dx", "dy", "to", "offset", "amp", "deg");
    static final Set<String> GATE_FIELDS = Set.of("id", "prompt", "choices");
    static final Set<String> CHOICE_FIELDS = Set.of("id", "label", "targets", "hint", "action", "prompt");

    interface Change<T> { T apply(JSONObject next) throws Exception; }

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;

    InkboardStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded == null) state = new JSONObject().put("version", VERSION).put("boards", new JSONObject());
        else {
            if (loaded.optInt("version") != VERSION) throw new IllegalStateException("INKBOARD_STORE_UNSUPPORTED_VERSION");
            loaded.getJSONObject("boards");
            state = loaded;
        }
    }

    // ------------------------------------------------------------------ RPC surface

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "inkboard/list": return list(spec);
            case "inkboard/get": return get(spec);
            case "inkboard/check": return check(spec);
            case "inkboard/save": return save(spec);
            case "inkboard/archive": return archive(spec, true);
            case "inkboard/unarchive": return archive(spec, false);
            case "inkboard/delete": return delete(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    /**
     * Boards newest first (by {@code updatedAt}), without beats: {@code id, title, summary, metaphor, beatCount,
     * elementCount, gateCount, outline[] (beat labels), createdAt, updatedAt, archived}. Options: {@code query}
     * (every term must appear in the title, summary, metaphor or a beat's label or narration),
     * {@code includeArchived}, {@code limit} (1–200, default 100).
     */
    synchronized JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("query", "includeArchived", "limit"));
        String query = spec.has("query") ? text(spec.opt("query"), 120, false, "INKBOARD_QUERY_INVALID").toLowerCase(Locale.ROOT) : "";
        Object archivedFlag = spec.opt("includeArchived");
        if (archivedFlag != null && !(archivedFlag instanceof Boolean)) throw new IllegalArgumentException("INKBOARD_FIELD_INVALID");
        boolean includeArchived = Boolean.TRUE.equals(archivedFlag);
        int limit = 100;
        if (spec.has("limit")) {
            Object raw = spec.opt("limit");
            if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > 200)
                throw new IllegalArgumentException("INKBOARD_LIMIT_INVALID");
            limit = n.intValue();
        }
        String[] terms = query.isBlank() ? new String[0] : query.trim().split("\\s+");
        List<JSONObject> rows = new ArrayList<>();
        JSONObject boards = state.getJSONObject("boards");
        for (Iterator<String> it = boards.keys(); it.hasNext(); ) {
            JSONObject board = boards.getJSONObject(it.next());
            if (!includeArchived && board.optLong("archivedAt") > 0) continue;
            if (terms.length > 0 && !matches(board, terms)) continue;
            rows.add(board);
        }
        rows.sort((a, b) -> {
            int byTime = Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt"));
            return byTime != 0 ? byTime : a.optString("id").compareTo(b.optString("id"));
        });
        JSONArray out = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) out.put(summary(rows.get(i)));
        return new JSONObject().put("boards", out).put("total", rows.size()).put("truncated", rows.size() > limit)
                .put("schema", SCHEMA);
    }

    synchronized JSONObject get(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        JSONObject board = find(spec.opt("id"));
        return new JSONObject().put("board", new JSONObject(board.toString()));
    }

    /** Lints a board without writing it: {@code {valid, errors: [{path, id?, code, message}], beatCount, elementCount}}. */
    JSONObject check(JSONObject spec) throws Exception {
        JSONObject board = new JSONObject(spec.toString());
        board.remove("expectedUpdatedAt");
        Lint lint = new Lint();
        lint.board(board, true);
        return new JSONObject().put("valid", lint.errors.length() == 0).put("errors", lint.errors)
                .put("beatCount", lint.beats).put("elementCount", lint.elements).put("schema", SCHEMA);
    }

    /**
     * Creates a board (no {@code id}, or a new one) or replaces an existing one whole. {@code expectedUpdatedAt}
     * guards a replace against a lost update ({@code INKBOARD_STALE}). A replace keeps {@code createdAt} and
     * brings an archived board back. Returns {@code {board, created}}.
     */
    JSONObject save(JSONObject spec) throws Exception {
        JSONObject board = new JSONObject(spec.toString());
        Object expected = board.remove("expectedUpdatedAt");
        if (expected != null && !(expected instanceof Number)) throw new IllegalArgumentException("INKBOARD_FIELD_INVALID");
        Lint lint = new Lint();
        lint.board(board, true);
        if (lint.errors.length() > 0) throw new IllegalArgumentException(lint.errors.getJSONObject(0).getString("code"));
        return mutate(next -> {
            JSONObject boards = next.getJSONObject("boards");
            String id = board.optString("id");
            boolean created = id.isEmpty() || !boards.has(id);
            if (id.isEmpty()) {
                do id = UUID.randomUUID().toString().substring(0, 8) + "-" + Long.toString(clock.getAsLong(), 36);
                while (boards.has(id));
            }
            long now = clock.getAsLong();
            JSONObject previous = boards.optJSONObject(id);
            if (expected != null) {
                if (previous == null || previous.optLong("updatedAt") != ((Number) expected).longValue())
                    throw new IllegalStateException("INKBOARD_STALE");
            }
            if (created) {
                if (boards.length() >= MAX_BOARDS) throw new IllegalStateException("INKBOARD_CAPACITY");
            }
            JSONObject stored = new JSONObject().put("schema", SCHEMA).put("id", id)
                    .put("title", board.getString("title").strip())
                    .put("summary", board.optString("summary").strip())
                    .put("metaphor", board.optString("metaphor").strip())
                    .put("canvas", board.has("canvas") ? board.getJSONObject("canvas") : new JSONObject().put("width", 1200).put("height", 680))
                    .put("beats", board.getJSONArray("beats"))
                    .put("createdAt", previous == null ? now : previous.optLong("createdAt", now))
                    .put("updatedAt", previous != null && previous.optLong("updatedAt") >= now ? previous.optLong("updatedAt") + 1 : now);
            if (stored.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BOARD_BYTES) throw new IllegalArgumentException("INKBOARD_TOO_LARGE");
            boards.put(id, stored);
            return new JSONObject().put("board", new JSONObject(stored.toString())).put("created", created);
        });
    }

    JSONObject archive(JSONObject spec, boolean archive) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        return mutate(next -> {
            JSONObject board = find(next, spec.opt("id"));
            boolean already = archive == board.optLong("archivedAt") > 0;
            if (!already) {
                if (archive) board.put("archivedAt", clock.getAsLong()); else board.remove("archivedAt");
            }
            return new JSONObject().put("board", summary(board)).put(archive ? "alreadyArchived" : "alreadyActive", already);
        });
    }

    JSONObject delete(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        return mutate(next -> {
            JSONObject board = find(next, spec.opt("id"));
            next.getJSONObject("boards").remove(board.getString("id"));
            return new JSONObject().put("deleted", true).put("id", board.getString("id"));
        });
    }

    synchronized int count() { return state.optJSONObject("boards").length(); }

    // ------------------------------------------------------------------ helpers

    private synchronized <T> T mutate(Change<T> change) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = change.apply(next);
        persistence.save(next);
        state = next;
        return result;
    }

    private JSONObject find(Object raw) throws Exception { return find(state, raw); }

    private static JSONObject find(JSONObject from, Object raw) throws Exception {
        if (!(raw instanceof String id) || !id.matches(BOARD_ID)) throw new IllegalArgumentException("INKBOARD_ID_INVALID");
        JSONObject board = from.getJSONObject("boards").optJSONObject(id);
        if (board == null) throw new IllegalArgumentException("INKBOARD_NOT_FOUND");
        return board;
    }

    static JSONObject summary(JSONObject board) throws Exception {
        JSONArray beats = board.getJSONArray("beats"), outline = new JSONArray();
        int elements = 0, gates = 0;
        for (int i = 0; i < beats.length(); i++) {
            JSONObject beat = beats.getJSONObject(i);
            JSONArray draw = beat.optJSONArray("draw");
            elements += draw == null ? 0 : draw.length();
            if (beat.optJSONObject("gate") != null) gates++;
            String label = beat.optString("label");
            outline.put(label.isEmpty() ? clip(beat.optString("say"), 24) : label);
        }
        return new JSONObject().put("id", board.getString("id")).put("title", board.getString("title"))
                .put("summary", board.optString("summary")).put("metaphor", board.optString("metaphor"))
                .put("beatCount", beats.length()).put("elementCount", elements).put("gateCount", gates).put("outline", outline)
                .put("createdAt", board.optLong("createdAt")).put("updatedAt", board.optLong("updatedAt"))
                .put("archived", board.optLong("archivedAt") > 0).put("archivedAt", board.optLong("archivedAt"));
    }

    private static boolean matches(JSONObject board, String[] terms) {
        StringBuilder hay = new StringBuilder();
        hay.append(board.optString("title")).append('\n').append(board.optString("summary")).append('\n').append(board.optString("metaphor"));
        JSONArray beats = board.optJSONArray("beats");
        if (beats != null) for (int i = 0; i < beats.length(); i++) {
            JSONObject beat = beats.optJSONObject(i);
            if (beat != null) hay.append('\n').append(beat.optString("label")).append('\n').append(beat.optString("say"));
        }
        String text = hay.toString().toLowerCase(Locale.ROOT);
        for (String term : terms) if (!text.contains(term)) return false;
        return true;
    }

    private static String clip(String text, int max) {
        String flat = text == null ? "" : text.strip();
        return flat.codePointCount(0, flat.length()) <= max ? flat : flat.substring(0, flat.offsetByCodePoints(0, max - 1)) + "…";
    }

    static String text(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String clean = ProactiveEventBus.line(value, Integer.MAX_VALUE);
        if (clean.codePointCount(0, clean.length()) > max) throw new IllegalArgumentException("INKBOARD_TEXT_TOO_LONG");
        if (required && clean.isBlank()) throw new IllegalArgumentException(code);
        return clean;
    }

    /**
     * The linter shared by check and save. Errors carry the JSON path ({@code beats[2].draw[0]}), the prop id
     * when there is one, a machine code and a one-line English explanation. Ids are board-wide; a reference
     * (arrow ends, circle_mark and callout targets, containers, motion targets, gate targets) must name a prop
     * drawn in the same beat or an earlier one.
     */
    static final class Lint {
        final JSONArray errors = new JSONArray();
        int beats, elements;
        private final Map<String, String> declared = new HashMap<>(); // id -> type
        private static final int MAX_ERRORS = 50;

        void fail(String path, String id, String code, String message) {
            if (errors.length() >= MAX_ERRORS) return;
            try {
                JSONObject row = new JSONObject().put("path", path).put("code", code).put("message", message);
                if (id != null && !id.isEmpty()) row.put("id", id);
                errors.put(row);
            } catch (Exception impossible) { throw new IllegalStateException(impossible); } // Android's JSONException is checked
        }

        void board(JSONObject board, boolean requireTitle) {
            unknown(board, BOARD_FIELDS, "", null);
            if (board.has("id") && !(board.opt("id") instanceof String s && s.matches(BOARD_ID)))
                fail("id", null, "INKBOARD_ID_INVALID", "Board id must match " + BOARD_ID + ".");
            textField(board, "title", MAX_TITLE, requireTitle, "title", null, "INKBOARD_TITLE_REQUIRED");
            textField(board, "summary", MAX_SUMMARY, false, "summary", null, "INKBOARD_FIELD_INVALID");
            textField(board, "metaphor", MAX_LABEL * 2, false, "metaphor", null, "INKBOARD_FIELD_INVALID");
            if (board.has("canvas")) {
                JSONObject canvas = board.optJSONObject("canvas");
                if (canvas == null) fail("canvas", null, "INKBOARD_CANVAS_INVALID", "canvas must be {width, height}.");
                else {
                    unknown(canvas, Set.of("width", "height"), "canvas", null);
                    if (!range(canvas.opt("width"), 400, 6000) || !range(canvas.opt("height"), 300, 6000))
                        fail("canvas", null, "INKBOARD_CANVAS_INVALID", "canvas width must be 400–6000 and height 300–6000.");
                }
            }
            JSONArray list = board.optJSONArray("beats");
            if (list == null || list.length() == 0 || list.length() > MAX_BEATS) {
                fail("beats", null, "INKBOARD_BEATS_INVALID", "beats must be a list of 1–" + MAX_BEATS + " beats.");
                return;
            }
            beats = list.length();
            Set<String> beatIds = new HashSet<>();
            for (int b = 0; b < list.length(); b++) {
                String path = "beats[" + b + "]";
                JSONObject beat = list.optJSONObject(b);
                if (beat == null) { fail(path, null, "INKBOARD_BEAT_INVALID", "A beat must be an object."); continue; }
                unknown(beat, BEAT_FIELDS, path, null);
                Object id = beat.opt("id");
                if (!(id instanceof String s && s.matches(ID))) fail(path + ".id", null, "INKBOARD_BEAT_INVALID", "Beat id is required and must match " + ID + ".");
                else if (!beatIds.add(s)) fail(path + ".id", s, "INKBOARD_BEAT_INVALID", "Beat id is used twice.");
                textField(beat, "label", 24, false, path + ".label", null, "INKBOARD_BEAT_INVALID");
                textField(beat, "say", MAX_SAY, false, path + ".say", null, "INKBOARD_BEAT_INVALID");
                JSONArray draw = beat.has("draw") ? beat.optJSONArray("draw") : new JSONArray();
                if (draw == null || draw.length() > MAX_DRAW) fail(path + ".draw", null, "INKBOARD_BEAT_INVALID", "draw must be a list of at most " + MAX_DRAW + " props.");
                JSONArray motions = beat.has("motions") ? beat.optJSONArray("motions") : new JSONArray();
                if (motions == null || motions.length() > MAX_MOTIONS) fail(path + ".motions", null, "INKBOARD_BEAT_INVALID", "motions must be a list of at most " + MAX_MOTIONS + ".");
                if ((draw == null || draw.length() == 0) && (motions == null || motions.length() == 0) && beat.optString("say").isBlank())
                    fail(path, null, "INKBOARD_BEAT_INVALID", "A beat needs narration, props to draw or motions to play.");
                // Containers and targets may point at props declared earlier in the same beat, so declare in order.
                if (draw != null) for (int e = 0; e < draw.length(); e++) element(draw.opt(e), path + ".draw[" + e + "]");
                if (motions != null) {
                    Set<String> motionIds = new HashSet<>();
                    for (int m = 0; m < motions.length(); m++) motion(motions.opt(m), path + ".motions[" + m + "]", motionIds);
                }
                if (beat.has("gate") && beat.opt("gate") != JSONObject.NULL) gate(beat.opt("gate"), path + ".gate");
            }
            if (elements > MAX_ELEMENTS) fail("beats", null, "INKBOARD_TOO_LARGE", "A board holds at most " + MAX_ELEMENTS + " props.");
            if (board.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BOARD_BYTES)
                fail("", null, "INKBOARD_TOO_LARGE", "A board is at most " + MAX_BOARD_BYTES + " bytes of JSON.");
        }

        void element(Object raw, String path) {
            elements++;
            if (!(raw instanceof JSONObject el)) { fail(path, null, "INKBOARD_ELEMENT_INVALID", "A prop must be an object."); return; }
            Object rawId = el.opt("id");
            String id = rawId instanceof String s ? s : "";
            if (!id.matches(ID)) { fail(path + ".id", null, "INKBOARD_ELEMENT_INVALID", "Every prop needs an id matching " + ID + "."); id = ""; }
            String type = el.optString("type");
            if (!TYPES.contains(type)) {
                fail(path + ".type", id, "INKBOARD_ELEMENT_TYPE_UNKNOWN", "Unknown prop type \"" + type + "\"; use one of " + String.join(", ", new java.util.TreeSet<>(TYPES)) + ".");
                return;
            }
            Set<String> allowed = new HashSet<>(COMMON);
            allowed.addAll(FIELDS.get(type));
            unknown(el, allowed, path, id);
            if (!id.isEmpty()) {
                if (declared.containsKey(id)) fail(path + ".id", id, "INKBOARD_ELEMENT_ID_DUPLICATE", "Prop id \"" + id + "\" is already on the board; ids are board-wide.");
            }
            textField(el, "label", MAX_LABEL, false, path + ".label", id, "INKBOARD_ELEMENT_INVALID");
            if (el.has("color") && !COLORS.contains(el.optString("color"))) fail(path + ".color", id, "INKBOARD_ELEMENT_INVALID", "color is ink, accent or muted.");
            if (el.has("fill") && !FILLS.contains(el.optString("fill"))) fail(path + ".fill", id, "INKBOARD_ELEMENT_INVALID", "fill is none, paper or wash.");
            if (el.has("overlay") && !(el.opt("overlay") instanceof Boolean)) fail(path + ".overlay", id, "INKBOARD_ELEMENT_INVALID", "overlay is true or false.");
            if (el.has("w") && !range(el.opt("w"), 8, 4000)) fail(path + ".w", id, "INKBOARD_ELEMENT_INVALID", "w is 8–4000.");
            if (el.has("h") && !range(el.opt("h"), 8, 4000)) fail(path + ".h", id, "INKBOARD_ELEMENT_INVALID", "h is 8–4000.");
            boolean placed = false;
            if (el.has("at")) {
                if (!point(el.opt("at"), -MAX_COORD, MAX_COORD)) fail(path + ".at", id, "INKBOARD_ELEMENT_INVALID", "at is [x, y] in board units.");
                placed = true;
            }
            if (el.has("on")) {
                String container = el.optString("on");
                String kind = declared.get(container);
                if (kind == null) fail(path + ".on", id, "INKBOARD_REF_UNKNOWN", "on names \"" + container + "\", which is not on the board yet.");
                else if (!CONTAINERS.contains(kind)) fail(path + ".on", id, "INKBOARD_ELEMENT_INVALID", "on must name a device, window or table, not a " + kind + ".");
                if (el.has("area") && !AREAS.contains(el.optString("area"))) fail(path + ".area", id, "INKBOARD_ELEMENT_INVALID", "area is screen, dock, body or button.");
                if (el.has("pos") && !point(el.opt("pos"), 0, 1)) fail(path + ".pos", id, "INKBOARD_ELEMENT_INVALID", "pos is [0–1, 0–1] inside the area.");
                placed = true;
            } else if (el.has("area") || el.has("pos")) fail(path, id, "INKBOARD_ELEMENT_INVALID", "area and pos need on.");
            switch (type) {
                case "arrow": {
                    end(el, "from", path, id);
                    end(el, "to", path, id);
                    if (el.has("dashed") && !(el.opt("dashed") instanceof Boolean)) fail(path + ".dashed", id, "INKBOARD_ELEMENT_INVALID", "dashed is true or false.");
                    if (el.has("bend") && !range(el.opt("bend"), -1, 1)) fail(path + ".bend", id, "INKBOARD_ELEMENT_INVALID", "bend is -1–1.");
                    placed = true;
                    break;
                }
                case "circle_mark": {
                    targets(el.opt("target"), path + ".target", id, true);
                    if (el.has("pad") && !range(el.opt("pad"), 0, 60)) fail(path + ".pad", id, "INKBOARD_ELEMENT_INVALID", "pad is 0–60.");
                    placed = true;
                    break;
                }
                case "callout": {
                    textField(el, "text", MAX_TEXT, true, path + ".text", id, "INKBOARD_ELEMENT_INVALID");
                    if (el.has("target")) ref(el.optString("target"), path + ".target", id);
                    if (el.has("size") && !range(el.opt("size"), 10, 40)) fail(path + ".size", id, "INKBOARD_ELEMENT_INVALID", "size is 10–40.");
                    break;
                }
                case "text": {
                    textField(el, "text", MAX_TEXT, true, path + ".text", id, "INKBOARD_ELEMENT_INVALID");
                    if (el.has("size") && !range(el.opt("size"), 10, 72)) fail(path + ".size", id, "INKBOARD_ELEMENT_INVALID", "size is 10–72.");
                    oneOf(el, "align", Set.of("left", "center"), path, id);
                    break;
                }
                case "box": case "note": {
                    textField(el, "text", MAX_TEXT, false, path + ".text", id, "INKBOARD_ELEMENT_INVALID");
                    if (el.has("size") && !range(el.opt("size"), 10, 40)) fail(path + ".size", id, "INKBOARD_ELEMENT_INVALID", "size is 10–40.");
                    oneOf(el, "shape", Set.of("rect", "round", "ellipse"), path, id);
                    break;
                }
                case "badge": textField(el, "text", 24, false, path + ".text", id, "INKBOARD_ELEMENT_INVALID"); break;
                case "device": {
                    oneOf(el, "kind", Set.of("iphone", "mac", "watch", "server"), path, id);
                    bool(el, "grid", path, id);
                    if (el.has("dock") && !(el.opt("dock") instanceof Boolean) && !range(el.opt("dock"), 0, 9)) fail(path + ".dock", id, "INKBOARD_ELEMENT_INVALID", "dock is true/false or 0–9 slots.");
                    if (el.has("units") && !range(el.opt("units"), 1, 6)) fail(path + ".units", id, "INKBOARD_ELEMENT_INVALID", "units is 1–6.");
                    oneOf(el, "lit", Set.of("first", "all"), path, id);
                    break;
                }
                case "window": {
                    oneOf(el, "style", Set.of("mac", "card"), path, id);
                    textField(el, "title", 24, false, path + ".title", id, "INKBOARD_ELEMENT_INVALID");
                    textField(el, "button", 12, false, path + ".button", id, "INKBOARD_ELEMENT_INVALID");
                    if (el.has("rows") && !range(el.opt("rows"), 0, 6)) fail(path + ".rows", id, "INKBOARD_ELEMENT_INVALID", "rows is 0–6.");
                    if (el.has("lines")) {
                        JSONArray lines = el.optJSONArray("lines");
                        boolean good = lines != null && lines.length() <= 5;
                        if (good) for (int i = 0; i < lines.length(); i++)
                            if (!(lines.opt(i) instanceof String s) || s.codePointCount(0, s.length()) > 40) good = false;
                        if (!good) fail(path + ".lines", id, "INKBOARD_ELEMENT_INVALID", "lines is a list of at most 5 strings of ≤ 40 characters.");
                    }
                    break;
                }
                case "packet": {
                    oneOf(el, "style", Set.of("pill", "envelope"), path, id);
                    textField(el, "text", 24, false, path + ".text", id, "INKBOARD_ELEMENT_INVALID");
                    break;
                }
                case "token_key": {
                    oneOf(el, "style", Set.of("card", "key"), path, id);
                    textField(el, "scope", 16, false, path + ".scope", id, "INKBOARD_ELEMENT_INVALID");
                    textField(el, "back", 12, false, path + ".back", id, "INKBOARD_ELEMENT_INVALID");
                    bool(el, "faceUp", path, id);
                    break;
                }
                case "app_icon": {
                    textField(el, "glyph", 3, false, path + ".glyph", id, "INKBOARD_ELEMENT_INVALID");
                    textField(el, "badge", 3, false, path + ".badge", id, "INKBOARD_ELEMENT_INVALID");
                    if (el.has("size") && !range(el.opt("size"), 32, 160)) fail(path + ".size", id, "INKBOARD_ELEMENT_INVALID", "size is 32–160.");
                    break;
                }
                case "tap_ring": if (el.has("r") && !range(el.opt("r"), 10, 90)) fail(path + ".r", id, "INKBOARD_ELEMENT_INVALID", "r is 10–90."); break;
                case "person": oneOf(el, "pose", Set.of("stand", "wave", "think", "point"), path, id); break;
                case "table": oneOf(el, "shape", Set.of("ellipse", "rect"), path, id); break;
                default: break;
            }
            if (!placed) fail(path + ".at", id, "INKBOARD_ELEMENT_INVALID", "A " + type + " needs at: [x, y] or on: <device/window/table id>.");
            if (!id.isEmpty() && !declared.containsKey(id)) declared.put(id, type);
        }

        void motion(Object raw, String path, Set<String> motionIds) {
            if (!(raw instanceof JSONObject m)) { fail(path, null, "INKBOARD_MOTION_INVALID", "A motion must be an object."); return; }
            unknown(m, MOTION_FIELDS, path, null);
            String type = m.optString("type");
            if (!MOTIONS.contains(type)) fail(path + ".type", null, "INKBOARD_MOTION_INVALID", "Motion type is move, fade, pulse, flip, scale or rotate.");
            String target = m.optString("target");
            if (target.isEmpty()) fail(path + ".target", null, "INKBOARD_MOTION_INVALID", "A motion needs a target prop id.");
            else ref(target, path + ".target", null);
            if (m.has("id")) {
                if (!(m.opt("id") instanceof String s && s.matches(ID))) fail(path + ".id", null, "INKBOARD_MOTION_INVALID", "Motion id must match " + ID + ".");
                else if (!motionIds.add(s)) fail(path + ".id", s, "INKBOARD_MOTION_INVALID", "Motion id is used twice in this beat.");
            }
            if (m.has("with") && !motionIds.contains(m.optString("with")))
                fail(path + ".with", null, "INKBOARD_REF_UNKNOWN", "with names a motion that is not earlier in this beat.");
            if (m.has("delayMs") && !range(m.opt("delayMs"), 0, 10_000)) fail(path + ".delayMs", null, "INKBOARD_MOTION_INVALID", "delayMs is 0–10000.");
            if (m.has("durMs") && !range(m.opt("durMs"), 80, 12_000)) fail(path + ".durMs", null, "INKBOARD_MOTION_INVALID", "durMs is 80–12000.");
            if (m.has("easing") && !EASINGS.contains(m.optString("easing"))) fail(path + ".easing", null, "INKBOARD_MOTION_INVALID", "Unknown easing.");
            switch (type) {
                case "move": {
                    boolean byDelta = m.has("dx") || m.has("dy");
                    if (byDelta && (!range((m.has("dx") ? m.opt("dx") : (Object) 0), -MAX_COORD, MAX_COORD) || !range((m.has("dy") ? m.opt("dy") : (Object) 0), -MAX_COORD, MAX_COORD)))
                        fail(path, null, "INKBOARD_MOTION_INVALID", "dx and dy are board units.");
                    if (m.has("to")) {
                        if (byDelta) fail(path, null, "INKBOARD_MOTION_INVALID", "move takes dx/dy or to, not both.");
                        Object to = m.opt("to");
                        if (to instanceof String s) ref(s, path + ".to", null);
                        else if (!point(to, -MAX_COORD, MAX_COORD)) fail(path + ".to", null, "INKBOARD_MOTION_INVALID", "move to is a prop id or [x, y].");
                    } else if (!byDelta) fail(path, null, "INKBOARD_MOTION_INVALID", "move needs dx/dy or to.");
                    if (m.has("offset") && !point(m.opt("offset"), -MAX_COORD, MAX_COORD)) fail(path + ".offset", null, "INKBOARD_MOTION_INVALID", "offset is [dx, dy].");
                    break;
                }
                case "fade": if (!range(m.opt("to"), 0, 1)) fail(path + ".to", null, "INKBOARD_MOTION_INVALID", "fade needs to: 0–1."); break;
                case "scale": if (!range(m.opt("to"), 0.2, 4)) fail(path + ".to", null, "INKBOARD_MOTION_INVALID", "scale needs to: 0.2–4."); break;
                case "rotate": if (!range(m.opt("deg"), -1440, 1440)) fail(path + ".deg", null, "INKBOARD_MOTION_INVALID", "rotate needs deg: -1440–1440."); break;
                case "pulse": if (m.has("amp") && !range(m.opt("amp"), 0.02, 0.6)) fail(path + ".amp", null, "INKBOARD_MOTION_INVALID", "amp is 0.02–0.6."); break;
                default: break;
            }
        }

        void gate(Object raw, String path) {
            if (!(raw instanceof JSONObject g)) { fail(path, null, "INKBOARD_GATE_INVALID", "gate is an object or null."); return; }
            unknown(g, GATE_FIELDS, path, null);
            textField(g, "prompt", 120, true, path + ".prompt", null, "INKBOARD_GATE_INVALID");
            if (g.has("id") && !(g.opt("id") instanceof String s && s.matches(ID))) fail(path + ".id", null, "INKBOARD_GATE_INVALID", "gate id must match " + ID + ".");
            JSONArray choices = g.optJSONArray("choices");
            if (choices == null || choices.length() == 0 || choices.length() > MAX_CHOICES) {
                fail(path + ".choices", null, "INKBOARD_GATE_INVALID", "A gate has 1–" + MAX_CHOICES + " choices.");
                return;
            }
            Set<String> ids = new HashSet<>();
            for (int c = 0; c < choices.length(); c++) {
                String cp = path + ".choices[" + c + "]";
                JSONObject choice = choices.optJSONObject(c);
                if (choice == null) { fail(cp, null, "INKBOARD_GATE_INVALID", "A choice must be an object."); continue; }
                unknown(choice, CHOICE_FIELDS, cp, null);
                if (!(choice.opt("id") instanceof String s && s.matches(ID))) fail(cp + ".id", null, "INKBOARD_GATE_INVALID", "Choice id is required.");
                else if (!ids.add(s)) fail(cp + ".id", s, "INKBOARD_GATE_INVALID", "Choice id is used twice.");
                textField(choice, "label", 40, true, cp + ".label", null, "INKBOARD_GATE_INVALID");
                textField(choice, "hint", 160, false, cp + ".hint", null, "INKBOARD_GATE_INVALID");
                textField(choice, "prompt", 200, false, cp + ".prompt", null, "INKBOARD_GATE_INVALID");
                if (choice.has("targets")) targets(choice.opt("targets"), cp + ".targets", null, false);
                String action = choice.optString("action", "continue");
                if (!GATE_ACTIONS.contains(action)) fail(cp + ".action", null, "INKBOARD_GATE_INVALID", "action is continue, focus or ask.");
                if ("focus".equals(action) && !choice.has("targets")) fail(cp + ".targets", null, "INKBOARD_GATE_INVALID", "A focus choice needs targets.");
            }
        }

        private void end(JSONObject el, String key, String path, String id) {
            Object raw = el.opt(key);
            if (raw instanceof String s) ref(s, path + "." + key, id);
            else if (!point(raw, -MAX_COORD, MAX_COORD)) fail(path + "." + key, id, "INKBOARD_ELEMENT_INVALID", "arrow " + key + " is a prop id or [x, y].");
        }

        private void targets(Object raw, String path, String id, boolean required) {
            if (raw instanceof String s) { ref(s, path, id); return; }
            if (raw instanceof JSONArray list && list.length() > 0 && list.length() <= 12) {
                for (int i = 0; i < list.length(); i++) {
                    if (list.opt(i) instanceof String s) ref(s, path + "[" + i + "]", id);
                    else fail(path + "[" + i + "]", id, "INKBOARD_ELEMENT_INVALID", "Targets are prop ids.");
                }
                return;
            }
            if (required || raw != null) fail(path, id, "INKBOARD_ELEMENT_INVALID", "target is a prop id or a list of 1–12 prop ids.");
        }

        private void ref(String target, String path, String id) {
            if (!declared.containsKey(target))
                fail(path, id, "INKBOARD_REF_UNKNOWN", "\"" + target + "\" is not on the board yet; draw it in this beat (before this) or an earlier one.");
        }

        private void unknown(JSONObject object, Set<String> allowed, String path, String id) {
            for (Iterator<String> it = object.keys(); it.hasNext(); ) {
                String key = it.next();
                if (!allowed.contains(key))
                    fail(path.isEmpty() ? key : path + "." + key, id, "INKBOARD_FIELD_UNKNOWN", "Unknown field \"" + key + "\"; it would be ignored, so it is refused.");
            }
        }

        private void textField(JSONObject object, String key, int max, boolean required, String path, String id, String code) {
            Object raw = object.opt(key);
            if (raw == null || raw == JSONObject.NULL) {
                if (required) fail(path, id, code, key + " is required.");
                return;
            }
            if (!(raw instanceof String s)) { fail(path, id, code, key + " must be text."); return; }
            if (s.codePointCount(0, s.length()) > max) fail(path, id, "INKBOARD_TEXT_TOO_LONG", key + " is at most " + max + " characters.");
            else if (required && s.isBlank()) fail(path, id, code, key + " is required.");
        }

        private void oneOf(JSONObject el, String key, Set<String> values, String path, String id) {
            if (el.has(key) && !values.contains(el.optString(key)))
                fail(path + "." + key, id, "INKBOARD_ELEMENT_INVALID", key + " is one of " + String.join(", ", new java.util.TreeSet<>(values)) + ".");
        }

        private void bool(JSONObject el, String key, String path, String id) {
            if (el.has(key) && !(el.opt(key) instanceof Boolean)) fail(path + "." + key, id, "INKBOARD_ELEMENT_INVALID", key + " is true or false.");
        }

        static boolean range(Object raw, double min, double max) {
            if (!(raw instanceof Number n)) return false;
            double v = n.doubleValue();
            return Double.isFinite(v) && v >= min && v <= max;
        }

        static boolean point(Object raw, double min, double max) {
            return raw instanceof JSONArray a && a.length() == 2 && range(a.opt(0), min, max) && range(a.opt(1), min, max);
        }
    }
}
