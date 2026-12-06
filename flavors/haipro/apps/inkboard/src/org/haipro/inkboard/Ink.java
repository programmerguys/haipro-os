package org.haipro.inkboard;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Typeface;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.haipro.inkboard.core.Board;
import org.haipro.inkboard.core.Layout;
import org.haipro.inkboard.core.Timeline;

/**
 * Draws the props of an ink board on xuan paper, after Renma's Ink Compiler builders: every prop is a list
 * of ink strokes and handwritten words in its local box, drawn in order so the pen visibly moves (a prop's
 * draw progress {@code p} is shared across its parts by length), with the motion transform around its pivot.
 * The palette is Renma's: paper {@code #F7F4EC}, ink {@code #1A1A1A}, vermilion accent {@code #C83E2B}, muted
 * {@code #8A8578}, wash {@code #E9E3D3}.
 */
final class Ink {
    static final int PAPER = 0xFFF7F4EC, INK = 0xFF1A1A1A, ACCENT = 0xFFC83E2B, MUTED = 0xFF8A8578, WASH = 0xFFE9E3D3, DOT = 0x1F1A1A1A;

    static int color(String name) {
        switch (name == null ? "" : name) {
            case "accent": return ACCENT;
            case "muted": return MUTED;
            case "paper": return PAPER;
            case "wash": return WASH;
            default: return INK;
        }
    }

    /** One stroke or one run of handwritten text. */
    static final class Part {
        Path path;
        float length, width = 2.2f;
        int color = INK, fill;
        boolean dashed, hatch;
        String text;
        float x, y, size;
        boolean center;

        float weight() { return text != null ? Math.max(20, text.length() * size * 0.6f) : Math.max(8, length); }
    }

    static final class Prop {
        final List<Part> base = new ArrayList<>(), front = new ArrayList<>(), back = new ArrayList<>();
        /** Relational props (arrow, circle_mark) are built in board coordinates, every frame. */
        boolean world;
        boolean hasFaces() { return !front.isEmpty() || !back.isEmpty(); }
    }

    // ------------------------------------------------------------------ part helpers

    private final List<Part> into;
    private final String id;

    private Ink(List<Part> into, String id) { this.into = into; this.id = id; }

    private Part stroke(Path path, double length, int color, double width, int fill) {
        Part p = new Part();
        p.path = path; p.length = (float) length; p.color = color; p.width = (float) width; p.fill = fill;
        into.add(p);
        return p;
    }

    private Part line(double x0, double y0, double x1, double y1, String seed, int color, double width, double wobble) {
        Path path = new Path();
        return stroke(path, Rough.line(path, x0, y0, x1, y1, new Rough.Rng(id + seed), wobble), color, width, 0);
    }

    private Part rect(double x, double y, double w, double h, String seed, int color, double width, int fill, double radius) {
        Path path = new Path();
        return stroke(path, Rough.rect(path, x, y, w, h, new Rough.Rng(id + seed), radius), color, width, fill);
    }

    private Part ellipse(double cx, double cy, double rx, double ry, String seed, int color, double width, int fill, double overshoot) {
        Path path = new Path();
        return stroke(path, Rough.ellipse(path, cx, cy, rx, ry, new Rough.Rng(id + seed), overshoot, 1), color, width, fill);
    }

    private Part dot(double cx, double cy, double r, String seed, int color, int fill, double width) {
        Path path = new Path();
        return stroke(path, Rough.dot(path, cx, cy, r, id + seed), color, width, fill);
    }

    private Part text(String value, double x, double y, double size, int color, boolean center) {
        Part p = new Part();
        p.text = value; p.x = (float) x; p.y = (float) y; p.size = (float) size; p.color = color; p.center = center;
        into.add(p);
        return p;
    }

    private void lines(List<String> lines, double x, double y, double size, int color, boolean center, double width) {
        double lh = Layout.lineHeight(size);
        for (int i = 0; i < lines.size(); i++) text(lines.get(i), center ? x + width / 2 : x, y + i * lh, size, color, center);
    }

    private void labelBelow(Board.Element el, Layout.Box b, double size, int color) {
        if (el.label.isEmpty()) return;
        List<String> ls = Layout.wrap(el.label, size, Math.max(120, b.fw * 1.4), 2);
        lines(ls, 0, b.fy + b.fh + Layout.LABEL_GAP, size, color, true, b.w);
    }

    // ------------------------------------------------------------------ builders

    static Prop build(Board.Element el, Layout layout, Map<String, double[]> offsets) {
        Prop prop = new Prop();
        Layout.Box b = layout.boxes.get(el.id);
        if (b == null) return prop;
        Ink ink = new Ink(prop.base, el.id);
        int col = color(el.color);
        switch (el.type) {
            case "device": ink.device(el, b, col); break;
            case "window": ink.window(el, b, col); break;
            case "token_key": tokenKey(prop, el, b, col); break;
            case "app_icon": ink.appIcon(el, b, col); break;
            case "packet": ink.packet(el, b, col); break;
            case "tap_ring": ink.tapRing(el, b); break;
            case "person": ink.person(el, b, col); break;
            case "table": ink.table(el, b, col); break;
            case "text": ink.lines(b.lines, 0, 0, b.textSize, col, "center".equals(el.str("align")), b.w); break;
            case "badge": {
                int c = el.props.has("color") ? col : ACCENT;
                ink.rect(0, 0, b.w, b.h, "", c, 1.8, PAPER, b.h / 2);
                ink.text(el.text(), b.w / 2, (b.h - Layout.lineHeight(15)) / 2, 15, c, true);
                break;
            }
            case "callout": ink.callout(el, b, col, layout, offsets); break;
            case "box": case "note": ink.box(el, b, col); break;
            case "arrow": prop.world = true; ink.arrow(el, layout, offsets, col); break;
            case "circle_mark": prop.world = true; ink.circle(el, layout, offsets); break;
            default: break;
        }
        return prop;
    }

    private void box(Board.Element el, Layout.Box b, int col) {
        boolean note = el.type.equals("note");
        String shape = el.str("shape").isEmpty() ? (note ? "rect" : "round") : el.str("shape");
        int c = el.props.has("color") ? col : (note ? MUTED : INK);
        int fill = note ? WASH : ("none".equals(el.str("fill")) ? 0 : el.str("fill").equals("wash") ? WASH : PAPER);
        if (shape.equals("ellipse")) ellipse(b.w / 2, b.h / 2, b.w / 2, b.h / 2, "", c, 2.2, fill, 0.12);
        else rect(0, 0, b.w, b.h, "", c, 2.2, fill, shape.equals("round") ? 12 : 0);
        if (note) {
            Path fold = new Path();
            stroke(fold, Rough.polyline(fold, new double[][]{{b.w - 22, b.h}, {b.w - 22, b.h - 22}, {b.w, b.h - 22}}, new Rough.Rng(id + ".fold"), 0.4, false), MUTED, 1.6, 0);
        }
        double th = b.lines.size() * Layout.lineHeight(b.textSize);
        lines(b.lines, 0, (b.h - th) / 2, b.textSize, INK, true, b.w);
    }

    private void callout(Board.Element el, Layout.Box b, int col, Layout layout, Map<String, double[]> offsets) {
        String target = el.str("target");
        Layout.Box t = target.isEmpty() ? null : layout.boxes.get(target);
        if (t != null) {
            // The tail leaves the bubble edge towards the target's edge, never through the words.
            double[] off = offsets == null ? null : offsets.get(target), mine = offsets == null ? null : offsets.get(el.id);
            double ox = (off == null ? 0 : off[0]) - (mine == null ? 0 : mine[0]), oy = (off == null ? 0 : off[1]) - (mine == null ? 0 : mine[1]);
            double[] tb = {t.x + t.fx - b.x + ox, t.y + t.fy - b.y + oy, t.fw, t.fh};
            double[] me = {0, 0, b.w, b.h};
            double[] a = Layout.edge(me, tb[0] + tb[2] / 2, tb[1] + tb[3] / 2, 0, false);
            double[] z = Layout.edge(tb, b.w / 2, b.h / 2, 8, false);
            line(a[0], a[1], z[0], z[1], ".tail", col, 1.8, 1);
            Path head = new Path();
            stroke(head, Rough.arrowhead(head, a[0], a[1], z[0], z[1], new Rough.Rng(id + ".tailhead"), 10), col, 1.8, 0);
        }
        rect(0, 0, b.w, b.h, ".bubble", col, 2.0, PAPER, 14);
        lines(b.lines, 16, 12, b.textSize, col, false, b.w);
    }

    private void arrow(Board.Element el, Layout layout, Map<String, double[]> offsets, int col) {
        double[] from = end(el.props.opt("from"), layout, offsets), to = end(el.props.opt("to"), layout, offsets);
        if (from == null || to == null) return;
        double[] fromBox = box(el.props.opt("from"), layout, offsets), toBox = box(el.props.opt("to"), layout, offsets);
        double[] a = fromBox == null ? from : Layout.edge(fromBox, to[0], to[1], 8, false);
        double[] z = toBox == null ? to : Layout.edge(toBox, from[0], from[1], 8, false);
        double bend = el.num("bend", 0);
        Path path = new Path();
        double length;
        double mx = (a[0] + z[0]) / 2, my = (a[1] + z[1]) / 2, len = Math.hypot(z[0] - a[0], z[1] - a[1]);
        double nx = len == 0 ? 0 : -(z[1] - a[1]) / len, ny = len == 0 ? 0 : (z[0] - a[0]) / len;
        double cx = mx + nx * bend * len * 0.35, cy = my + ny * bend * len * 0.35;
        if (bend != 0) {
            path.moveTo(Rough.f(a[0]), Rough.f(a[1]));
            path.quadTo(Rough.f(cx), Rough.f(cy), Rough.f(z[0]), Rough.f(z[1]));
            length = len * (1 + Math.abs(bend) * 0.2);
        } else length = Rough.line(path, a[0], a[1], z[0], z[1], new Rough.Rng(id), 1);
        Part shaft = stroke(path, length, col, 2.2, 0);
        shaft.dashed = el.props.optBoolean("dashed");
        Path head = new Path();
        double hx = bend != 0 ? cx : a[0], hy = bend != 0 ? cy : a[1];
        stroke(head, Rough.arrowhead(head, hx, hy, z[0], z[1], new Rough.Rng(id + ".head"), 13), col, 2.2, 0);
        if (!el.label.isEmpty()) {
            double lx = bend != 0 ? (mx + cx) / 2 : mx, ly = bend != 0 ? (my + cy) / 2 : my;
            double size = 14, tw = Layout.width(el.label, size);
            rect(lx - tw / 2 - 8, ly - Layout.lineHeight(size) / 2 - 4, tw + 16, Layout.lineHeight(size) + 8, ".label-bg", PAPER, 0.1, PAPER, 6);
            text(el.label, lx, ly - Layout.lineHeight(size) / 2, size, col, true);
        }
    }

    private void circle(Board.Element el, Layout layout, Map<String, double[]> offsets) {
        double[] u = layout.union(el.ids("target"), offsets);
        if (u == null) return;
        double pad = el.num("pad", 10);
        int c = el.props.has("color") ? color(el.color) : ACCENT;
        ellipse(u[0] + u[2] / 2, u[1] + u[3] / 2, u[2] / 2 + pad + 6, u[3] / 2 + pad + 4, "", c, 2.6, 0, 0.16);
    }

    private static double[] end(Object raw, Layout layout, Map<String, double[]> offsets) {
        double[] box = box(raw, layout, offsets);
        if (box != null) return new double[]{box[0] + box[2] / 2, box[1] + box[3] / 2};
        if (raw instanceof org.json.JSONArray p && p.length() == 2) return new double[]{p.optDouble(0), p.optDouble(1)};
        return null;
    }

    private static double[] box(Object raw, Layout layout, Map<String, double[]> offsets) {
        if (!(raw instanceof String id)) return null;
        Layout.Box t = layout.boxes.get(id);
        if (t == null) return null;
        double[] off = offsets == null ? null : offsets.get(id);
        double ox = off == null ? 0 : off[0], oy = off == null ? 0 : off[1];
        return new double[]{t.x + t.fx + ox, t.y + t.fy + oy, t.fw, t.fh};
    }

    private void device(Board.Element el, Layout.Box b, int col) {
        String kind = el.str("kind").isEmpty() ? "iphone" : el.str("kind");
        double ox = b.fx, w = b.fw, h = b.fh;
        if (kind.equals("mac")) {
            double lidX = ox + w * 0.06, lidW = w * 0.88, lidH = Math.round(lidW * 0.64 * 10) / 10.0, bez = 12;
            rect(lidX, 0, lidW, lidH, "", col, 2.6, PAPER, 12);
            double dx = lidX + bez, dy = bez, dw = lidW - 2 * bez, dh = lidH - 2 * bez;
            rect(dx, dy, dw, dh, ".display", MUTED, 1.4, 0, 4);
            dot(lidX + lidW / 2, bez / 2, 1.8, ".camera", INK, INK, 1);
            double mb = dy + 16;
            line(dx, mb, dx + dw, mb, ".menubar", MUTED, 1.2, 0.2);
            dot(dx + 12, dy + 8, 3, ".apple", INK, INK, 1);
            Path menu = new Path();
            double ml = 0;
            int k = 0;
            for (double[] seg : new double[][]{{22, 40}, {48, 70}, {78, 96}}) ml += Rough.line(menu, dx + seg[0], dy + 8, dx + seg[1], dy + 8, new Rough.Rng(id + ".menu" + k++), 0.1);
            stroke(menu, ml, MUTED, 2.0, 0);
            double[] dock = b.areas.get("dock");
            if (dock != null) {
                double dockX = dock[0] - 8, dockW = dock[2] + 16, dockH = dock[3], dockY = dock[1];
                rect(dockX, dockY, dockW, dockH, ".dock", INK, 1.6, WASH, dockH * 0.3);
                int slots = el.props.opt("dock") instanceof Number n ? n.intValue() : 5;
                if (slots > 0) {
                    Path sp = new Path();
                    double total = 0, pitch = (dockW - 16) / slots;
                    for (int s = 0; s < slots; s++) {
                        double cx = dockX + 8 + pitch * (s + 0.5);
                        total += Rough.rect(sp, cx - dockH * 0.32, dockY + dockH * 0.18, dockH * 0.64, dockH * 0.64, new Rough.Rng(id + ".slot" + s), dockH * 0.14);
                    }
                    stroke(sp, total, MUTED, 1.0, 0);
                }
            }
            double baseY = lidH;
            Path base = new Path();
            stroke(base, Rough.polyline(base, new double[][]{{ox, baseY + 2}, {ox + w, baseY + 2}, {ox + w - 10, baseY + 14}, {ox + 10, baseY + 14}}, new Rough.Rng(id + ".base"), 0.3, true), col, 2.4, PAPER);
            line(ox + w / 2 - w * 0.07, baseY + 5, ox + w / 2 + w * 0.07, baseY + 5, ".notch", MUTED, 1.6, 0.1);
        } else if (kind.equals("watch")) {
            double cw = w - 8, strapW = cw * 0.56, strapH = cw * 0.32, caseH = cw * 1.18, ins = 8;
            rect(ox + (cw - strapW) / 2, 0, strapW, strapH, ".strap-top", MUTED, 1.8, WASH, 6);
            rect(ox + (cw - strapW) / 2, strapH + caseH, strapW, strapH, ".strap-bottom", MUTED, 1.8, WASH, 6);
            rect(ox, strapH, cw, caseH, "", col, 2.6, PAPER, cw * 0.28);
            rect(ox + ins, strapH + ins, cw - 2 * ins, caseH - 2 * ins, ".face", MUTED, 1.4, 0, cw * 0.22);
            rect(ox + cw - 1, strapH + caseH * 0.24, 8, caseH * 0.16, ".crown", col, 2.0, PAPER, 2.5);
            line(ox + cw + 2, strapH + caseH * 0.52, ox + cw + 2, strapH + caseH * 0.7, ".button", col, 2.4, 0.1);
        } else if (kind.equals("server")) {
            int units = (int) Math.max(1, Math.min(6, el.num("units", 3)));
            double pad = 8, uh = 40, gap = 6;
            rect(ox, 0, w, h, "", col, 2.6, PAPER, 6);
            for (int k = 0; k < units; k++) {
                double y0 = pad + k * (uh + gap);
                rect(ox + pad, y0, w - 2 * pad, uh, ".u" + k, INK, 1.6, WASH, 3);
                boolean lit = k == 0 || "all".equals(el.str("lit"));
                dot(ox + pad + 14, y0 + uh / 2, 4, ".led" + k, lit ? ACCENT : INK, lit ? ACCENT : 0, 1.4);
                dot(ox + pad + 28, y0 + uh / 2, 4, ".led" + k + "b", INK, 0, 1.4);
                Path vents = new Path();
                double total = 0;
                for (int v = 0; v < 5; v++) {
                    double vx = ox + w - pad - 16 - v * 10;
                    total += Rough.line(vents, vx, y0 + uh * 0.28, vx, y0 + uh * 0.72, new Rough.Rng(id + ".v" + k + v), 0.1);
                }
                stroke(vents, total, MUTED, 1.4, 0);
            }
        } else {
            double bx = ox + 3, bw = w - 6, inset = 8;
            rect(bx, 0, bw, h, "", col, 2.6, PAPER, bw * 0.17);
            double sx = bx + inset, sy = inset, sw = bw - 2 * inset, sh = h - 2 * inset;
            rect(sx, sy, sw, sh, ".screen", MUTED, 1.4, 0, bw * 0.13);
            double iw = bw * 0.3, ih = 13;
            rect(bx + (bw - iw) / 2, sy + 9, iw, ih, ".island", INK, 1.6, INK, ih / 2);
            line(bx + bw * 0.34, h - inset - 10, bx + bw * 0.66, h - inset - 10, ".home", INK, 3.0, 0.2);
            line(ox + 1.2, h * 0.2, ox + 1.2, h * 0.26, ".vol-up", col, 2.4, 0.1);
            line(ox + 1.2, h * 0.29, ox + 1.2, h * 0.35, ".vol-down", col, 2.4, 0.1);
            line(ox + w - 1.2, h * 0.24, ox + w - 1.2, h * 0.34, ".power", col, 2.4, 0.1);
            boolean grid = el.props.optBoolean("grid"), dockOn = grid || el.props.optBoolean("dock");
            double[] dock = b.areas.get("dock"), screen = b.areas.get("screen");
            if (dockOn && dock != null) rect(dock[0], dock[1], dock[2], dock[3], ".dock", MUTED, 1.2, WASH, dock[3] * 0.32);
            if (grid && screen != null && dock != null) {
                double cell = (sw - 16) / 4, top = screen[1];
                Path g = new Path();
                double total = 0;
                for (int r = 0; r < 6; r++) for (int c = 0; c < 4; c++) {
                    double cx = sx + 8 + cell * (c + 0.5), cy = top + 6 + cell * (r + 0.5);
                    if (cy + cell / 2 > dock[1] - 6) continue;
                    total += Rough.rect(g, cx - cell * 0.3, cy - cell * 0.3, cell * 0.6, cell * 0.6, new Rough.Rng(id + ".g" + r + c), cell * 0.15);
                }
                if (total > 0) stroke(g, total, MUTED, 1.0, 0);
            }
        }
        labelBelow(el, b, 14, INK);
    }

    private void window(Board.Element el, Layout.Box b, int col) {
        double w = b.w, h = b.h, bar = 28, bodyTop = bar + 12;
        rect(0, 0, w, h, ".frame", col, 2.2, PAPER, 10);
        line(0, bar, w, bar, ".bar", col, 1.6, 0.2);
        if (!"card".equals(el.str("style"))) {
            dot(14, bar / 2, 4, ".light1", ACCENT, ACCENT, 1.2);
            dot(28, bar / 2, 4, ".light2", INK, 0, 1.2);
            dot(42, bar / 2, 4, ".light3", INK, 0, 1.2);
        }
        String title = el.str("title").isEmpty() ? el.label : el.str("title");
        if (!title.isEmpty()) text(title, w / 2, (bar - Layout.lineHeight(13)) / 2, 13, INK, true);
        double y = bodyTop;
        org.json.JSONArray raw = el.props.optJSONArray("lines");
        int n = 0;
        if (raw != null) for (int i = 0; i < raw.length() && n < 5; i++) {
            String line = raw.optString(i);
            if (line.isBlank()) continue;
            text(line, 16, y, 14, n == 0 ? INK : MUTED, false);
            y += Layout.lineHeight(14) + 6;
            n++;
        }
        int skeleton = (int) Math.max(0, Math.min(6, el.num("rows", n == 0 ? 3 : 0)));
        if (skeleton > 0) {
            double[] frac = {0.82, 0.64, 0.74, 0.5, 0.7, 0.58};
            Path sk = new Path();
            double total = 0;
            for (int k = 0; k < skeleton; k++) total += Rough.line(sk, 16, y + 9 + k * 18, 16 + (w - 32) * frac[k], y + 9 + k * 18, new Rough.Rng(id + ".sk" + k), 0.2);
            stroke(sk, total, MUTED, 3.0, 0);
        }
        double[] button = b.areas.get("button");
        if (button != null) {
            rect(button[0], button[1], button[2], button[3], ".button", ACCENT, 1.8, PAPER, button[3] / 2);
            text(el.str("button"), button[0] + button[2] / 2, button[1] + (button[3] - Layout.lineHeight(13)) / 2, 13, ACCENT, true);
        }
    }

    private static void tokenKey(Prop prop, Board.Element el, Layout.Box b, int col) {
        Ink base = new Ink(prop.base, el.id), front = new Ink(prop.front, el.id), back = new Ink(prop.back, el.id);
        boolean key = "key".equals(el.str("style"));
        String scope = el.str("scope").isEmpty() ? el.label : el.str("scope");
        double w = b.w, h = b.h;
        if (!key) {
            base.rect(0, 0, w, h, ".edge", col, 2.4, PAPER, 10);
            double cx = w * 0.1, cy = h * 0.3, cw = w * 0.22, ch = h * 0.32;
            front.rect(cx, cy, cw, ch, ".chip", ACCENT, 1.6, WASH, 4);
            Path traces = new Path();
            double total = Rough.line(traces, cx, cy + ch / 3, cx + cw, cy + ch / 3, new Rough.Rng(el.id + ".t0"), 0.1)
                    + Rough.line(traces, cx, cy + 2 * ch / 3, cx + cw, cy + 2 * ch / 3, new Rough.Rng(el.id + ".t1"), 0.1)
                    + Rough.line(traces, cx + cw / 2, cy, cx + cw / 2, cy + ch, new Rough.Rng(el.id + ".t2"), 0.1);
            front.stroke(traces, total, ACCENT, 1.0, 0);
            Path waves = new Path();
            double wl = 0;
            for (int k = 0; k < 3; k++) {
                double r = 6 + k * 6;
                wl += Rough.smooth(waves, new double[][]{{w * 0.8 - r * 0.3, h * 0.46 - r}, {w * 0.8 + r * 0.5, h * 0.46}, {w * 0.8 - r * 0.3, h * 0.46 + r}});
            }
            front.stroke(waves, wl, INK, 1.4, 0);
            if (!scope.isEmpty()) front.text(scope, cx, h - Layout.lineHeight(13) - 8, 13, INK, false);
        } else {
            double kh = Math.round(w * 0.42 * 10) / 10.0, r = kh * 0.42, sh = kh * 0.16, x0 = 2 * r + 2;
            base.ellipse(r + 2, kh / 2, r, r, ".bow", col, 2.6, PAPER, 0.08);
            base.dot(r + 2, kh / 2, r * 0.36, ".hole", col, 0, 2.0);
            Path shaft = new Path();
            double sl = Rough.line(shaft, x0, kh / 2 - sh / 2, w - 4, kh / 2 - sh / 2, new Rough.Rng(el.id + ".s1"), 0.3)
                    + Rough.line(shaft, x0, kh / 2 + sh / 2, w * 0.62, kh / 2 + sh / 2, new Rough.Rng(el.id + ".s2"), 0.3)
                    + Rough.line(shaft, w - 4, kh / 2 - sh / 2, w - 4, kh / 2 + sh / 2, new Rough.Rng(el.id + ".s3"), 0.1);
            base.stroke(shaft, sl, col, 2.4, 0);
            double tx0 = w * 0.62, yb = kh / 2 + sh / 2, span = w - 4 - tx0;
            Path teeth = new Path();
            base.stroke(teeth, Rough.polyline(teeth, new double[][]{{tx0, yb}, {tx0, yb + kh * 0.2}, {tx0 + span * 0.3, yb + kh * 0.2},
                    {tx0 + span * 0.3, yb + kh * 0.1}, {tx0 + span * 0.6, yb + kh * 0.1}, {tx0 + span * 0.6, yb + kh * 0.24},
                    {w - 4, yb + kh * 0.24}, {w - 4, yb}}, new Rough.Rng(el.id + ".teeth"), 0.2, false), col, 2.2, 0);
            if (!scope.isEmpty()) front.text(scope, w / 2, kh + 4, 13, INK, true);
            h = kh;
        }
        // The back: what the key turns into when it is revoked or expires (flip to show it).
        Path hatch = new Path();
        back.stroke(hatch, Rough.hachure(hatch, 6, 6, w - 6, h - 6, 45, 9, new Rough.Rng(el.id + ".hatch"), false), MUTED, 1.0, 0).hatch = true;
        back.line(8, 8, w - 8, h - 8, ".void", ACCENT, 2.6, 0.4);
        String backText = el.str("back");
        if (!backText.isEmpty()) back.text(backText, w / 2, (key ? b.h : h) - Layout.lineHeight(14) - 6, 14, ACCENT, true);
    }

    private void appIcon(Board.Element el, Layout.Box b, int col) {
        double s = Math.max(32, Math.min(160, el.num("size", 64)));
        String badge = el.str("badge");
        double br = s * 0.17, top = badge.isEmpty() ? 0 : br * 0.6, ox = b.fx;
        rect(ox, top, s, s, ".tile", col, 2.2, "wash".equals(el.str("fill")) ? WASH : PAPER, s * 0.24);
        String glyph = el.str("glyph");
        if (glyph.isEmpty() && !el.label.isEmpty()) glyph = el.label.substring(0, el.label.offsetByCodePoints(0, 1));
        if (glyph.isEmpty()) glyph = "·";
        double gs = s * (glyph.codePointCount(0, glyph.length()) <= 1 ? 0.42 : 0.3);
        text(glyph, ox + s / 2, top + (s - Layout.lineHeight(gs)) / 2, gs, col, true);
        if (!badge.isEmpty()) {
            dot(ox + s - br * 0.4, br, br, ".badge", ACCENT, ACCENT, 1.4);
            double bs = Math.max(10, br * 1.1);
            text(badge, ox + s - br * 0.4, br - Layout.lineHeight(bs) / 2, bs, PAPER, true);
        }
        labelBelow(el, b, 12, INK);
    }

    private void packet(Board.Element el, Layout.Box b, int col) {
        if ("envelope".equals(el.str("style"))) {
            double ox = b.fx;
            rect(ox, 0, 52, 34, ".envelope", col, 2.0, PAPER, 3);
            Path flap = new Path();
            stroke(flap, Rough.polyline(flap, new double[][]{{ox + 2, 3}, {ox + 26, 34 * 0.58}, {ox + 50, 3}}, new Rough.Rng(id + ".flap"), 0.2, false), col, 1.6, 0);
            labelBelow(el, b, 12, INK);
            return;
        }
        String t = el.text().isEmpty() ? "数据" : el.text();
        double h = 28, w = b.w - 16;
        Path speed = new Path();
        double sl = Rough.line(speed, 14, h * 0.35, 2, h * 0.35, new Rough.Rng(id + ".sp1"), 0.1) + Rough.line(speed, 12, h * 0.65, 4, h * 0.65, new Rough.Rng(id + ".sp2"), 0.1);
        stroke(speed, sl, MUTED, 1.4, 0);
        rect(16, 0, w, h, ".capsule", col, 2.0, WASH, h / 2);
        dot(16 + 15, h / 2, 4.5, ".core", ACCENT, ACCENT, 1.2);
        text(t, 16 + 26, (h - Layout.lineHeight(13)) / 2, 13, INK, false);
    }

    private void tapRing(Board.Element el, Layout.Box b) {
        double r = b.px;
        int c = el.props.has("color") ? color(el.color) : ACCENT;
        dot(r, r, r * 0.62, ".ring", c, 0, 2.2);
        dot(r + r * 0.5, r + r * 0.5, r * 0.2, ".finger", c, c, 1.4);
        Part ripple = ellipse(r, r, r, r, ".ripple", c, 1.3, 0, 0.1);
        ripple.dashed = false;
        if (!el.label.isEmpty()) text(el.label, r + r * 0.8, r + r * 0.72, 12, c, false);
    }

    private void person(Board.Element el, Layout.Box b, int col) {
        double ox = b.fx;
        ellipse(ox + 30, 16, 14, 14, ".head", col, 2.2, PAPER, 0.1);
        String pose = el.str("pose");
        double[][] segs = {{30, 30, 30, 72}, {30, 72, 14, 104}, {30, 72, 46, 104}, {30, 42, 10, 62},
                pose.equals("wave") ? new double[]{30, 42, 52, 18} : pose.equals("point") ? new double[]{30, 42, 60, 40}
                        : pose.equals("think") ? new double[]{30, 42, 40, 26} : new double[]{30, 42, 50, 62}};
        String[] names = {".body", ".leg-l", ".leg-r", ".arm-l", ".arm-r"};
        for (int i = 0; i < segs.length; i++) line(ox + segs[i][0], segs[i][1], ox + segs[i][2], segs[i][3], names[i], col, 2.2, 1);
        labelBelow(el, b, 15, col);
    }

    private void table(Board.Element el, Layout.Box b, int col) {
        double w = b.fw, h = b.fh;
        if ("rect".equals(el.str("shape"))) {
            rect(0, 0, w, h, ".rim", col, 3.0, PAPER, 28);
            rect(18, 18, w - 36, h - 36, ".felt", MUTED, 1.6, 0, 18);
            if (!el.label.isEmpty()) text(el.label, w - Layout.width(el.label, 16) - 24, h + 8, 16, MUTED, false);
        } else {
            ellipse(w / 2, h / 2, w / 2, h / 2, ".rim", col, 3.0, PAPER, 0.06);
            ellipse(w / 2, h / 2, w / 2 - 20, h / 2 - 18, ".felt", MUTED, 1.6, 0, 0.04);
            double a = Math.toRadians(38);
            if (!el.label.isEmpty()) text(el.label, w / 2 + w / 2 * Math.cos(a) + 10, h / 2 + h / 2 * Math.sin(a) + 6, 16, MUTED, false);
        }
    }

    // ------------------------------------------------------------------ drawing

    static final class Pens {
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
        final PathMeasure measure = new PathMeasure();
        final Path segment = new Path();
        final DashPathEffect dash = new DashPathEffect(new float[]{9f, 7f}, 0);

        Pens() {
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            fill.setStyle(Paint.Style.FILL);
            text.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            text.setSubpixelText(true);
        }
    }

    /**
     * Draws one prop at its state: transform around the pivot, opacity, the face a flip shows, and the pen
     * progress. {@code highlight} rings it in vermilion (a checkpoint choice pointing at it).
     */
    static void draw(Canvas canvas, Pens pens, Prop prop, Layout.Box box, Timeline.State state, boolean highlight) {
        if (state == null || state.p <= 0 || state.opacity <= 0.001) return;
        int save = canvas.save();
        if (!prop.world) {
            canvas.translate((float) (box.x + state.tx), (float) (box.y + state.ty));
            canvas.translate((float) box.px, (float) box.py);
            if (state.rotate != 0) canvas.rotate((float) state.rotate);
            if (state.scaleX != 1 || state.scaleY != 1) canvas.scale((float) Math.max(0.001, state.scaleX), (float) state.scaleY);
            canvas.translate((float) -box.px, (float) -box.py);
        }
        int alpha = (int) Math.round(255 * Math.max(0, Math.min(1, state.opacity)));
        if (alpha < 255) canvas.saveLayerAlpha(null, alpha);
        if (highlight && !prop.world) {
            pens.stroke.setColor(0x55C83E2B);
            pens.stroke.setStrokeWidth(10f);
            pens.stroke.setPathEffect(null);
            canvas.drawRoundRect((float) box.fx - 8, (float) box.fy - 8, (float) (box.fx + box.fw + 8), (float) (box.fy + box.fh + 8), 14f, 14f, pens.stroke);
        }
        List<Part> parts = new ArrayList<>(prop.base);
        if (prop.hasFaces()) parts.addAll(state.back ? prop.back : prop.front);
        float total = 0;
        for (Part part : parts) total += part.weight();
        float budget = (float) (state.p * total);
        for (Part part : parts) {
            float wgt = part.weight();
            float q = Math.max(0, Math.min(1, budget / wgt));
            budget -= wgt;
            if (q <= 0) break;
            if (part.text != null) drawText(canvas, pens, part, q);
            else drawStroke(canvas, pens, part, q);
        }
        canvas.restoreToCount(save);
    }

    private static void drawStroke(Canvas canvas, Pens pens, Part part, float q) {
        if (part.fill != 0 && q > 0.15f) {
            pens.fill.setColor(part.fill);
            pens.fill.setAlpha((int) (Math.min(1, (q - 0.15f) / 0.6f) * Color.alpha(part.fill)));
            canvas.drawPath(part.path, pens.fill);
        }
        pens.stroke.setColor(part.color);
        pens.stroke.setStrokeWidth(part.width);
        pens.stroke.setPathEffect(part.dashed ? pens.dash : null);
        if (q >= 1) { canvas.drawPath(part.path, pens.stroke); return; }
        // Partial: walk the contours and keep the first q of the total length (the pen is still moving).
        pens.measure.setPath(part.path, false);
        float sum = 0;
        do sum += pens.measure.getLength(); while (pens.measure.nextContour());
        float left = sum * q;
        pens.measure.setPath(part.path, false);
        do {
            float len = pens.measure.getLength();
            if (left <= 0) break;
            pens.segment.reset();
            pens.measure.getSegment(0, Math.min(len, left), pens.segment, true);
            canvas.drawPath(pens.segment, pens.stroke);
            left -= len;
        } while (pens.measure.nextContour());
    }

    private static void drawText(Canvas canvas, Pens pens, Part part, float q) {
        pens.text.setColor(part.color);
        pens.text.setTextSize(part.size);
        String value = part.text;
        int count = value.codePointCount(0, value.length());
        int shown = Math.max(1, (int) Math.ceil(count * q));
        String visible = value.substring(0, value.offsetByCodePoints(0, Math.min(count, shown)));
        float full = pens.text.measureText(value);
        float x = part.center ? part.x - full / 2 : part.x;
        float baseline = part.y + part.size * 0.98f;
        canvas.drawText(visible, x, baseline, pens.text);
    }

    private static final class Color {
        static int alpha(int c) { return (c >>> 24) & 0xFF; }
    }
}
