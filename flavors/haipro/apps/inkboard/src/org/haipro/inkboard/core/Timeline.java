package org.haipro.inkboard.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The clock of a board, after Renma's compiler and {@code evaluate(IR, tick)}: inside each beat the props are
 * drawn one after another (a short lead, then each prop's pen time, {@link #ITEM_GAP_MS} between them), then
 * the motions play one after another unless one names another with {@code with} (they start together) or adds a
 * {@code delayMs}. {@link #frame} is a pure function of (beat, local ms), so seeking, stepping back and the
 * step-by-step pause all read the same state.
 */
public final class Timeline {
    public static final double LEAD_MS = 240, ITEM_GAP_MS = 180, MOTION_PACE = 1.3, MS_PER_CHAR = 220, MIN_SPEECH_MS = 1800;
    public static final double PEN_SPEED = 880, CHAR_MS = 110;

    /** One prop's state at a moment: draw progress and the motion transform (around its pivot). */
    public static final class State {
        public double p, tx, ty, rotate, scaleX = 1, scaleY = 1, opacity = 1, flip;
        /** True when an odd number of half turns showed the other face (a token key's revoked back). */
        public boolean back;
        public boolean visible() { return p > 0; }
    }

    static final class Window { double start, end; }

    static final class Scheduled {
        final Board.Motion motion;
        final int beat;
        double start, end;
        /** move: the delta resolved when the motion was scheduled. */
        double dx, dy;
        /** fade: the opacity it starts from. */
        double from = 1;
        Scheduled(Board.Motion motion, int beat) { this.motion = motion; this.beat = beat; }
    }

    public final Board board;
    public final Layout layout;
    private final Map<String, Window> draws = new HashMap<>();
    private final List<List<Scheduled>> motions = new ArrayList<>();
    private final double[] drawEnd, end, speech;

    public Timeline(Board board, Layout layout) {
        this.board = board;
        this.layout = layout;
        int n = board.beats.size();
        drawEnd = new double[n];
        end = new double[n];
        speech = new double[n];
        Map<String, double[]> offset = new HashMap<>();
        Map<String, Double> opacity = new HashMap<>();
        for (Board.Beat beat : board.beats) {
            double t = LEAD_MS;
            for (Board.Element el : beat.draw) {
                Window w = new Window();
                w.start = t;
                w.end = t + penMs(el);
                draws.put(el.id, w);
                t = w.end + ITEM_GAP_MS;
            }
            drawEnd[beat.index] = beat.draw.isEmpty() ? 0 : t - ITEM_GAP_MS;
            double cursor = drawEnd[beat.index] + (beat.draw.isEmpty() ? LEAD_MS : ITEM_GAP_MS);
            double last = drawEnd[beat.index];
            List<Scheduled> list = new ArrayList<>();
            Map<String, Scheduled> byId = new HashMap<>();
            double groupEnd = cursor;
            for (Board.Motion m : beat.motions) {
                Scheduled s = new Scheduled(m, beat.index);
                Scheduled partner = m.with.isEmpty() ? null : byId.get(m.with);
                if (partner != null) s.start = partner.start + m.delayMs;
                else { cursor = Math.max(cursor, groupEnd); s.start = cursor + m.delayMs; }
                s.end = s.start + Math.max(80, m.durMs);
                groupEnd = Math.max(groupEnd, s.end);
                if (partner == null) cursor = s.start;
                resolve(s, offset, opacity);
                if (!m.id.isEmpty()) byId.put(m.id, s);
                list.add(s);
                last = Math.max(last, s.end);
            }
            motions.add(list);
            speech[beat.index] = Math.max(MIN_SPEECH_MS, beat.say.codePointCount(0, beat.say.length()) * MS_PER_CHAR);
            end[beat.index] = Math.max(last + 400, beat.draw.isEmpty() && beat.motions.isEmpty() ? speech[beat.index] : last + 400);
        }
    }

    /** Pen time of one prop: frame perimeter at {@link #PEN_SPEED}, plus its words, clamped like Renma's path limits. */
    double penMs(Board.Element el) {
        Layout.Box b = layout.boxes.get(el.id);
        double perimeter = b == null ? 200 : 2 * (b.fw + b.fh);
        if (el.type.equals("arrow")) perimeter = b == null ? 200 : Math.hypot(b.w, b.h) + 30;
        double chars = el.text().codePointCount(0, el.text().length()) + el.label.codePointCount(0, el.label.length());
        if (el.type.equals("text")) return clamp(chars * CHAR_MS, 300, 3200);
        return clamp(perimeter / PEN_SPEED * 1000, 260, 1400) + clamp(chars * CHAR_MS * 0.6, 0, 1400);
    }

    private void resolve(Scheduled s, Map<String, double[]> offset, Map<String, Double> opacity) {
        Board.Motion m = s.motion;
        double[] mine = offset.computeIfAbsent(m.target, k -> new double[2]);
        switch (m.type) {
            case "move": {
                Object to = m.props.opt("to");
                double ox = 0, oy = 0;
                org.json.JSONArray off = m.props.optJSONArray("offset");
                if (off != null && off.length() == 2) { ox = off.optDouble(0, 0); oy = off.optDouble(1, 0); }
                Layout.Box me = layout.boxes.get(m.target);
                if (to instanceof String id && me != null && layout.boxes.containsKey(id)) {
                    Layout.Box there = layout.boxes.get(id);
                    double[] theirs = offset.getOrDefault(id, new double[2]);
                    double tcx = there.x + there.px + theirs[0], tcy = there.y + there.py + theirs[1];
                    double mcx = me.x + me.px + mine[0], mcy = me.y + me.py + mine[1];
                    s.dx = tcx - mcx + ox;
                    s.dy = tcy - mcy + oy;
                } else if (to instanceof org.json.JSONArray p && p.length() == 2 && me != null) {
                    s.dx = p.optDouble(0) - (me.x + mine[0]) + ox;
                    s.dy = p.optDouble(1) - (me.y + mine[1]) + oy;
                } else {
                    s.dx = m.props.optDouble("dx", 0) + ox;
                    s.dy = m.props.optDouble("dy", 0) + oy;
                }
                mine[0] += s.dx;
                mine[1] += s.dy;
                break;
            }
            case "fade": {
                s.from = opacity.getOrDefault(m.target, 1.0);
                opacity.put(m.target, m.props.optDouble("to", 1));
                break;
            }
            default: break;
        }
    }

    public int beats() { return board.beats.size(); }

    /** When the beat's props are drawn and its motions have played (local ms); a step-by-step pause waits here. */
    public double beatEnd(int beat) { return end[beat]; }

    /** When the narration of the beat is over at a calm pace: continuous play waits for both. */
    public double speechMs(int beat) { return speech[beat]; }

    public double drawEnd(int beat) { return drawEnd[beat]; }

    /** The beat's full length in continuous play. */
    public double holdMs(int beat) { return Math.max(end[beat], speech[beat]); }

    /** True while the pen is still drawing or a motion still plays at this local time. */
    public boolean animating(int beat, double localMs) { return localMs < end[beat]; }

    /** Every prop's state at local time {@code localMs} of beat {@code beat}; props of later beats are absent. */
    public Map<String, State> frame(int beat, double localMs) {
        Map<String, State> out = new HashMap<>();
        for (Board.Element el : board.elements.values()) {
            if (el.beat > beat) continue;
            State s = new State();
            if (el.beat < beat) s.p = 1;
            else {
                Window w = draws.get(el.id);
                s.p = w == null ? 1 : clamp((localMs - w.start) / Math.max(1, w.end - w.start), 0, 1);
            }
            if (el.type.equals("token_key") && el.props.has("faceUp") && !el.props.optBoolean("faceUp")) s.back = true;
            out.put(el.id, s);
        }
        for (int b = 0; b <= beat && b < motions.size(); b++) {
            for (Scheduled m : motions.get(b)) {
                State s = out.get(m.motion.target);
                if (s == null) continue;
                double raw = b < beat ? 1 : (localMs - m.start) / Math.max(1, m.end - m.start);
                if (raw <= 0 && !m.motion.type.equals("fade")) continue;
                if (raw <= 0) continue;
                double phase = clamp(raw, 0, 1);
                double e = Ease.apply(m.motion.easing, phase);
                switch (m.motion.type) {
                    case "move": s.tx += m.dx * e; s.ty += m.dy * e; break;
                    case "fade": s.opacity = m.from + (m.motion.props.optDouble("to", 1) - m.from) * e; break;
                    case "scale": {
                        double k = 1 + (m.motion.props.optDouble("to", 1) - 1) * e;
                        s.scaleX *= k; s.scaleY *= k;
                        break;
                    }
                    case "rotate": s.rotate += m.motion.props.optDouble("deg", 0) * e; break;
                    case "pulse": {
                        if (raw >= 1) break; // a pulse returns to rest
                        double k = 1 + m.motion.props.optDouble("amp", 0.12) * Math.sin(Math.PI * phase);
                        s.scaleX *= k; s.scaleY *= k;
                        break;
                    }
                    case "flip": s.flip += 180 * e; break;
                    default: break;
                }
            }
        }
        for (State s : out.values()) {
            if (s.flip != 0) {
                double theta = Math.toRadians(s.flip);
                s.scaleX *= Math.abs(Math.cos(theta));
                if (((int) Math.floor((Math.abs(s.flip) + 90) / 180)) % 2 == 1) s.back = !s.back;
            }
        }
        return out;
    }

    /** Current move offsets of every prop at a moment: arrows and circle marks follow the props they point at. */
    public static Map<String, double[]> offsets(Map<String, State> frame) {
        Map<String, double[]> out = new HashMap<>();
        for (Map.Entry<String, State> e : frame.entrySet()) out.put(e.getKey(), new double[]{e.getValue().tx, e.getValue().ty});
        return out;
    }

    /**
     * The region the camera should frame for a beat ({@code [x, y, w, h]}): what the beat draws and what its
     * motions move, padded by 72 and never smaller than 640 × 360 (Renma's focusBounds); the whole board when the
     * beat only talks.
     */
    public double[] focus(int beat) {
        Board.Beat b = board.beats.get(beat);
        List<String> ids = new ArrayList<>();
        for (Board.Element el : b.draw) ids.add(el.id);
        Map<String, State> after = frame(beat, end[beat]);
        for (Board.Motion m : b.motions) ids.add(m.target);
        double[] u = layout.union(ids, offsets(after));
        if (u == null) {
            u = layout.union(new ArrayList<>(board.elements.keySet()), offsets(after));
            if (u == null) return new double[]{0, 0, board.width, board.height};
        }
        // Moves leave the start box in the frame too.
        double[] start = layout.union(ids, null);
        if (start != null) u = merge(u, start);
        double pad = 72;
        double x = u[0] - pad, y = u[1] - pad, w = u[2] + 2 * pad, h = u[3] + 2 * pad;
        if (w < 640) { x -= (640 - w) / 2; w = 640; }
        if (h < 360) { y -= (360 - h) / 2; h = 360; }
        return new double[]{x, y, w, h};
    }

    /** The whole board with a margin: the "fit" view. */
    public double[] overview() {
        double[] u = layout.bounds;
        double pad = 48;
        return new double[]{u[0] - pad, u[1] - pad, Math.max(320, u[2] + 2 * pad), Math.max(200, u[3] + 2 * pad)};
    }

    static double[] merge(double[] a, double[] b) {
        double x = Math.min(a[0], b[0]), y = Math.min(a[1], b[1]);
        return new double[]{x, y, Math.max(a[0] + a[2], b[0] + b[2]) - x, Math.max(a[1] + a[3], b[1] + b[3]) - y};
    }

    static double clamp(double v, double lo, double hi) { return v < lo ? lo : v > hi ? hi : v; }
}
