package org.haipro.inkboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.haipro.inkboard.core.Board;
import org.haipro.inkboard.core.Layout;
import org.haipro.inkboard.core.Timeline;

/**
 * The ink board canvas: xuan paper with a dot grid, the board's props drawn by {@link Ink} at the current
 * beat and local time, and a camera. Pinch to zoom around the fingers, drag to pan, double-tap to toggle
 * between the whole board and the current beat. The camera follows each beat's focus region with Renma's
 * low-pass push (half-life 420 ms, never below 0.85× of the readable zoom) until the owner moves it by hand;
 * {@link #recenter} hands it back. In {@code still} mode (catalog thumbnails) it shows the finished board
 * fitted, with no gestures and no clock.
 */
final class InkCanvasView extends View {
    interface Listener {
        /** Once per beat, when its drawing and motions are done (posted after the frame, never from inside a draw). */
        void onSettled(int beat);
        /** The owner moved the camera by hand (auto-follow paused) or it was handed back. */
        default void onFollowChanged(boolean following) {}
    }

    static final double HALF_LIFE_MS = 420, REGION_MS = 900, MIN_FOLLOW = 0.85;

    private Board board;
    private Layout layout;
    private Timeline timeline;
    private final Map<String, Ink.Prop> cache = new HashMap<>();
    private final Ink.Pens pens = new Ink.Pens();
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean still;
    private Listener listener;

    private int beat;
    private double local;
    private boolean running, settledPosted;
    private long lastFrame;
    private Set<String> highlight = new HashSet<>();

    // Camera: the board point at the view centre and pixels per board unit.
    private double camX, camY, zoom = 1, targetX, targetY, targetZoom = 1;
    private boolean following = true, placed;
    private double[] focusOverride;

    private final ScaleGestureDetector scaler;
    private final GestureDetector gestures;

    InkCanvasView(Context context, boolean still) {
        super(context);
        this.still = still;
        dotPaint.setColor(Ink.DOT);
        dotPaint.setStyle(Paint.Style.FILL);
        setBackgroundColor(Ink.PAPER);
        scaler = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                double before = zoom;
                zoom = clamp(zoom * d.getScaleFactor(), minZoom() * 0.5, 6);
                // Keep the board point under the fingers still.
                double fx = d.getFocusX() - getWidth() / 2.0, fy = d.getFocusY() - getHeight() / 2.0;
                camX += fx / before - fx / zoom;
                camY += fy / before - fy / zoom;
                manual();
                invalidate();
                return true;
            }
        });
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                camX += dx / zoom;
                camY += dy / zoom;
                manual();
                invalidate();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (following && focusOverride == null) overview(); else recenter();
                return true;
            }
        });
    }

    void setListener(Listener listener) { this.listener = listener; }

    void setBoard(Board board) {
        this.board = board;
        layout = new Layout(board);
        timeline = new Timeline(board, layout);
        cache.clear();
        placed = false;
        beat = still ? board.beats.size() - 1 : 0;
        local = still ? timeline.beatEnd(beat) : 0;
        retarget(false);
        invalidate();
    }

    Board board() { return board; }
    Timeline timeline() { return timeline; }
    int beat() { return beat; }
    double local() { return local; }
    boolean following() { return following; }

    /** Jumps to a beat at local time {@code ms} (0 replays its drawing; {@link Timeline#beatEnd} shows it finished). */
    void seek(int beat, double ms, boolean play) {
        if (timeline == null) return;
        this.beat = Math.max(0, Math.min(timeline.beats() - 1, beat));
        local = ms;
        highlight = new HashSet<>();
        focusOverride = null;
        settledPosted = false;
        setFollowing(true);
        retarget(true);
        running = play;
        lastFrame = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    void pause() { running = false; }

    void resume() {
        if (timeline == null) return;
        running = true;
        lastFrame = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    boolean running() { return running; }

    /** Rings these props in vermilion and frames them (a checkpoint choice); an empty set clears it. */
    void highlight(Set<String> ids) {
        highlight = ids == null ? new HashSet<>() : new HashSet<>(ids);
        if (!highlight.isEmpty() && layout != null) {
            double[] u = layout.union(new java.util.ArrayList<>(highlight), Timeline.offsets(timeline.frame(beat, local)));
            if (u != null) {
                double pad = 96;
                focusOverride = new double[]{u[0] - pad, u[1] - pad, u[2] + 2 * pad, u[3] + 2 * pad};
                setFollowing(true);
                retarget(true);
            }
        } else focusOverride = null;
        invalidate();
    }

    /** Back to the current beat's focus and auto-follow. */
    void recenter() {
        focusOverride = null;
        setFollowing(true);
        retarget(true);
        postInvalidateOnAnimation();
    }

    /** The whole board, fitted (auto-follow pauses so the view stays put). */
    void overview() {
        if (timeline == null) return;
        fit(timeline.overview(), false);
        targetX = camX; targetY = camY; targetZoom = zoom;
        setFollowing(false);
        invalidate();
    }

    private void manual() { if (following) setFollowing(false); }

    private void setFollowing(boolean value) {
        if (following == value) return;
        following = value;
        if (listener != null) listener.onFollowChanged(value);
    }

    private double minZoom() {
        if (getWidth() == 0) return 0.1;
        double[] o = timeline == null ? new double[]{0, 0, 1200, 680} : timeline.overview();
        return Math.min(getWidth() / o[2], getHeight() / o[3]);
    }

    /** The readable floor for auto-follow: 0.85× of fitting a 1200 × 680 page (Renma's MIN_AUTO_FOLLOW_ZOOM). */
    private double readable() {
        if (getWidth() == 0) return 0.1;
        return MIN_FOLLOW * Math.min(getWidth() / 1200.0, getHeight() / 680.0);
    }

    private void retarget(boolean smooth) {
        if (timeline == null || getWidth() == 0) return;
        double[] f = still ? timeline.overview() : focusOverride != null ? focusOverride : timeline.focus(beat);
        double z = Math.min(getWidth() / f[2], getHeight() / f[3]);
        if (!still) z = Math.min(Math.max(z, readable()), 2.4);
        targetZoom = z;
        targetX = f[0] + f[2] / 2;
        targetY = f[1] + f[3] / 2;
        if (!smooth || !placed) { camX = targetX; camY = targetY; zoom = targetZoom; placed = true; }
    }

    private void fit(double[] f, boolean floor) {
        double z = Math.min(getWidth() / f[2], getHeight() / f[3]);
        zoom = floor ? Math.max(z, readable()) : z;
        camX = f[0] + f[2] / 2;
        camY = f[1] + f[3] / 2;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        placed = false;
        retarget(false);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (still) return false;
        boolean a = scaler.onTouchEvent(event);
        boolean b = scaler.isInProgress() || gestures.onTouchEvent(event);
        return a || b || super.onTouchEvent(event);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (timeline == null) return;
        if (!placed) retarget(false);
        long now = SystemClock.uptimeMillis();
        double dt = Math.max(0, Math.min(64, now - lastFrame));
        lastFrame = now;
        boolean animate = false;
        if (running) {
            local += dt;
            if (!settledPosted && !timeline.animating(beat, local)) {
                settledPosted = true;
                int settledBeat = beat;
                post(() -> { if (listener != null && beat == settledBeat) listener.onSettled(settledBeat); });
            }
            animate = running;
        }
        if (following && !still) {
            double k = 1 - Math.pow(2, -dt / HALF_LIFE_MS);
            // Speed limit: at most 0.9 viewports per second on each axis.
            double maxX = 0.9 * getWidth() / zoom * dt / 1000, maxY = 0.9 * getHeight() / zoom * dt / 1000;
            camX += clamp((targetX - camX) * k, -Math.max(maxX, 0.5), Math.max(maxX, 0.5));
            camY += clamp((targetY - camY) * k, -Math.max(maxY, 0.5), Math.max(maxY, 0.5));
            zoom += (targetZoom - zoom) * k;
            if (Math.abs(targetX - camX) > 0.5 || Math.abs(targetY - camY) > 0.5 || Math.abs(targetZoom - zoom) > 0.002) animate = true;
        }
        int save = canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        canvas.scale((float) zoom, (float) zoom);
        canvas.translate((float) -camX, (float) -camY);
        drawPaper(canvas);
        Map<String, Timeline.State> frame = timeline.frame(beat, local);
        Map<String, double[]> offsets = Timeline.offsets(frame);
        for (Board.Element el : board.elements.values()) {
            Timeline.State state = frame.get(el.id);
            if (state == null || !state.visible()) continue;
            Ink.Prop prop = prop(el, offsets);
            Ink.draw(canvas, pens, prop, layout.boxes.get(el.id), state, highlight.contains(el.id));
        }
        canvas.restoreToCount(save);
        if (animate) postInvalidateOnAnimation();
    }

    private Ink.Prop prop(Board.Element el, Map<String, double[]> offsets) {
        boolean relational = el.type.equals("arrow") || el.type.equals("circle_mark") || (el.type.equals("callout") && !el.str("target").isEmpty());
        if (relational && moved(el, offsets)) return Ink.build(el, layout, offsets);
        Ink.Prop prop = cache.get(el.id);
        if (prop == null) {
            prop = Ink.build(el, layout, relational ? offsets : null);
            cache.put(el.id, prop);
        }
        return prop;
    }

    /** True when something a relational prop points at has moved away from its resting place. */
    private static boolean moved(Board.Element el, Map<String, double[]> offsets) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        ids.addAll(el.ids("target"));
        if (el.props.opt("from") instanceof String s) ids.add(s);
        if (el.props.opt("to") instanceof String s) ids.add(s);
        ids.add(el.id);
        for (String id : ids) {
            double[] o = offsets.get(id);
            if (o != null && (Math.abs(o[0]) > 0.01 || Math.abs(o[1]) > 0.01)) return true;
        }
        return false;
    }

    private void drawPaper(Canvas canvas) {
        // 点阵稿纸: a faint dot every 24 board units over what is on screen; skipped when it would be a grey haze.
        double step = 24;
        if (step * zoom < 7) step *= Math.ceil(7 / (step * zoom));
        double halfW = getWidth() / 2.0 / zoom, halfH = getHeight() / 2.0 / zoom;
        double x0 = Math.floor((camX - halfW) / step) * step, y0 = Math.floor((camY - halfH) / step) * step;
        float r = (float) Math.max(0.9, 1.1 / Math.sqrt(zoom));
        for (double y = y0; y <= camY + halfH; y += step)
            for (double x = x0; x <= camX + halfW; x += step) canvas.drawCircle((float) x, (float) y, r, dotPaint);
    }

    static double clamp(double v, double lo, double hi) { return v < lo ? lo : v > hi ? hi : v; }
}
