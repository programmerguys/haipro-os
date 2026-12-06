package org.haipro.inkboard;

import android.graphics.Path;
import java.nio.charset.StandardCharsets;

/**
 * Hand-drawn ink strokes, ported from Renma's Ink Compiler ({@code line_d}, {@code rect_d}, {@code ellipse_d},
 * {@code arrowhead_d}, {@code hachure_lines}): a mulberry32 generator seeded with the FNV-1a hash of the prop's id,
 * so the same prop wobbles the same way on every frame and every launch. Each builder appends to a {@link Path}
 * and returns the stroke's nominal length (used to share a prop's pen time across its strokes).
 */
final class Rough {
    private Rough() {}

    static final class Rng {
        private int state;

        Rng(String seed) {
            int h = 0x811C9DC5;
            for (byte b : seed.getBytes(StandardCharsets.UTF_8)) { h ^= (b & 0xFF); h *= 0x01000193; }
            state = h == 0 ? 1 : h;
        }

        double next() {
            state += 0x6D2B79F5;
            int t = state;
            t = (t ^ (t >>> 15)) * (t | 1);
            t ^= t + ((t ^ (t >>> 7)) * (t | 61));
            return ((t ^ (t >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
        }

        double jitter(double amount) { return (next() * 2 - 1) * amount; }
    }

    static float f(double v) { return (float) v; }

    static double line(Path path, double x0, double y0, double x1, double y1, Rng rng, double wobble) {
        double length = Math.hypot(x1 - x0, y1 - y0);
        double bow = Math.min(2.4, length * 0.012) * wobble;
        double mx = (x0 + x1) / 2, my = (y0 + y1) / 2;
        double nx = length == 0 ? 0 : -(y1 - y0) / length, ny = length == 0 ? 0 : (x1 - x0) / length;
        double off = rng.jitter(bow);
        double sx = x0 + rng.jitter(0.6 * wobble), sy = y0 + rng.jitter(0.6 * wobble);
        double ex = x1 + rng.jitter(0.6 * wobble), ey = y1 + rng.jitter(0.6 * wobble);
        path.moveTo(f(sx), f(sy));
        path.quadTo(f(mx + nx * off), f(my + ny * off), f(ex), f(ey));
        return length;
    }

    static double polyline(Path path, double[][] pts, Rng rng, double wobble, boolean closed) {
        if (pts.length < 2) return 0;
        double length = 0;
        double fx = pts[0][0] + rng.jitter(wobble), fy = pts[0][1] + rng.jitter(wobble);
        path.moveTo(f(fx), f(fy));
        double px = fx, py = fy;
        for (int i = 1; i < pts.length; i++) {
            double x = pts[i][0] + rng.jitter(wobble), y = pts[i][1] + rng.jitter(wobble);
            path.lineTo(f(x), f(y));
            length += Math.hypot(x - px, y - py);
            px = x; py = y;
        }
        if (closed) { path.lineTo(f(fx), f(fy)); length += Math.hypot(fx - px, fy - py); }
        return length;
    }

    static double rect(Path path, double x, double y, double w, double h, Rng rng, double radius) {
        if (radius > 0) {
            double r = Math.min(radius, Math.min(w / 2, h / 2));
            path.moveTo(f(x + r + rng.jitter(0.7)), f(y + rng.jitter(0.7)));
            path.lineTo(f(x + w - r + rng.jitter(0.7)), f(y + rng.jitter(0.7)));
            path.quadTo(f(x + w), f(y), f(x + w + rng.jitter(0.7)), f(y + r + rng.jitter(0.7)));
            path.lineTo(f(x + w + rng.jitter(0.7)), f(y + h - r + rng.jitter(0.7)));
            path.quadTo(f(x + w), f(y + h), f(x + w - r + rng.jitter(0.7)), f(y + h + rng.jitter(0.7)));
            path.lineTo(f(x + r + rng.jitter(0.7)), f(y + h + rng.jitter(0.7)));
            path.quadTo(f(x), f(y + h), f(x + rng.jitter(0.7)), f(y + h - r + rng.jitter(0.7)));
            path.lineTo(f(x + rng.jitter(0.7)), f(y + r + rng.jitter(0.7)));
            path.quadTo(f(x), f(y), f(x + r + 2 + rng.jitter(0.7)), f(y + rng.jitter(0.7)));
            return 2 * (w + h);
        }
        double[][] c = {{x, y}, {x + w, y}, {x + w, y + h}, {x, y + h}};
        boolean first = true;
        for (int i = 0; i < 4; i++) {
            double ax = c[i][0], ay = c[i][1], bx = c[(i + 1) % 4][0], by = c[(i + 1) % 4][1];
            double over = i == 3 ? 3 : 0, dx = bx - ax, dy = by - ay, n = Math.hypot(dx, dy);
            if (n == 0) n = 1;
            double ex = bx + dx / n * over, ey = by + dy / n * over;
            double length = Math.hypot(ex - ax, ey - ay);
            double bow = Math.min(2.4, length * 0.012) * 0.8;
            double mx = (ax + ex) / 2, my = (ay + ey) / 2, nx = -(ey - ay) / (length == 0 ? 1 : length), ny = (ex - ax) / (length == 0 ? 1 : length);
            double off = rng.jitter(bow);
            double sx = ax + rng.jitter(0.48), sy = ay + rng.jitter(0.48);
            double tx = ex + rng.jitter(0.48), ty = ey + rng.jitter(0.48);
            if (first) { path.moveTo(f(sx), f(sy)); first = false; } else path.lineTo(f(sx), f(sy));
            path.quadTo(f(mx + nx * off), f(my + ny * off), f(tx), f(ty));
        }
        return 2 * (w + h);
    }

    static double ellipse(Path path, double cx, double cy, double rx, double ry, Rng rng, double overshoot, double wobble) {
        double start = rng.next() * Math.PI * 2, span = Math.PI * 2 * (1 + overshoot);
        int n = 8;
        double[][] pts = new double[n + 1][3];
        for (int k = 0; k <= n; k++) {
            double a = start + span * k / n, jr = 1 + rng.jitter(0.018 * wobble);
            pts[k][0] = cx + rx * jr * Math.cos(a);
            pts[k][1] = cy + ry * jr * Math.sin(a);
            pts[k][2] = a;
        }
        path.moveTo(f(pts[0][0]), f(pts[0][1]));
        double kappa = 4.0 / 3 * Math.tan(span / n / 4);
        for (int k = 0; k < n; k++) {
            double x0 = pts[k][0], y0 = pts[k][1], a0 = pts[k][2], x1 = pts[k + 1][0], y1 = pts[k + 1][1], a1 = pts[k + 1][2];
            path.cubicTo(f(x0 - kappa * rx * Math.sin(a0)), f(y0 + kappa * ry * Math.cos(a0)),
                    f(x1 + kappa * rx * Math.sin(a1)), f(y1 - kappa * ry * Math.cos(a1)), f(x1), f(y1));
        }
        return Math.PI * (3 * (rx + ry) - Math.sqrt((3 * rx + ry) * (rx + 3 * ry))) * (1 + overshoot);
    }

    static double dot(Path path, double cx, double cy, double r, String seed) {
        return ellipse(path, cx, cy, r, r, new Rng(seed), 0.04, 0.3);
    }

    static double arrowhead(Path path, double x0, double y0, double x1, double y1, Rng rng, double size) {
        double a = Math.atan2(y1 - y0, x1 - x0);
        path.moveTo(f(x1 - size * Math.cos(a - 0.45) + rng.jitter(0.5)), f(y1 - size * Math.sin(a - 0.45) + rng.jitter(0.5)));
        path.lineTo(f(x1), f(y1));
        path.lineTo(f(x1 - size * Math.cos(a + 0.45) + rng.jitter(0.5)), f(y1 - size * Math.sin(a + 0.45) + rng.jitter(0.5)));
        return size * 2;
    }

    /** Parallel hatch lines across a box (or the ellipse inscribed in it), Renma's {@code hachure_lines}. */
    static double hachure(Path path, double x0, double y0, double x1, double y1, double angleDeg, double gap, Rng rng, boolean ellipse) {
        double cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, a = Math.toRadians(angleDeg);
        double dx = Math.cos(a), dy = Math.sin(a), nx = -dy, ny = dx, half = Math.hypot(x1 - x0, y1 - y0) / 2, total = 0;
        for (double o = -half; o <= half; o += gap) {
            double px = cx + nx * o, py = cy + ny * o;
            double[] seg = clip(px, py, dx, dy, x0, y0, x1, y1, ellipse);
            if (seg == null) continue;
            total += line(path, seg[0], seg[1], seg[2], seg[3], rng, 0.4);
        }
        return total;
    }

    private static double[] clip(double px, double py, double dx, double dy, double x0, double y0, double x1, double y1, boolean ellipse) {
        double t0 = -1e9, t1 = 1e9;
        if (ellipse) {
            double cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, rx = (x1 - x0) / 2, ry = (y1 - y0) / 2;
            double ox = (px - cx) / rx, oy = (py - cy) / ry, vx = dx / rx, vy = dy / ry;
            double A = vx * vx + vy * vy, B = 2 * (ox * vx + oy * vy), C = ox * ox + oy * oy - 1, D = B * B - 4 * A * C;
            if (D <= 0) return null;
            double s = Math.sqrt(D);
            t0 = (-B - s) / (2 * A); t1 = (-B + s) / (2 * A);
        } else {
            double[] p = {px, py}, d = {dx, dy}, lo = {x0, y0}, hi = {x1, y1};
            for (int i = 0; i < 2; i++) {
                if (Math.abs(d[i]) < 1e-9) { if (p[i] < lo[i] || p[i] > hi[i]) return null; continue; }
                double a = (lo[i] - p[i]) / d[i], b = (hi[i] - p[i]) / d[i];
                t0 = Math.max(t0, Math.min(a, b)); t1 = Math.min(t1, Math.max(a, b));
            }
            if (t1 - t0 < 2) return null;
        }
        return new double[]{px + dx * t0, py + dy * t0, px + dx * t1, py + dy * t1};
    }

    /** Catmull-Rom through the points, Renma's {@code smooth_d}. */
    static double smooth(Path path, double[][] pts) {
        if (pts.length < 2) return 0;
        path.moveTo(f(pts[0][0]), f(pts[0][1]));
        double length = 0;
        for (int i = 0; i < pts.length - 1; i++) {
            double[] p0 = i > 0 ? pts[i - 1] : pts[i], p1 = pts[i], p2 = pts[i + 1], p3 = i + 2 < pts.length ? pts[i + 2] : p2;
            path.cubicTo(f(p1[0] + (p2[0] - p0[0]) / 6), f(p1[1] + (p2[1] - p0[1]) / 6),
                    f(p2[0] - (p3[0] - p1[0]) / 6), f(p2[1] - (p3[1] - p1[1]) / 6), f(p2[0]), f(p2[1]));
            length += Math.hypot(p2[0] - p1[0], p2[1] - p1[1]);
        }
        return length;
    }
}
