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
        panel.setCornerRadius(dp(28));
        setBackground(panel);

        heading = text(title, 17, 0xff171717);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        heading.setStateDescription("正在生成");
        LayoutParams h = new LayoutParams(-1, dp(48), Gravity.TOP);
        h.setMarginStart(dp(22));
        h.setMarginEnd(dp(68));
        h.topMargin = dp(8);
        addView(heading, h);

        TextView dismiss = text("×", 22, 0xff222222);
        dismiss.setContentDescription("关闭");
        dismiss.setOnClickListener(v -> close.run());
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xfff2f2f2);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0x18000000), circle, null);
        dismiss.setBackground(new InsetDrawable(ripple, dp(8)));
        LayoutParams x = new LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        x.setMarginEnd(dp(12));
        x.topMargin = dp(8);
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
        paint.setColor(0xffe8e8e8);
        canvas.drawCircle(x, y, r, paint);
        paint.setColor(0xff202020);
        canvas.drawArc(x-r, y-r, x+r, y+r, spin - 90, 95, false, paint);
        if (motion) postInvalidateOnAnimation();
    }
}
