package org.haipro.liveos.floatqa;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

/** A single, tappable owner for the tools floating above the foreground app. */
final class LayerHandle extends View {
    /** Fixed 14dp mark shared with every on-screen entry. Drawn about its optical centre. */
    static final class Mark {
        private final Path top = new Path(), base = new Path();
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;

        Mark(float density) {
            d = density;
            ink.setStrokeJoin(Paint.Join.ROUND);
            ink.setStrokeCap(Paint.Cap.ROUND);
            top.moveTo(0, -6*d);
            top.lineTo(6.5f*d, -2.3f*d);
            top.lineTo(0, 1.4f*d);
            top.lineTo(-6.5f*d, -2.3f*d);
            top.close();
            base.moveTo(-6.2f*d, 1.9f*d);
            base.lineTo(0, 5.5f*d);
            base.lineTo(6.2f*d, 1.9f*d);
        }

        void draw(Canvas canvas, float x, float y, int color) {
            int state = canvas.save();
            canvas.translate(x, y);
            ink.setColor(color);
            ink.setStyle(Paint.Style.FILL_AND_STROKE);
            ink.setStrokeWidth(.85f*d);
            canvas.drawPath(top, ink);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(1.65f*d);
            canvas.drawPath(base, ink);
            canvas.restoreToCount(state);
        }
    }

    private final float d;
    private final Mark mark;
    private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chevron = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String collapsed;
    private final int count;
    private boolean open;

    LayerHandle(Context context, int count) {
        super(context);
        this.count = count;
        collapsed = "Skydive  " + count;
        d = getResources().getDisplayMetrics().density;
        mark = new Mark(d);
        body.setShadowLayer(4*d, 0, 1.5f*d, 0x30000000);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14,
                getResources().getDisplayMetrics()));
        // Fit both labels into the fixed island without moving its hit target.
        if (title.measureText(collapsed) > 72*d) {
            title.setTextSize(title.getTextSize() * 72*d / title.measureText(collapsed));
        }
        title.setColor(Color.WHITE);
        chevron.setColor(Color.WHITE);
        chevron.setStrokeCap(Paint.Cap.ROUND);
        chevron.setStrokeWidth(1.65f*d);
        setClickable(true);
        setFocusable(true);
        expanded(true);
    }

    void expanded(boolean open) {
        this.open = open;
        setContentDescription((open ? "收起" : "展开") + " Skydive 的 " + count + " 个工具");
        invalidate();
    }

    @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float cx = getWidth() * .5f, cy = getHeight() * .5f;
        boolean down = isPressed();
        int state = canvas.save();
        if (down) canvas.scale(.97f, .97f, cx, cy);
        String label = open ? "Skydive" : collapsed;
        float width = title.measureText(label);
        float half = Math.min(cx - 6*d, Math.max(57*d, width * .5f + 33*d));
        body.setColor(down ? 0xff262626 : Color.BLACK);
        canvas.drawRoundRect(cx-half, cy-16*d, cx+half, cy+16*d, 16*d, 16*d, body);
        float x = cx - (width + 39*d) * .5f;
        mark.draw(canvas, x+7*d, cy, Color.WHITE);
        canvas.drawText(label, x+21*d, cy-(title.ascent()+title.descent())*.5f, title);
        float tip = x + width + 34.5f*d, delta = (open ? -2.25f : 2.25f)*d;
        canvas.drawLine(tip-4.5f*d, cy-delta, tip, cy+delta, chevron);
        canvas.drawLine(tip, cy+delta, tip+4.5f*d, cy-delta, chevron);
        canvas.restoreToCount(state);
    }
}
