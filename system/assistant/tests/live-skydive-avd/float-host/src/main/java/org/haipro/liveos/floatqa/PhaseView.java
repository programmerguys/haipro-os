package org.haipro.liveos.floatqa;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;
import java.lang.ref.WeakReference;

/** Short phase text and a quiet motion cue. The overlay never captures audio. */
final class PhaseView extends View {
    private static WeakReference<PhaseView> visible = new WeakReference<>(null);
    private static int mountedButtons;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private String label = "";

    PhaseView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextSize(13 * density);
        paint.setColor(0xff171717);
        paint.setStrokeWidth(1.55f * density);
    }

    // Both kinds of window are attached and removed on the same main thread.
    static void buttonChanged(int delta) {
        mountedButtons += delta;
        PhaseView view = visible.get();
        if (view != null) view.invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        visible = new WeakReference<>(this);
    }
    @Override protected void onDetachedFromWindow() {
        if (visible.get() == this) visible.clear();
        super.onDetachedFromWindow();
    }

    int setLabel(String text) {
        if (text.endsWith("在听")) label = "在听";
        else if (text.endsWith("编写中")) label = "生成中";
        else if (text.equals("正在理解")) label = "思考中";
        else label = "显示中";
        setContentDescription(label);
        invalidate();
        return Math.round(paint.measureText(label) + 24 * density);
    }

    @Override protected void onDraw(Canvas canvas) {
        if (mountedButtons > 0) return;
        float d = density, center = getHeight() / 2f;
        boolean motion = android.animation.ValueAnimator.areAnimatorsEnabled();
        double t = motion ? SystemClock.uptimeMillis() / 170.0 : 0;
        for (int i = 0; i < 5; i++) {
            float x = (1.5f + 3.2f * i) * d;
            float a = (float)(1.2 + (2.2 - Math.abs(i - 2) * 0.68) * (1 + Math.sin(t + i * 1.1))) * d;
            canvas.drawLine(x, center - a, x, center + a, paint);
        }
        canvas.drawText(label, 21 * d, center - (paint.ascent() + paint.descent()) / 2, paint);
        if (motion) postInvalidateDelayed(36);
    }
}
