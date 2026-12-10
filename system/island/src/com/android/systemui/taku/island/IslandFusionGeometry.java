/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

/**
 * The island-native Fusion line, hint and idle plate as pure numbers (FM-C1, contract 2.4–2.6): where each part sits
 * relative to the camera and what the line looks like at a given time. No Android types, so the host tests run it
 * ({@code IslandFusionGeometryTest}); {@code IslandFusionLine}, {@code IslandFusionHint} and {@code IslandFusionPlate}
 * only paint what it returns.
 *
 * <p>Every length is in pixels: {@link Spec} carries the dp values ({@code IslandFusionTokens}, with the
 * {@code systemui.island.fusion.params} overrides) and the display density. The origin is the camera centre
 * {@code (cx, cy)} in the host view's own pixels ({@code IslandCameraGeometry.locate}).
 *
 * <p>Line semantics (contract 2.7.1–2.7.2): the steady colour is always {@code brand}. {@code tone} names a flash:
 * whenever the line enters a state whose tone is {@code green} or {@code error} (a new mode or a new tone), it shows
 * that colour for {@link Spec#flashHoldMs}, then crosses to brand by {@link Spec#flashMs}; {@code brand} never flashes.
 * {@code lit} is the done state: full width, the done halo, and it goes dark at its deadline (10 s, kept across a
 * SystemUI restart by the {@code fusion/lit} state cell).
 */
public final class IslandFusionGeometry {
    public static final String SWEEP = "sweep", PROGRESS = "progress", SOLID = "solid", LIT = "lit", OFF = "off";
    public static final String BRAND = "brand", GREEN = "green", ERROR = "error";
    /** A lit line goes dark this long after SystemUI first draws it (contract 2.7.2, {@code doneLitMs} default). */
    public static final long LIT_MS = 10_000L;
    /** The camera tap target: at least the 44 dp minimum touch target, rounded up to a 48 dp square. */
    public static final float TARGET_DP = 48f;
    /** The hint's shape exits as its entry reversed at 0.7 of the duration (contract 2.5, 补定); the line's fade does not. */
    public static final float EXIT_FACTOR = 0.7f;

    private IslandFusionGeometry() {}

    /** Token and parameter values; lengths in dp, durations in ms, colours ARGB. */
    public static final class Spec {
        public final float density;
        public float lineWidth = 76, lineHeight = 2, lineRadius = 1, lineOffsetY = 15;
        public float sweepFraction = 0.36f, progressMinFraction = 0.08f;
        public float haloWidth = 76, haloHeight = 10, haloOffsetY = 17, haloOpacityRunning = 0.26f, haloOpacityDone = 0.42f;
        public float windowWidth = 104, windowHeight = 24, windowOffsetX = -52, windowOffsetY = 6;
        public float hintHeight = 70, hintMinWidth = 184, hintMaxWidth = 320, hintTextPadding = 52, hintRadius = 26;
        public float hintOffsetY = -18, hintTextCenterY = 28, hintCheck = 18, hintCheckGap = 7, capsuleHeight = 32;
        public float plateWidth = 124, plateHeight = 36, plateRadius = 18;
        public float eyeWidth = 5, eyeHeight = 12, eyeRadius = 3, eyeGap = 12, eyeSquash = 0.12f, eyeShift = 3;
        public long lineFadeMs = 200, sweepMs = 1300, progressMs = 300, flashMs = 1000, flashHoldMs = 550, haloFadeMs = 300;
        public long morphMs = 320, contentInDelayMs = 100, contentInMs = 240, contentOutMs = 160, reducedFadeMs = 120;
        /** Idle blink period; {@code blinkMs} is one way of the thinking glance (board: 0.9 s alternate). */
        public long blinkPeriodMs = 5200, blinkMs = 900;
        public float[] ease = {0.2f, 0.7f, 0.3f, 1f}, drawer = {0.22f, 1f, 0.36f, 1f};
        public int brand = 0xFFFF5A1F, green = 0xFF64CE74, error = 0xFFCC2A4A;

        public Spec(float density) {
            this.density = density;
        }

        float px(float dp) {
            return dp * density;
        }

        int tone(String tone) {
            return GREEN.equals(tone) ? green : ERROR.equals(tone) ? error : brand;
        }
    }

    /** An axis-aligned rectangle in pixels. */
    public static final class Box {
        public final float left, top, right, bottom;

        public Box(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() {
            return right - left;
        }

        public float height() {
            return bottom - top;
        }

        public float centerX() {
            return (left + right) / 2;
        }

        public float centerY() {
            return (top + bottom) / 2;
        }

        public boolean contains(float x, float y) {
            return x >= left && x <= right && y >= top && y <= bottom;
        }

        public Box offset(float dx, float dy) {
            return new Box(left + dx, top + dy, right + dx, bottom + dy);
        }

        static Box union(Box... boxes) {
            float l = Float.MAX_VALUE, t = Float.MAX_VALUE, r = -Float.MAX_VALUE, b = -Float.MAX_VALUE;
            for (Box x : boxes) {
                l = Math.min(l, x.left);
                t = Math.min(t, x.top);
                r = Math.max(r, x.right);
                b = Math.max(b, x.bottom);
            }
            return new Box(l, t, r, b);
        }

        @Override
        public String toString() {
            return "[" + left + "," + top + " " + right + "," + bottom + "]";
        }
    }

    // ------------------------------------------------------------------------------------------------ positions (2.6)

    /** The track: left = cx − 38, top = cy + 15, 76 × 2. */
    public static Box line(Spec s, float cx, float cy) {
        float w = s.px(s.lineWidth);
        float top = cy + s.px(s.lineOffsetY);
        return new Box(cx - w / 2, top, cx + w / 2, top + s.px(s.lineHeight));
    }

    /** The halo ellipse: centre (cx, cy + 17), 76 × 10 (its blur spills past these bounds). */
    public static Box halo(Spec s, float cx, float cy) {
        float w = s.px(s.haloWidth), h = s.px(s.haloHeight), y = cy + s.px(s.haloOffsetY);
        return new Box(cx - w / 2, y - h / 2, cx + w / 2, y + h / 2);
    }

    /** Home's line window, 104 × 24 at (cx − 52, cy + 6): where the line and its halo may draw. */
    public static Box window(Spec s, float cx, float cy) {
        float left = cx + s.px(s.windowOffsetX), top = cy + s.px(s.windowOffsetY);
        return new Box(left, top, left + s.px(s.windowWidth), top + s.px(s.windowHeight));
    }

    /** The optional idle plate: 124 × 36, centred on the camera. */
    public static Box plate(Spec s, float cx, float cy) {
        float w = s.px(s.plateWidth), h = s.px(s.plateHeight);
        return new Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
    }

    /**
     * The plate's two eyes (5 × 12, 12 apart, centred on the camera), squashed vertically to {@code squash} of their
     * height about their centre and shifted sideways by {@code shiftDp}.
     */
    public static Box[] eyes(Spec s, float cx, float cy, float squash, float shiftDp) {
        float w = s.px(s.eyeWidth), h = s.px(s.eyeHeight) * clamp(squash, 0, 1), gap = s.px(s.eyeGap), dx = s.px(shiftDp);
        return new Box[]{
            new Box(cx - gap / 2 - w + dx, cy - h / 2, cx - gap / 2 + dx, cy + h / 2),
            new Box(cx + gap / 2 + dx, cy - h / 2, cx + gap / 2 + w + dx, cy + h / 2),
        };
    }

    /** The camera region as a tap target ({@code tapTarget: "camera"}). */
    public static Box cameraTarget(Spec s, float cx, float cy) {
        float half = s.px(TARGET_DP) / 2;
        return new Box(cx - half, cy - half, cx + half, cy + half);
    }

    /** The island's Fusion view: everything above, so one view draws the plate, line and halo and takes the tap. */
    public static Box view(Spec s, float cx, float cy) {
        return Box.union(plate(s, cx, cy), window(s, cx, cy), cameraTarget(s, cx, cy), halo(s, cx, cy));
    }

    /** The view's box clipped to a host of height {@code hostHeight} (the status bar window ends there). */
    public static Box clipped(Box box, float hostHeight) {
        return new Box(box.left, Math.max(0, box.top), box.right, Math.min(hostHeight, box.bottom));
    }

    /** The whole 2 dp line is inside the host: the halo may be cut, the line itself never. */
    public static boolean lineFits(Spec s, float cy, float hostHeight) {
        return cy + s.px(s.lineOffsetY) >= 0 && cy + s.px(s.lineOffsetY + s.lineHeight) <= hostHeight;
    }

    /** Hint width: max(184, text + 52 [+ check 18 + gap 7]), at most 320 (contract 2.4). */
    public static float hintWidth(Spec s, float textWidthPx, boolean check) {
        float content = textWidthPx + s.px(s.hintTextPadding) + (check ? s.px(s.hintCheck + s.hintCheckGap) : 0);
        return clamp(content, s.px(s.hintMinWidth), s.px(s.hintMaxWidth));
    }

    /** Room left for the hint's text at {@link #hintWidth}'s ceiling; longer text is ellipsized to it. */
    public static float hintTextRoom(Spec s, boolean check) {
        return s.px(s.hintMaxWidth - s.hintTextPadding) - (check ? s.px(s.hintCheck + s.hintCheckGap) : 0);
    }

    /** The one-line hint, centred on cx: top = cy − 18, height 70; its text centre is at cy + 28. */
    public static Box hint(Spec s, float cx, float cy, float width) {
        float top = cy + s.px(s.hintOffsetY);
        return new Box(cx - width / 2, top, cx + width / 2, top + s.px(s.hintHeight));
    }

    public static float hintTextCenterY(Spec s, float cy) {
        return cy + s.px(s.hintTextCenterY);
    }

    /** Where the hint grows from: a 32 dp circle on the camera (the capsule's height). */
    public static Box hintSeed(Spec s, float cx, float cy) {
        float r = s.px(s.capsuleHeight) / 2;
        return new Box(cx - r, cy - r, cx + r, cy + r);
    }

    // ------------------------------------------------------------------------------------------------ the line

    /** What the line looks like at one moment. Fractions are of the track's width. */
    public static final class Frame {
        public final float start, width, lineAlpha, haloAlpha;
        public final int color;
        /** The track (white 16 %) is drawn: only on a black backing, the capsule or the plate. */
        public final boolean track;
        /** Another frame differs from this one: keep invalidating. */
        public final boolean animating;

        Frame(float start, float width, int color, float lineAlpha, float haloAlpha, boolean track, boolean animating) {
            this.start = start;
            this.width = width;
            this.color = color;
            this.lineAlpha = lineAlpha;
            this.haloAlpha = haloAlpha;
            this.track = track;
            this.animating = animating;
        }

        public boolean visible() {
            return lineAlpha > 0 || haloAlpha > 0;
        }
    }

    /**
     * The line's state machine, fed by the presenter on every render ({@link #update}) and read by the view on every
     * frame ({@link #frame}). Times are {@code SystemClock.uptimeMillis()}-like and only ever compared with each other.
     * Not thread-safe: SystemUI's main thread only.
     */
    public static final class Line {
        private final Spec spec;
        /** What is drawn: {@link #OFF} while hidden, else the activity's mode. Sweep phase and fades follow this. */
        private String mode = OFF;
        private String tone = BRAND;
        /** The activity's own mode and tone, hidden or not: only a change here flashes (a hide → show never does). */
        private String wireMode = OFF;
        private String wireTone = BRAND;
        private float value = Float.NaN;
        private boolean reduced;
        private long modeAt = Long.MIN_VALUE / 4;
        private long flashAt = Long.MIN_VALUE / 4;
        private int flashColor;
        private float widthFrom = 1, widthTo = 1;
        private long widthAt = Long.MIN_VALUE / 4;
        private float alphaFrom, alphaTo;
        private long alphaAt = Long.MIN_VALUE / 4;
        private float haloFrom, haloTo;
        private long haloAt = Long.MIN_VALUE / 4;
        private float lastStart = 0;

        public Line(Spec spec) {
            this.spec = spec;
        }

        public String mode() {
            return mode;
        }

        public String tone() {
            return tone;
        }

        /** {@link #update(String, float, String, boolean, boolean, boolean, long)} for a line that is not hidden. */
        public void update(String mode, float value, String tone, boolean reduced, boolean resumed, long now) {
            update(mode, value, tone, false, reduced, resumed, now);
        }

        /**
         * The line SystemUI should draw now. {@code mode} is the activity's own mode, {@link #OFF} when there is no
         * line (no activity, or a lit line past its deadline); {@code value} is NaN when absent. {@code hidden}: the line
         * is covered (shade, heads-up, keyguard, card, landscape, status bar hidden) — it fades out and back in, but
         * that is not a change of state, so coming back never replays a flash. A real change while hidden flashes at
         * the moment it happened, so it is usually over by the time the line shows again. {@code resumed}: the state
         * is being picked up again after a restart, so it appears at once with no flash.
         */
        public void update(String mode, float value, String tone, boolean hidden, boolean reduced, boolean resumed,
                long now) {
            String w = mode == null ? OFF : mode;
            String t = tone == null ? BRAND : tone;
            String m = hidden ? OFF : w;
            this.reduced = reduced;
            boolean wireChanged = !w.equals(this.wireMode) || !t.equals(this.wireTone);
            float targetWidth = targetWidth(m, value);
            if (!m.equals(this.mode)) modeAt = now;
            if (!OFF.equals(w) && wireChanged && !BRAND.equals(t)) {
                flashAt = resumed ? now - spec.flashMs : now;
                flashColor = spec.tone(t);
            }
            if (!OFF.equals(m) && targetWidth != widthTo) {
                widthFrom = OFF.equals(this.mode) || resumed ? targetWidth : width(now);
                widthTo = targetWidth;
                widthAt = now;
            }
            float alpha = OFF.equals(m) ? 0 : 1;
            if (alpha != alphaTo) {
                alphaFrom = resumed ? alpha : lineAlpha(now);
                alphaTo = alpha;
                alphaAt = now;
            }
            float halo = OFF.equals(m) ? 0 : LIT.equals(m) ? spec.haloOpacityDone : spec.haloOpacityRunning;
            if (halo != haloTo) {
                haloFrom = resumed ? halo : haloAlpha(now);
                haloTo = halo;
                haloAt = now;
            }
            this.mode = m;
            this.tone = t;
            this.wireMode = w;
            this.wireTone = t;
            this.value = value;
        }

        /** Sweep and progress without a value draw the moving segment; the rest are a width from the left. */
        private boolean sweeping(String m, float v) {
            return SWEEP.equals(m) || (PROGRESS.equals(m) && Float.isNaN(v));
        }

        private float targetWidth(String m, float v) {
            if (OFF.equals(m)) return widthTo;
            if (sweeping(m, v)) return reduced ? 1 : spec.sweepFraction;
            if (PROGRESS.equals(m)) return Math.max(spec.progressMinFraction, clamp(v, 0, 1));
            return 1;
        }

        private float width(long now) {
            if (reduced) return widthTo;
            return lerp(widthFrom, widthTo, bezier(spec.ease, progress(now - widthAt, spec.progressMs)));
        }

        private float lineAlpha(long now) {
            // In and out both take lineFadeMs (contract 2.7: 200 ms); EXIT_FACTOR is for the hint's shape only.
            return lerp(alphaFrom, alphaTo, progress(now - alphaAt, fade()));
        }

        private long fade() {
            return reduced ? spec.reducedFadeMs : spec.lineFadeMs;
        }

        private float haloAlpha(long now) {
            return lerp(haloFrom, haloTo, progress(now - haloAt, reduced ? spec.reducedFadeMs : spec.haloFadeMs));
        }

        /** The colour at {@code now}: brand, or a flash (hold, then a cross to brand; reduced motion: hold only). */
        private int color(long now) {
            long e = now - flashAt;
            if (e < 0 || e >= spec.flashMs) return spec.brand;
            if (e < spec.flashHoldMs) return flashColor;
            if (reduced) return spec.brand;
            return mix(flashColor, spec.brand, bezier(spec.ease, (float) (e - spec.flashHoldMs) / (spec.flashMs - spec.flashHoldMs)));
        }

        /** The segment's start for a sweep: left to right in {@link Spec#sweepMs} on the ease curve, back the same way. */
        private float sweepStart(long now) {
            if (reduced) return 0;
            long period = Math.max(1, spec.sweepMs);
            long e = Math.floorMod(now - modeAt, 2 * period);
            float p = e < period ? (float) e / period : (float) (2 * period - e) / period;
            return bezier(spec.ease, p) * (1 - spec.sweepFraction);
        }

        public Frame frame(long now, boolean backed) {
            float alpha = lineAlpha(now), halo = haloAlpha(now);
            float width = width(now);
            boolean sweep = sweeping(mode, value) && !reduced;
            float start = OFF.equals(mode) ? lastStart : sweep ? sweepStart(now) : 0;
            if (!OFF.equals(mode)) lastStart = start;
            int color = color(now);
            boolean moving = (sweep && !OFF.equals(mode))
                || (alpha != alphaTo) || (halo != haloTo) || (width != widthTo)
                || (now - flashAt >= 0 && now - flashAt < spec.flashMs);
            return new Frame(start, width, color, alpha, halo, backed, moving);
        }
    }

    // ------------------------------------------------------------------------------------------------ hint and plate

    /** The hint's shape (0 = the camera seed, 1 = the full bar) and its content's opacity at {@code elapsed}. */
    public static final class HintFrame {
        public final float morph, contentAlpha;
        public final boolean done;

        HintFrame(float morph, float contentAlpha, boolean done) {
            this.morph = morph;
            this.contentAlpha = contentAlpha;
            this.done = done;
        }
    }

    /**
     * In: the shape grows from the camera in {@link Spec#morphMs} on the drawer curve; the text fades in after
     * {@link Spec#contentInDelayMs} over {@link Spec#contentInMs}. At {@code showMs} it leaves: text out in
     * {@link Spec#contentOutMs}, shape back in morph × 0.7. Reduced motion: no morph, a 120 ms fade each way.
     */
    public static HintFrame hint(Spec s, long elapsed, long showMs, boolean reduced) {
        if (reduced) {
            float in = progress(elapsed, s.reducedFadeMs);
            float out = 1 - progress(elapsed - showMs, s.reducedFadeMs);
            return new HintFrame(1, Math.min(in, out), elapsed >= showMs + s.reducedFadeMs);
        }
        long exit = (long) (s.morphMs * EXIT_FACTOR);
        if (elapsed < showMs) {
            float morph = bezier(s.drawer, progress(elapsed, s.morphMs));
            float content = progress(elapsed - s.contentInDelayMs, s.contentInMs);
            return new HintFrame(morph, content, false);
        }
        long e = elapsed - showMs;
        float content = 1 - progress(e, s.contentOutMs);
        float morph = 1 - bezier(s.drawer, progress(e, exit));
        return new HintFrame(morph, content, e >= Math.max(exit, s.contentOutMs));
    }

    /** The box between the seed and the full bar at {@code morph}, with its corner radius. */
    public static Box morph(Box seed, Box full, float morph) {
        return new Box(lerp(seed.left, full.left, morph), lerp(seed.top, full.top, morph),
            lerp(seed.right, full.right, morph), lerp(seed.bottom, full.bottom, morph));
    }

    public static float morphRadius(Spec s, float morph) {
        return lerp(s.px(s.capsuleHeight) / 2, s.px(s.hintRadius), morph);
    }

    /** CSS {@code ease-in-out}: the board's glance curve. */
    static final float[] EASE_IN_OUT = {0.42f, 0f, 0.58f, 1f};
    /** The board's blink keyframes: open until 94 % of the period, shut (12 %) at 97 %, open again at 100 %. */
    static final float BLINK_FROM = 0.94f, BLINK_SHUT = 0.97f;

    /**
     * The plate's eyes at {@code elapsed} (board: {@code .eyes i} animations). Idle: a blink every
     * {@link Spec#blinkPeriodMs}, the last 6 % of each period, down to 12 % of the height. Thinking (a line is
     * running): a continuous glance between −3 and +3 dp, {@link Spec#blinkMs} each way. Returns {squash, shiftDp}.
     */
    public static float[] eyes(Spec s, long elapsed, boolean thinking, boolean reduced) {
        if (reduced) return new float[]{1, 0};
        if (thinking) {
            long half = Math.max(1, s.blinkMs);
            long e = Math.floorMod(elapsed, 2 * half);
            float p = e < half ? (float) e / half : (float) (2 * half - e) / half;
            return new float[]{1, lerp(-s.eyeShift, s.eyeShift, bezier(EASE_IN_OUT, p))};
        }
        long period = Math.max(1, s.blinkPeriodMs);
        float p = (float) Math.floorMod(elapsed, period) / period;
        if (p < BLINK_FROM) return new float[]{1, 0};
        float t = p < BLINK_SHUT ? (p - BLINK_FROM) / (BLINK_SHUT - BLINK_FROM) : (1 - p) / (1 - BLINK_SHUT);
        return new float[]{lerp(1, s.eyeSquash, t), 0};
    }

    /** How long until the eyes next move: 0 while they move, else the wait for the next blink (no per-frame loop). */
    public static long eyesIdleFor(Spec s, long elapsed, boolean thinking) {
        if (thinking) return 0;
        long period = Math.max(1, s.blinkPeriodMs);
        long e = Math.floorMod(elapsed, period);
        long from = (long) Math.floor(period * BLINK_FROM);
        return e >= from ? 0 : from - e;
    }

    // ------------------------------------------------------------------------------------------------ maths

    static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** 0…1 progress of {@code elapsed} through {@code duration}; a zero duration is already done. */
    static float progress(long elapsed, long duration) {
        if (duration <= 0) return elapsed >= 0 ? 1 : 0;
        return clamp((float) elapsed / duration, 0, 1);
    }

    /** ARGB linear mix. */
    public static int mix(int from, int to, float t) {
        int out = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int a = (from >>> shift) & 0xff, b = (to >>> shift) & 0xff;
            out |= (Math.round(lerp(a, b, clamp(t, 0, 1))) & 0xff) << shift;
        }
        return out;
    }

    /** y on a CSS cubic-bezier(x1, y1, x2, y2) at x = {@code t} (the same curve PathInterpolator draws). */
    public static float bezier(float[] p, float t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        float lo = 0, hi = 1, u = t;
        for (int i = 0; i < 32; i++) {
            u = (lo + hi) / 2;
            float x = cubic(p[0], p[2], u);
            if (Math.abs(x - t) < 1e-5f) break;
            if (x < t) lo = u;
            else hi = u;
        }
        return cubic(p[1], p[3], u);
    }

    private static float cubic(float a, float b, float u) {
        float v = 1 - u;
        return 3 * v * v * u * a + 3 * v * u * u * b + u * u * u;
    }
}
