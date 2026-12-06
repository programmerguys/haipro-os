package org.haipro.inkboard;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * An infinite ink board. One finger draws; two fingers pan and pinch-zoom (a stroke begun by the first finger
 * is withdrawn when the second lands). Strokes live in board coordinates, so they scale with the view, and
 * are smoothed through the midpoints of the touch samples (including the batched historical ones), which is
 * what keeps fast writing round. Every change is one entry on an undo stack, a clear included.
 */
public final class InkView extends View {
    /** One stroke: its width in board units and its points as x,y pairs. */
    static final class Stroke {
        final float width;
        float[] xy = new float[64];
        int n;
        Path path;
        final RectF bounds = new RectF();

        Stroke(float width) { this.width = width; }

        void add(float x, float y) {
            if (n > 0 && Math.hypot(x - xy[n - 2], y - xy[n - 1]) < 0.6f) return;
            if (n + 2 > xy.length) xy = java.util.Arrays.copyOf(xy, xy.length * 2);
            xy[n++] = x;
            xy[n++] = y;
            if (n == 2) bounds.set(x, y, x, y); else bounds.union(x, y);
            path = null;
        }

        Path path() {
            if (path != null) return path;
            Path p = new Path();
            if (n >= 2) {
                p.moveTo(xy[0], xy[1]);
                if (n == 2) p.lineTo(xy[0] + 0.01f, xy[1]);
                for (int i = 2; i + 1 < n; i += 2) {
                    float mx = (xy[i - 2] + xy[i]) / 2, my = (xy[i - 1] + xy[i + 1]) / 2;
                    p.quadTo(xy[i - 2], xy[i - 1], mx, my);
                }
                p.lineTo(xy[n - 2], xy[n - 1]);
            }
            return path = p;
        }
    }

    /** An undo entry: a stroke that was added, or the strokes a clear removed. */
    private static final class Op {
        final Stroke added;
        final List<Stroke> cleared;
        Op(Stroke added, List<Stroke> cleared) { this.added = added; this.cleared = cleared; }
    }

    interface Listener { void changed(int strokes, boolean canUndo); }

    private final List<Stroke> strokes = new ArrayList<>();
    private final List<Op> history = new ArrayList<>();
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Matrix view = new Matrix(), inverse = new Matrix();
    private final float[] pt = new float[2];
    private Stroke current;
    private long currentStartedAt;
    private boolean gesture;
    private float lastMidX, lastMidY, lastSpan;
    private float penWidth;
    private int paper;
    private Listener listener;

    public InkView(Context context, int inkColor, int paperColor) {
        super(context);
        paper = paperColor;
        ink.setColor(inkColor);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        penWidth = 3.2f * getResources().getDisplayMetrics().density;
        setBackgroundColor(paperColor);
    }

    void setListener(Listener l) { listener = l; notifyChanged(); }
    void setPenWidth(float px) { penWidth = px; }
    float penWidth() { return penWidth; }
    int strokeCount() { return strokes.size(); }

    @Override protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.concat(view);
        for (Stroke s : strokes) draw(canvas, s);
        if (current != null) draw(canvas, current);
        canvas.restore();
    }

    private void draw(Canvas canvas, Stroke s) {
        ink.setStrokeWidth(s.width);
        canvas.drawPath(s.path(), ink);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                gesture = false;
                view.invert(inverse);
                current = new Stroke(penWidth / scale());
                currentStartedAt = e.getEventTime();
                addPoint(e.getX(), e.getY());
                invalidate();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    // A second finger turns this into a pan/zoom; a stroke that only just began was its first finger.
                    if (current != null && (e.getEventTime() - currentStartedAt < 250 || current.n <= 8)) current = null;
                    else commit();
                    gesture = true;
                    lastMidX = (e.getX(0) + e.getX(1)) / 2;
                    lastMidY = (e.getY(0) + e.getY(1)) / 2;
                    lastSpan = span(e);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (gesture && e.getPointerCount() >= 2) {
                    float mx = (e.getX(0) + e.getX(1)) / 2, my = (e.getY(0) + e.getY(1)) / 2, sp = span(e);
                    view.postTranslate(mx - lastMidX, my - lastMidY);
                    if (lastSpan > 8 && sp > 8) {
                        float factor = sp / lastSpan, next = scale() * factor;
                        if (next < 0.2f) factor = 0.2f / scale(); else if (next > 8f) factor = 8f / scale();
                        view.postScale(factor, factor, mx, my);
                    }
                    lastMidX = mx; lastMidY = my; lastSpan = sp;
                    invalidate();
                } else if (current != null && !gesture) {
                    for (int h = 0; h < e.getHistorySize(); h++) addPoint(e.getHistoricalX(h), e.getHistoricalY(h));
                    addPoint(e.getX(), e.getY());
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerCount() == 2) {
                    // Keep panning with nothing until all fingers lift; never resume drawing mid-gesture.
                    lastSpan = 0;
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!gesture) commit();
                current = null;
                gesture = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                current = null;
                gesture = false;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    private static float span(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    private float scale() {
        float[] v = new float[9];
        view.getValues(v);
        return (float) Math.hypot(v[Matrix.MSCALE_X], v[Matrix.MSKEW_Y]);
    }

    private void addPoint(float sx, float sy) {
        pt[0] = sx; pt[1] = sy;
        inverse.mapPoints(pt);
        current.add(pt[0], pt[1]);
    }

    private void commit() {
        if (current != null && current.n >= 2) {
            strokes.add(current);
            history.add(new Op(current, null));
            notifyChanged();
        }
        current = null;
    }

    boolean undo() {
        if (history.isEmpty()) return false;
        Op op = history.remove(history.size() - 1);
        if (op.added != null) strokes.remove(op.added); else strokes.addAll(op.cleared);
        invalidate();
        notifyChanged();
        return true;
    }

    void clear() {
        if (strokes.isEmpty()) return;
        history.add(new Op(null, new ArrayList<>(strokes)));
        strokes.clear();
        invalidate();
        notifyChanged();
    }

    /** Back to 1:1, with all strokes in view when there are any. */
    void fit() {
        view.reset();
        RectF all = bounds();
        if (all != null && getWidth() > 0) {
            float pad = 32 * getResources().getDisplayMetrics().density;
            float s = Math.min(1.5f, Math.min((getWidth() - 2 * pad) / Math.max(1, all.width()), (getHeight() - 2 * pad) / Math.max(1, all.height())));
            s = Math.max(0.2f, s);
            view.postTranslate(-all.centerX(), -all.centerY());
            view.postScale(s, s);
            view.postTranslate(getWidth() / 2f, getHeight() / 2f);
        }
        invalidate();
    }

    private RectF bounds() {
        RectF all = null;
        for (Stroke s : strokes) {
            RectF b = new RectF(s.bounds);
            b.inset(-s.width, -s.width);
            if (all == null) all = b; else all.union(b);
        }
        return all;
    }

    /** All strokes on paper, cropped with a margin, longest side at most {@code maxSide} px; null when empty. */
    Bitmap snapshot(int maxSide) {
        RectF all = bounds();
        if (all == null) return null;
        float margin = Math.max(48, Math.max(all.width(), all.height()) * 0.06f);
        all.inset(-margin, -margin);
        float s = Math.min(3f, maxSide / Math.max(all.width(), all.height()));
        int w = Math.max(1, Math.round(all.width() * s)), h = Math.max(1, Math.round(all.height() * s));
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bitmap);
        c.drawColor(paper);
        c.scale(s, s);
        c.translate(-all.left, -all.top);
        for (Stroke stroke : strokes) draw(c, stroke);
        return bitmap;
    }

    private void notifyChanged() { if (listener != null) listener.changed(strokes.size(), !history.isEmpty()); }

    // ---------------------------------------------------------------- persistence (app-private file)

    private static final int MAGIC = 0x484B4231; // "HKB1"

    void write(DataOutputStream out) throws IOException {
        out.writeInt(MAGIC);
        out.writeInt(strokes.size());
        for (Stroke s : strokes) {
            out.writeFloat(s.width);
            out.writeInt(s.n);
            for (int i = 0; i < s.n; i++) out.writeFloat(s.xy[i]);
        }
    }

    void read(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("not a board");
        int count = in.readInt();
        if (count < 0 || count > 100_000) throw new IOException("bad board");
        List<Stroke> loaded = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            Stroke s = new Stroke(in.readFloat());
            int n = in.readInt();
            if (n < 0 || n > 2_000_000 || n % 2 != 0) throw new IOException("bad stroke");
            for (int i = 0; i < n; i += 2) s.add(in.readFloat(), in.readFloat());
            loaded.add(s);
        }
        strokes.clear();
        strokes.addAll(loaded);
        history.clear();
        invalidate();
        notifyChanged();
    }
}
