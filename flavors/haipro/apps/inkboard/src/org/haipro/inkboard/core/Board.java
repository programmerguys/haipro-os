package org.haipro.inkboard.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One ink board as {@code inkboard/get} returns it ({@code haipro.inkboard/1}, written by the broker's
 * {@code InkboardStore}): the title and summary, the canvas, and the beats with their props, motions and
 * checkpoints. Pure Java over org.json so the host tests parse exactly what the app parses.
 *
 * <p>{@link #parse} is strict about structure (a board without beats, a prop without an id or type is a
 * {@link BoardException} with a readable reason) so a broken board shows an error instead of an empty canvas.
 */
public final class Board {
    public static final String SCHEMA = "haipro.inkboard/1";

    public final String id, title, summary, metaphor;
    public final double width, height;
    public final long createdAt, updatedAt;
    public final boolean archived;
    public final List<Beat> beats;
    /** Every prop by id, in drawing order. */
    public final Map<String, Element> elements;

    public static final class BoardException extends Exception {
        public BoardException(String message) { super(message); }
    }

    public static final class Beat {
        public final int index;
        public final String id, label, say;
        public final List<Element> draw;
        public final List<Motion> motions;
        public final Gate gate;

        Beat(int index, String id, String label, String say, List<Element> draw, List<Motion> motions, Gate gate) {
            this.index = index; this.id = id; this.label = label; this.say = say;
            this.draw = draw; this.motions = motions; this.gate = gate;
        }

        /** The beat's label, or the start of its narration. */
        public String title() {
            if (!label.isEmpty()) return label;
            return clip(say, 14);
        }
    }

    public static final class Element {
        public final String id, type, label, color, on, area;
        /** Board coordinates of the top-left corner, or null when the prop sits on a container or is relational. */
        public final double[] at, pos;
        public final double w, h;
        public final boolean overlay;
        public final int beat, order;
        /** The prop's own fields (text, kind, style, target, from/to …) as written. */
        public final JSONObject props;

        Element(JSONObject raw, int beat, int order) {
            this.props = raw;
            this.id = raw.optString("id");
            this.type = raw.optString("type");
            this.label = raw.optString("label");
            String c = raw.optString("color");
            this.color = c.equals("accent") || c.equals("muted") ? c : "ink";
            this.on = raw.optString("on");
            this.area = raw.optString("area");
            this.at = point(raw.optJSONArray("at"));
            this.pos = point(raw.optJSONArray("pos"));
            this.w = raw.has("w") ? raw.optDouble("w") : Double.NaN;
            this.h = raw.has("h") ? raw.optDouble("h") : Double.NaN;
            this.overlay = raw.optBoolean("overlay");
            this.beat = beat;
            this.order = order;
        }

        public String text() {
            String t = props.optString("text");
            return t.isEmpty() ? label : t;
        }

        public String str(String key) { return props.optString(key); }

        public double num(String key, double fallback) { return props.has(key) ? props.optDouble(key, fallback) : fallback; }

        /** {@code target} / {@code targets} as a list of ids (a single id or a list). */
        public List<String> ids(String key) { return idList(props.opt(key)); }
    }

    public static final class Motion {
        public final String id, type, target, with, easing;
        public final double delayMs, durMs;
        public final JSONObject props;

        Motion(JSONObject raw) {
            props = raw;
            id = raw.optString("id");
            type = raw.optString("type");
            target = raw.optString("target");
            with = raw.optString("with");
            easing = raw.optString("easing", "inOutCubic");
            delayMs = raw.optDouble("delayMs", 0);
            durMs = raw.has("durMs") ? raw.optDouble("durMs") : defaultMs(type) * Timeline.MOTION_PACE;
        }

        static double defaultMs(String type) {
            switch (type) {
                case "move": return 700;
                case "flip": return 600;
                case "rotate": return 800;
                case "scale": case "fade": return 500;
                case "pulse": return 900;
                default: return 600;
            }
        }
    }

    public static final class Gate {
        public final String id, prompt;
        public final List<Choice> choices;
        Gate(String id, String prompt, List<Choice> choices) { this.id = id; this.prompt = prompt; this.choices = choices; }
    }

    public static final class Choice {
        public final String id, label, hint, action, prompt;
        public final List<String> targets;
        Choice(JSONObject raw) {
            id = raw.optString("id");
            label = raw.optString("label");
            hint = raw.optString("hint");
            prompt = raw.optString("prompt");
            List<String> t = idList(raw.opt("targets"));
            targets = t;
            String a = raw.optString("action");
            action = a.isEmpty() ? (t.isEmpty() ? "continue" : "focus") : a;
        }
    }

    private Board(JSONObject raw, List<Beat> beats, Map<String, Element> elements) {
        id = raw.optString("id");
        title = raw.optString("title");
        summary = raw.optString("summary");
        metaphor = raw.optString("metaphor");
        JSONObject canvas = raw.optJSONObject("canvas");
        width = canvas == null ? 1200 : canvas.optDouble("width", 1200);
        height = canvas == null ? 680 : canvas.optDouble("height", 680);
        createdAt = raw.optLong("createdAt");
        updatedAt = raw.optLong("updatedAt");
        archived = raw.optLong("archivedAt") > 0;
        this.beats = Collections.unmodifiableList(beats);
        this.elements = Collections.unmodifiableMap(elements);
    }

    /** Parses {@code result.board} of {@code inkboard/get}. */
    public static Board parse(JSONObject raw) throws BoardException {
        if (raw == null) throw new BoardException("The task service returned no board.");
        String schema = raw.optString("schema", SCHEMA);
        if (!SCHEMA.equals(schema)) throw new BoardException("Unsupported board format " + schema + ".");
        if (raw.optString("title").isBlank()) throw new BoardException("The board has no title.");
        JSONArray list = raw.optJSONArray("beats");
        if (list == null || list.length() == 0) throw new BoardException("The board has no beats.");
        List<Beat> beats = new ArrayList<>();
        Map<String, Element> elements = new LinkedHashMap<>();
        int order = 0;
        for (int b = 0; b < list.length(); b++) {
            JSONObject beat = list.optJSONObject(b);
            if (beat == null) throw new BoardException("Beat " + (b + 1) + " is not an object.");
            List<Element> draw = new ArrayList<>();
            JSONArray rawDraw = beat.optJSONArray("draw");
            if (rawDraw != null) for (int e = 0; e < rawDraw.length(); e++) {
                JSONObject el = rawDraw.optJSONObject(e);
                if (el == null || el.optString("id").isEmpty() || el.optString("type").isEmpty())
                    throw new BoardException("Beat " + (b + 1) + ", prop " + (e + 1) + " has no id or type.");
                Element element = new Element(el, b, order++);
                if (elements.containsKey(element.id)) throw new BoardException("Prop id \"" + element.id + "\" appears twice.");
                elements.put(element.id, element);
                draw.add(element);
            }
            List<Motion> motions = new ArrayList<>();
            JSONArray rawMotions = beat.optJSONArray("motions");
            if (rawMotions != null) for (int m = 0; m < rawMotions.length(); m++) {
                JSONObject mo = rawMotions.optJSONObject(m);
                if (mo != null) motions.add(new Motion(mo));
            }
            Gate gate = null;
            JSONObject g = beat.optJSONObject("gate");
            if (g != null) {
                List<Choice> choices = new ArrayList<>();
                JSONArray rawChoices = g.optJSONArray("choices");
                if (rawChoices != null) for (int c = 0; c < rawChoices.length(); c++) {
                    JSONObject ch = rawChoices.optJSONObject(c);
                    if (ch != null) choices.add(new Choice(ch));
                }
                gate = new Gate(g.optString("id"), g.optString("prompt"), Collections.unmodifiableList(choices));
            }
            beats.add(new Beat(b, beat.optString("id", "b" + (b + 1)), beat.optString("label"), beat.optString("say"),
                    Collections.unmodifiableList(draw), Collections.unmodifiableList(motions), gate));
        }
        return new Board(raw, beats, elements);
    }

    static double[] point(JSONArray raw) {
        if (raw == null || raw.length() != 2) return null;
        double x = raw.optDouble(0), y = raw.optDouble(1);
        return Double.isFinite(x) && Double.isFinite(y) ? new double[]{x, y} : null;
    }

    static List<String> idList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof String s && !s.isEmpty()) out.add(s);
        else if (raw instanceof JSONArray a) for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i);
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    static String clip(String text, int max) {
        String flat = text == null ? "" : text.strip();
        if (flat.codePointCount(0, flat.length()) <= max) return flat;
        return flat.substring(0, flat.offsetByCodePoints(0, max - 1)) + "…";
    }

    /** One catalog row of {@code inkboard/list}. */
    public static final class Summary {
        public final String id, title, summary;
        public final int beatCount, elementCount, gateCount;
        public final long updatedAt, createdAt;
        public final boolean archived;
        public final List<String> outline;

        public Summary(JSONObject raw) {
            id = raw.optString("id");
            title = raw.optString("title");
            summary = raw.optString("summary");
            beatCount = raw.optInt("beatCount");
            elementCount = raw.optInt("elementCount");
            gateCount = raw.optInt("gateCount");
            updatedAt = raw.optLong("updatedAt");
            createdAt = raw.optLong("createdAt");
            archived = raw.optBoolean("archived");
            outline = idList(raw.opt("outline"));
        }

        /** Rows of {@code result.boards}; rows without an id are skipped rather than shown blank. */
        public static List<Summary> list(JSONObject result) {
            List<Summary> out = new ArrayList<>();
            JSONArray rows = result == null ? null : result.optJSONArray("boards");
            if (rows != null) for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && !row.optString("id").isEmpty()) out.add(new Summary(row));
            }
            return out;
        }
    }
}
