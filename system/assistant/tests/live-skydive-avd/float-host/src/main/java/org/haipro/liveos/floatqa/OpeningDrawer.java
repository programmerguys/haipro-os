package org.haipro.liveos.floatqa;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

/** The native shell shown before the selected tool's first React commit. */
final class OpeningDrawer extends FrameLayout {
    private final float density;
    private final TextView heading;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long start = SystemClock.uptimeMillis();

    void setTitle(String text) { heading.setText(text); }

    OpeningDrawer(Context context, String title, Runnable close) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
        GradientDrawable panel = new GradientDrawable();
        panel.setColor(Color.WHITE);
        panel.setCornerRadius(dp(24));
        panel.setStroke(Math.max(1, Math.round(density)), 0x14000000);
        setBackground(panel);

        heading = text(title, 15, 0xff1b1b1b);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        heading.setStateDescription("正在生成");
        LayoutParams h = new LayoutParams(-1, dp(48), Gravity.TOP);
        h.setMarginStart(dp(18));
        h.setMarginEnd(dp(64));
        h.topMargin = dp(4);
        addView(heading, h);

        TextView dismiss = text("×", 20, 0xff1b1b1b);
        dismiss.setContentDescription("关闭");
        dismiss.setOnClickListener(v -> close.run());
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0x0f000000);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0x18000000), circle, null);
        dismiss.setBackground(new InsetDrawable(ripple, dp(8)));
        LayoutParams x = new LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        x.setMarginEnd(dp(10));
        x.topMargin = dp(4);
        addView(dismiss, x);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(2.25f * density);
        if (ValueAnimator.areAnimatorsEnabled()) {
            setTranslationY(dp(340));
            animate().translationY(0).setDuration(260)
                    .setInterpolator(new PathInterpolator(0.16f, 0.76f, 0.20f, 1f)).start();
        }
    }

    private TextView text(String content, int sp, int color) {
        TextView v = new TextView(getContext());
        v.setSingleLine(true);
        v.setGravity(Gravity.CENTER);
        v.setText(content);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        return v;
    }

    private int dp(int n) { return Math.round(n * density); }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        boolean motion = ValueAnimator.areAnimatorsEnabled();
        float spin = motion ? ((SystemClock.uptimeMillis() - start) % 900) * .4f : 0;
        float x = getWidth() * .5f, y = (getHeight()+dp(32)) * .5f, r = dp(11);
        paint.setColor(0x14000000);
        canvas.drawCircle(x, y, r, paint);
        paint.setColor(0xffff5a1f);
        canvas.drawArc(x-r, y-r, x+r, y+r, spin - 90, 95, false, paint);
        if (motion) postInvalidateOnAnimation();
    }
}
