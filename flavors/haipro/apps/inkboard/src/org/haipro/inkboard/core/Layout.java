package org.haipro.inkboard.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where every prop sits before motions: its frame size from the same formulas as Renma's Ink Compiler
 * builders ({@code build_device}, {@code build_window}, {@code build_token_key} …), its board box, the
 * named areas of containers ({@code screen / dock / body / button}) and its pivot. Text is measured with a
 * fixed em table ({@link #width}) so host tests and the phone agree on every box.
 */
public final class Layout {
    public static final double LABEL_GAP = 6;

    /** A placed prop: board box ({@code x, y, w, h}), the frame inside it ({@code fx, fy, fw, fh}, the drawing without its label). */
    public static final class Box {
        public double x, y, w, h;
        public double fx, fy, fw, fh;
        /** Pivot in local coordinates (default: frame centre). */
        public double px, py;
        /** Named areas in local coordinates: {@code [x, y, w, h]}. */
        public final Map<String, double[]> areas = new HashMap<>();
        public List<String> lines = new ArrayList<>();
        public double textSize;

        public double cx() { return x + w / 2; }
        public double cy() { return y + h / 2; }
    }

    public final Board board;
    public final Map<String, Box> boxes = new HashMap<>();
    /** The content bounds of everything on the board: {@code [x, y, w, h]}. */
    public final double[] bounds;

    public Layout(Board board) {
        this.board = board;
        double minX = 0, minY = 0, maxX = board.width, maxY = board.height;
        boolean any = false;
        for (Board.Element el : board.elements.values()) {
            Box box = size(el);
            place(el, box);
            boxes.put(el.id, box);
        }
        // Relational props are placed after their targets.
        for (Board.Element el : board.elements.values()) {
            Box box = boxes.get(el.id);
            if (el.type.equals("arrow") || el.type.equals("circle_mark")) relate(el, box);
            if (!any) { minX = box.x; minY = box.y; maxX = box.x + box.w; maxY = box.y + box.h; any = true; }
            else {
                minX = Math.min(minX, box.x); minY = Math.min(minY, box.y);
                maxX = Math.max(maxX, box.x + box.w); maxY = Math.max(maxY, box.y + box.h);
            }
        }
        if (!any) { minX = 0; minY = 0; maxX = board.width; maxY = board.height; }
        bounds = new double[]{minX, minY, maxX - minX, maxY - minY};
    }

    // ------------------------------------------------------------------ text metrics

    /** Advance of one code point in em: CJK and full-width forms 1.0, Latin by class. */
    public static double advance(int cp) {
        if (cp == ' ') return 0.3;
        if (cp >= 0x2E80 || (cp >= 0x2000 && cp <= 0x206F && cp != 0x2026) || (cp >= 0xFF00 && cp <= 0xFFEF)) return 1.0;
        if (cp == 0x2026) return 1.0;
        if (Character.isUpperCase(cp) || Character.isDigit(cp)) return 0.64;
        if ("iljtf.,:;'!|()[]".indexOf(cp) >= 0) return 0.32;
        if (cp == 'm' || cp == 'w' || cp == 'M' || cp == 'W') return 0.86;
        return 0.56;
    }

    public static double width(String text, double size) {
        double em = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            em += advance(cp);
            i += Character.charCount(cp);
        }
        return Math.round(em * size * 100) / 100.0;
    }

    /** Greedy wrap: breaks between CJK characters or at spaces, never wider than {@code maxWidth}, at most {@code maxLines}. */
    public static List<String> wrap(String text, double size, double maxWidth, int maxLines) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) return lines;
        for (String paragraph : text.split("\n")) {
            StringBuilder line = new StringBuilder();
            double lineW = 0;
            int i = 0;
            while (i < paragraph.length()) {
                int cp = paragraph.codePointAt(i);
                int len = Character.charCount(cp);
                String token;
                if (cp < 0x2E80 && cp != ' ') {
                    int j = i;
                    while (j < paragraph.length()) {
                        int c = paragraph.codePointAt(j);
                        if (c >= 0x2E80 || c == ' ') break;
                        j += Character.charCount(c);
                    }
                    token = paragraph.substring(i, j);
                    i = j;
                } else {
                    token = paragraph.substring(i, i + len);
                    i += len;
                }
                double tw = width(token, size);
                if (lineW + tw > maxWidth && line.length() > 0) {
                    lines.add(line.toString().strip());
                    if (lines.size() >= maxLines) return ellipsize(lines);
                    line.setLength(0);
                    lineW = 0;
                    if (token.equals(" ")) continue;
                }
                line.append(token);
                lineW += tw;
            }
            if (line.length() > 0) lines.add(line.toString().strip());
            if (lines.size() >= maxLines) return ellipsize(lines);
        }
        return lines;
    }

    private static List<String> ellipsize(List<String> lines) { return lines; }

    public static double lineHeight(double size) { return Math.round(size * 1.32 * 10) / 10.0; }

    static double textW(List<String> lines, double size) {
        double w = 0;
        for (String l : lines) w = Math.max(w, width(l, size));
        return w;
    }

    // ------------------------------------------------------------------ frames

    private static double num(double value, double fallback, double min, double max) {
        double v = Double.isNaN(value) ? fallback : value;
        return Math.max(min, Math.min(max, v));
    }

    /** Frame size and areas of a prop, in its local box; labels below the frame widen and heighten it. */
    Box size(Board.Element el) {
        Box b = new Box();
        double w, h;
        boolean labelBelow = true;
        switch (el.type) {
            case "device": {
                String kind = el.str("kind").isEmpty() ? "iphone" : el.str("kind");
                if (kind.equals("mac")) {
                    w = num(el.w, 420, 260, 820);
                    double lidX = w * 0.06, lidW = w * 0.88, lidH = Math.round(lidW * 0.64 * 10) / 10.0, bez = 12;
                    double dx = lidX + bez, dy = bez, dw = lidW - 2 * bez, dh = lidH - 2 * bez, mb = dy + 16;
                    double dockH = Math.max(26, dw * 0.075), slots = el.props.opt("dock") instanceof Number n ? n.intValue() : 5;
                    double dockW = Math.max(dw * 0.42, slots * (dockH + 4) + 16), dockX = dx + (dw - dockW) / 2, dockY = dy + dh - dockH - 6;
                    h = lidH + 16;
                    b.areas.put("screen", new double[]{dx + 6, mb + 6, dw - 12, dockY - mb - 12});
                    b.areas.put("dock", new double[]{dockX + 8, dockY, dockW - 16, dockH});
                    b.areas.put("body", new double[]{dx, dy, dw, dh});
                } else if (kind.equals("watch")) {
                    w = num(el.w, 120, 80, 220);
                    double cw = w - 8, strapH = cw * 0.32, caseH = cw * 1.18, ins = 8;
                    h = caseH + 2 * strapH;
                    double[] screen = {ins + 6, strapH + ins + 6, cw - 2 * ins - 12, caseH - 2 * ins - 12};
                    b.areas.put("screen", screen);
                    b.areas.put("body", screen);
                } else if (kind.equals("server")) {
                    w = num(el.w, 200, 140, 420);
                    int units = (int) num(el.num("units", 3), 3, 1, 6);
                    double pad = 8;
                    h = pad * 2 + units * 40 + (units - 1) * 6;
                    b.areas.put("screen", new double[]{pad + 40, pad, w - 2 * pad - 110, h - 2 * pad});
                    b.areas.put("body", new double[]{pad, pad, w - 2 * pad, h - 2 * pad});
                } else {
                    w = num(el.w, 180, 120, 320);
                    h = Math.round(w * 2.05 * 10) / 10.0;
                    double bx = 3, bw = w - 2 * bx, inset = 8, sx = bx + inset, sy = inset, sw = bw - 2 * inset, sh = h - 2 * inset;
                    double ih = 13, top = sy + 9 + ih + 10, dockH = sw * 0.24, dockY = h - inset - 22 - dockH;
                    b.areas.put("screen", new double[]{sx, top, sw, dockY - 6 - top});
                    b.areas.put("dock", new double[]{sx + 8, dockY, sw - 16, dockH});
                    b.areas.put("body", new double[]{sx, sy, sw, sh});
                }
                break;
            }
            case "window": {
                w = num(el.w, 260, 140, 640);
                double bar = 28, bodyTop = bar + 12, y = bodyTop;
                List<String> lines = new ArrayList<>();
                org.json.JSONArray raw = el.props.optJSONArray("lines");
                if (raw != null) for (int i = 0; i < raw.length() && i < 5; i++) if (!raw.optString(i).isBlank()) lines.add(raw.optString(i));
                y += lines.size() * (lineHeight(14) + 6);
                int skeleton = (int) num(el.num("rows", lines.isEmpty() ? 3 : 0), 0, 0, 6);
                y += skeleton * 18;
                String button = el.str("button");
                if (!button.isEmpty()) y += 8 + 28;
                h = Math.max(num(el.h, 0, 0, 480), Math.max(y + 14, 90));
                b.areas.put("screen", new double[]{16, bodyTop, w - 32, Math.max(20, h - bodyTop - 12)});
                b.areas.put("body", new double[]{16, bodyTop, w - 32, Math.max(20, h - bodyTop - 12)});
                if (!button.isEmpty()) {
                    double bw = width(button, 13) + 28;
                    b.areas.put("button", new double[]{w - 16 - bw, h - 12 - 28, bw, 28});
                }
                labelBelow = false;
                break;
            }
            case "token_key": {
                boolean key = el.str("style").equals("key");
                w = num(el.w, key ? 160 : 150, 100, key ? 300 : 280);
                h = Math.round(w * (key ? 0.42 : 0.62) * 10) / 10.0;
                if (key && !el.str("scope").isEmpty()) h += 6 + lineHeight(13);
                labelBelow = false;
                break;
            }
            case "app_icon": {
                double s = num(el.num("size", Double.NaN), 64, 32, 160);
                boolean badge = !el.str("badge").isEmpty();
                double br = s * 0.17;
                w = badge ? s + br * 0.6 : s;
                h = (badge ? br * 0.6 : 0) + s;
                break;
            }
            case "packet": {
                if (el.str("style").equals("envelope")) { w = 52; h = 34; }
                else {
                    String t = el.text().isEmpty() ? "数据" : el.text();
                    w = width(t, 13) + 40 + 16; h = 28;
                    labelBelow = false;
                }
                break;
            }
            case "tap_ring": {
                double r = num(el.num("r", Double.NaN), 26, 10, 90);
                w = 2 * r; h = 2 * r;
                b.px = r; b.py = r;
                if (!el.label.isEmpty()) { w = Math.max(w, r * 1.8 + width(el.label, 12)); h = Math.max(h, r * 1.72 + lineHeight(12)); }
                b.fx = 0; b.fy = 0; b.fw = w; b.fh = h; b.w = w; b.h = h;
                return b;
            }
            case "person": w = 60; h = 108; break;
            case "table": w = num(el.w, 560, 240, 1000); h = num(el.h, 280, 140, 600); labelBelow = false; break;
            case "text": {
                double size = num(el.num("size", Double.NaN), 24, 10, 72);
                b.textSize = size;
                b.lines = wrap(el.text(), size, Double.isNaN(el.w) ? 900 : el.w, 6);
                w = Math.max(8, textW(b.lines, size));
                h = Math.max(lineHeight(size), b.lines.size() * lineHeight(size));
                labelBelow = false;
                break;
            }
            case "badge": {
                String t = el.text();
                w = width(t, 15) + 28; h = 30;
                b.textSize = 15;
                b.lines = List.of(t);
                labelBelow = false;
                break;
            }
            case "callout": {
                double size = num(el.num("size", Double.NaN), 16, 10, 40);
                b.textSize = size;
                b.lines = wrap(el.text(), size, Double.isNaN(el.w) ? 240 : Math.max(60, el.w - 32), 6);
                w = textW(b.lines, size) + 32;
                h = b.lines.size() * lineHeight(size) + 24;
                labelBelow = false;
                break;
            }
            case "box": case "note": {
                boolean note = el.type.equals("note");
                double size = num(el.num("size", Double.NaN), 18, 10, 40);
                String shape = el.str("shape").isEmpty() ? (note ? "rect" : "round") : el.str("shape");
                b.textSize = size;
                String t = el.text();
                b.lines = wrap(t, size, 260, 6);
                double tw = textW(b.lines, size), th = b.lines.size() * lineHeight(size);
                double padX = shape.equals("ellipse") ? 48 : 24, padY = shape.equals("ellipse") ? 30 : 18;
                w = Math.max(num(el.w, 0, 0, 4000), Math.max(tw + 2 * padX, 120));
                h = Math.max(num(el.h, 0, 0, 4000), Math.max(th + 2 * padY, 64));
                labelBelow = false;
                break;
            }
            default: { // arrow, circle_mark: geometry comes from their ends / targets
                w = 0; h = 0; labelBelow = false;
                break;
            }
        }
        b.fx = 0; b.fy = 0; b.fw = w; b.fh = h;
        b.w = w; b.h = h;
        if (labelBelow && !el.label.isEmpty()) {
            double size = el.type.equals("app_icon") ? 12 : el.type.equals("packet") ? 12 : el.type.equals("person") ? 15 : 14;
            List<String> lines = wrap(el.label, size, Math.max(120, w * 1.4), 2);
            double lw = textW(lines, size);
            if (lw > w) {
                double shift = (lw - w) / 2;
                b.fx = shift;
                for (double[] a : b.areas.values()) a[0] += shift;
                b.w = lw;
            }
            b.h = h + LABEL_GAP + lines.size() * lineHeight(size);
        }
        if (b.px == 0 && b.py == 0) { b.px = b.fx + b.fw / 2; b.py = b.fy + b.fh / 2; }
        return b;
    }

    private void place(Board.Element el, Box b) {
        if (!el.on.isEmpty() && boxes.containsKey(el.on)) {
            Box host = boxes.get(el.on);
            String areaName = el.area.isEmpty() ? (hostType(el.on).equals("table") ? "body" : "screen") : el.area;
            double[] area = host.areas.get(areaName);
            if (area == null) area = host.areas.getOrDefault("body", new double[]{host.fx, host.fy, host.fw, host.fh});
            double px = el.pos == null ? 0.5 : el.pos[0], py = el.pos == null ? 0.5 : el.pos[1];
            double cx = host.x + area[0] + area[2] * px, cy = host.y + area[1] + area[3] * py;
            b.x = cx - b.px;
            b.y = cy - b.py;
            if (el.at != null) { b.x += el.at[0]; b.y += el.at[1]; } // a nudge from the anchor point
        } else if (el.at != null) {
            b.x = el.at[0];
            b.y = el.at[1];
        }
    }

    private String hostType(String id) {
        Board.Element host = board.elements.get(id);
        return host == null ? "" : host.type;
    }

    private void relate(Board.Element el, Box b) {
        if (el.type.equals("circle_mark")) {
            double[] u = union(el.ids("target"), null);
            double pad = el.num("pad", 10);
            if (u == null) return;
            b.x = u[0] - pad; b.y = u[1] - pad; b.w = u[2] + 2 * pad; b.h = u[3] + 2 * pad;
            b.fw = b.w; b.fh = b.h; b.px = b.w / 2; b.py = b.h / 2;
        } else {
            double[] a = end(el.props.opt("from")), c = end(el.props.opt("to"));
            if (a == null || c == null) return;
            b.x = Math.min(a[0], c[0]); b.y = Math.min(a[1], c[1]);
            b.w = Math.abs(c[0] - a[0]); b.h = Math.abs(c[1] - a[1]);
            b.fw = b.w; b.fh = b.h; b.px = b.w / 2; b.py = b.h / 2;
        }
    }

    private double[] end(Object raw) {
        if (raw instanceof String id) {
            Box t = boxes.get(id);
            return t == null ? null : new double[]{t.x + t.fx + t.fw / 2, t.y + t.fy + t.fh / 2};
        }
        if (raw instanceof org.json.JSONArray p && p.length() == 2) return new double[]{p.optDouble(0), p.optDouble(1)};
        return null;
    }

    /** The union of some props' boxes ({@code [x, y, w, h]}), with optional per-id offsets; null when none is placed. */
    public double[] union(List<String> ids, Map<String, double[]> offsets) {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        boolean any = false;
        for (String id : ids) {
            Box t = boxes.get(id);
            if (t == null) continue;
            double ox = 0, oy = 0;
            if (offsets != null && offsets.containsKey(id)) { ox = offsets.get(id)[0]; oy = offsets.get(id)[1]; }
            minX = Math.min(minX, t.x + ox); minY = Math.min(minY, t.y + oy);
            maxX = Math.max(maxX, t.x + t.w + ox); maxY = Math.max(maxY, t.y + t.h + oy);
            any = true;
        }
        return any ? new double[]{minX, minY, maxX - minX, maxY - minY} : null;
    }

    /**
     * The point where a segment from {@code (x0, y0)} to the box centre crosses the box edge, pushed out by
     * {@code gap}: arrow ends snap to the frame edge instead of piercing the prop (Renma's 8 px rule).
     */
    public static double[] edge(double[] box, double x0, double y0, double gap, boolean ellipse) {
        double cx = box[0] + box[2] / 2, cy = box[1] + box[3] / 2;
        double dx = x0 - cx, dy = y0 - cy;
        if (dx == 0 && dy == 0) return new double[]{cx, cy};
        double hw = box[2] / 2, hh = box[3] / 2, t;
        if (ellipse) t = 1 / Math.sqrt((dx * dx) / (hw * hw + 1e-9) + (dy * dy) / (hh * hh + 1e-9));
        else t = Math.min(hw / (Math.abs(dx) + 1e-9), hh / (Math.abs(dy) + 1e-9));
        double len = Math.hypot(dx, dy);
        double ex = cx + dx * t + dx / len * gap, ey = cy + dy * t + dy / len * gap;
        return new double[]{ex, ey};
    }
}
