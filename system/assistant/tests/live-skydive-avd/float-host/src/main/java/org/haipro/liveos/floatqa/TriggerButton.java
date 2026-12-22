package org.haipro.liveos.floatqa;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import androidx.appcompat.widget.AppCompatTextView;
import org.json.JSONException;
import org.json.JSONObject;

/** One compact affordance, centred inside the larger native hit target. */
final class TriggerButton extends AppCompatTextView {
    final float centerX, centerY;
    final String label;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final int INK = 0xff1b1b1b;
    private final float density;
    private final LayerHandle.Mark mark;
    private final boolean group;
    private long waitingSince = -1;
    float tapX = Float.NaN, tapY = Float.NaN;

    TriggerButton(Context context, JSONObject spec, boolean group) throws JSONException {
        super(context);
        if (!(spec.get("x") instanceof Number && spec.get("y") instanceof Number &&
                spec.get("label") instanceof String && spec.get("shape") instanceof String)) {
            throw new JSONException("TRIGGER_FIELDS");
        }
        density = getResources().getDisplayMetrics().density;
        label = spec.getString("label").trim();
        centerX = (float)spec.getDouble("x");
        centerY = (float)spec.getDouble("y");
        String shape = spec.getString("shape");
        if (label.isEmpty() || label.length() > 80 || label.contains("\n") ||
                !(centerX >= 0 && centerX <= 1 && centerY >= 0 && centerY <= 1) ||
                !(shape.equals("pill") || shape.equals("rounded"))) throw new JSONException("TRIGGER");

        // Keep validating the wire format. The OS owns this surface's monochrome
        // palette so a generated entry never blends into the app's action colors.
        if (!spec.getString("bg").matches("#[0-9a-fA-F]{6}") ||
                !spec.getString("fg").matches("#[0-9a-fA-F]{6}")) throw new JSONException("COLOR");
        this.group = group;
        mark = new LayerHandle.Mark(density);
        fill.setShadowLayer(3.5f * density, 0, 1.3f * density, 0x24000000);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        setBackground(null);
        setStateListAnimator(null);
        setElevation(0);
        // A horizontally scrolling centered TextView lays out at VERY_WIDE and scrolls
        // its drawing canvas. Keep our label layout at the real measured width.
        setMaxLines(1);
        setHorizontallyScrolling(false);
        setEllipsize(TextUtils.TruncateAt.END);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setGravity(Gravity.CENTER);
        setTextSize(14);
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setIncludeFontPadding(false);
        setText(label);
        setTextColor(group ? INK : Color.WHITE);
        setContentDescription(label);
        // The 6dp clear margin keeps the shadow inside this dedicated window.
        // Inner margins 11dp / 12dp, 14dp mark, 5dp optical gap before the label.
        setPadding(dp(36), 0, dp(18), 0);
        setMinWidth(dp(48));
        setClickable(true);
        setFocusable(true);
    }

    void highlight(boolean selected) {
        if (isSelected() == selected) return;
        setSelected(selected);
        setTextColor(selected || !group ? Color.WHITE : INK);
        invalidate();
    }

    void setWaiting(boolean waiting) {
        if (waiting == (waitingSince >= 0)) return;
        waitingSince = waiting ? SystemClock.uptimeMillis() : -1;
        setStateDescription(waiting ? "正在生成" : null);
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        PhaseView.buttonChanged(1);
    }
    @Override protected void onDetachedFromWindow() {
        setWaiting(false);
        PhaseView.buttonChanged(-1);
        super.onDetachedFromWindow();
    }

    private int dp(float n) { return Math.round(n * density); }
    @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            tapX = event.getRawX();
            tapY = event.getRawY();
        }
        return super.dispatchTouchEvent(event);
    }

    @Override public boolean performClick() {
        try { return super.performClick(); }
        finally { tapX = tapY = Float.NaN; }
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        final float d = density, mid = getHeight() * .5f;
        final float half = Math.min(mid - 3*d, Math.max(16.5f*d, getLineHeight() * .5f + 3*d));
        final float left = 6*d, right = getWidth() - left;
        final boolean down = isPressed(), dark = isSelected() || !group;
        int state = canvas.save();
        if (down) canvas.scale(.965f, .965f, getWidth() * .5f, mid);
        int fixed = canvas.save();
        canvas.translate(getScrollX(), getScrollY());
        fill.setColor(dark ? (down ? 0xff363636 : INK) : (down ? 0xffededed : Color.WHITE));
        canvas.drawRoundRect(left, mid-half, right, mid+half, half, half, fill);
        stroke.setColor(dark ? 0x48ffffff : 0x23000000);
        stroke.setStrokeWidth(.75f*d);
        canvas.drawRoundRect(left, mid-half, right, mid+half, half, half, stroke);

        float cx = left + 18*d;
        if (waitingSince >= 0) {
            // Reuse the 14dp mark area. Neither the label nor its hit box moves.
            boolean motion = ValueAnimator.areAnimatorsEnabled();
            float angle = motion ? ((SystemClock.uptimeMillis() - waitingSince) % 900) * .4f : 0;
            float r = 6*d;
            stroke.setStrokeWidth(1.8f*d);
            stroke.setColor(dark ? 0x48ffffff : 0x33171717);
            canvas.drawCircle(cx, mid, r, stroke);
            stroke.setColor(dark ? Color.WHITE : INK);
            canvas.drawArc(cx-r, mid-r, cx+r, mid+r, angle - 90, 110, false, stroke);
            if (motion && isShown()) postInvalidateOnAnimation();
        } else {
            mark.draw(canvas, cx, mid, dark ? Color.WHITE : INK);
        }
        canvas.restoreToCount(fixed);
        super.onDraw(canvas);
        canvas.restoreToCount(state);
    }
}
