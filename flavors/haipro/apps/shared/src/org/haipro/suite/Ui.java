package org.haipro.suite;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;

/**
 * The HaiPro Suite design system, built in code so each APK stays a few dozen kilobytes and opens without
 * inflating layouts. One restrained language for all five apps: an Obsidian canvas ({@code #0B0B0D}),
 * {@code #161619} cards with a 1 dp {@code #2A2A30} hairline, high-contrast white and grey type, generous
 * space, capsule controls, and a single ember accent used sparingly (the same spark as the family logo).
 * Light mode keeps the structure on paper tones. Colors follow the system's light/dark setting.
 */
public final class Ui {
    public static final int OBSIDIAN = 0xFF0B0B0D, CARD = 0xFF161619, HAIRLINE = 0xFF2A2A30, EMBER = 0xFFFF6A3D;

    public final Activity activity;
    public final boolean dark;
    public final float density;
    public final int bg, card, stroke, text, text2, text3, accent, good, warn, bad, pressed;

    private Ui(Activity activity) {
        this.activity = activity;
        int night = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = night != Configuration.UI_MODE_NIGHT_NO;
        density = activity.getResources().getDisplayMetrics().density;
        if (dark) {
            bg = OBSIDIAN; card = CARD; stroke = HAIRLINE;
            text = 0xFFF5F5F7; text2 = 0xFFA1A1AA; text3 = 0xFF6B6B74; pressed = 0x22FFFFFF;
            good = 0xFF46D18A; warn = 0xFFE8B04B; bad = 0xFFFF5A5F;
        } else {
            bg = 0xFFF6F6F3; card = 0xFFFFFFFF; stroke = 0xFFE3E3DE;
            text = OBSIDIAN; text2 = 0xFF55555C; text3 = 0xFF8E8E95; pressed = 0x14000000;
            good = 0xFF1E9E5A; warn = 0xFFB7791F; bad = 0xFFD93A3F;
        }
        accent = EMBER;
    }

    public static Ui of(Activity activity) { return new Ui(activity); }

    public static boolean zh() { return Locale.getDefault().getLanguage().equals("zh"); }

    /** The Chinese or English string for the device language. */
    public static String t(String zh, String en) { return zh() ? zh : en; }

    public int dp(float value) { return Math.round(value * density); }

    // ------------------------------------------------------------------ window

    /** Edge to edge: the root keeps clear of status, navigation and IME insets; bar icons follow the theme. */
    public void install(View root) {
        root.setBackgroundColor(bg);
        activity.getWindow().getDecorView().setBackgroundColor(bg);
        WindowInsetsController bars = activity.getWindow().getInsetsController();
        if (bars != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(dark ? 0 : light, light);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        activity.setContentView(root);
    }

    // ------------------------------------------------------------------ shapes

    public GradientDrawable shape(int fill, int strokeColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(Math.max(1, dp(1)), strokeColor);
        return d;
    }

    private Drawable touchable(Drawable base, float radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(pressed), base, shape(Color.WHITE, 0, radiusDp));
    }

    // ------------------------------------------------------------------ type

    public TextView text(CharSequence value, float sp, int color) {
        TextView v = new TextView(activity);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        v.setLineSpacing(dp(3), 1f);
        return v;
    }

    public TextView title(CharSequence value) {
        TextView v = text(value, 26, text);
        v.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        v.setLetterSpacing(-0.01f);
        return v;
    }

    public TextView heading(CharSequence value) {
        TextView v = text(value, 17, text);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    public TextView body(CharSequence value) { return text(value, 15, text); }

    public TextView muted(CharSequence value) { return text(value, 13, text2); }

    /** Small spaced capitals for section labels: "IN FLIGHT", "任务板". */
    public TextView label(CharSequence value) {
        TextView v = text(value.toString().toUpperCase(Locale.ROOT), 11, text3);
        v.setLetterSpacing(0.14f);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    public TextView mono(CharSequence value, float sp, int color) {
        TextView v = text(value, sp, color);
        v.setTypeface(Typeface.MONOSPACE);
        return v;
    }

    public TextView serif(CharSequence value, float sp, int color, boolean bold) {
        TextView v = text(value, sp, color);
        v.setTypeface(Typeface.create(Typeface.SERIF, bold ? Typeface.BOLD : Typeface.NORMAL));
        return v;
    }

    public TextView oneLine(TextView v) {
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    // ------------------------------------------------------------------ layout

    public LinearLayout column() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public LinearLayout row() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    public static LinearLayout.LayoutParams fill() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    public static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    public LinearLayout.LayoutParams gap(LinearLayout.LayoutParams p, float top) {
        p.topMargin = dp(top);
        return p;
    }

    public View space(float heightDp) {
        View v = new View(activity);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(heightDp)));
        return v;
    }

    /** A 1 dp hairline in the stroke color. */
    public View rule() {
        View v = new View(activity);
        v.setBackgroundColor(stroke);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    /** A card: the raised surface with its hairline, 18 dp corners and 16 dp padding. */
    public LinearLayout card() {
        LinearLayout c = column();
        c.setBackground(shape(card, stroke, 18));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    /** A tappable card. */
    public LinearLayout card(View.OnClickListener onClick) {
        LinearLayout c = card();
        c.setBackground(touchable(shape(card, stroke, 18), 18));
        c.setOnClickListener(onClick);
        return c;
    }

    public void add(LinearLayout parent, View child, float topGapDp) {
        LinearLayout.LayoutParams p = fill();
        p.topMargin = dp(topGapDp);
        parent.addView(child, p);
    }

    /** A scrolling page column with the suite's 20 dp side margins. */
    public ScrollView scroll(LinearLayout content) {
        ScrollView s = new ScrollView(activity);
        s.setFillViewport(true);
        s.setClipToPadding(false);
        content.setPadding(dp(20), dp(4), dp(20), dp(32));
        s.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    // ------------------------------------------------------------------ controls

    /** A capsule button: primary is solid (text color on canvas), secondary is a hairline outline. */
    public TextView button(String label, boolean primary, View.OnClickListener onClick) {
        TextView b = text(label, 14, primary ? bg : text);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setMinHeight(dp(40));
        b.setBackground(touchable(primary ? shape(text, 0, 999) : shape(Color.TRANSPARENT, stroke, 999), 999));
        b.setOnClickListener(onClick);
        b.setLayoutParams(wrap());
        return b;
    }

    /** A filter chip; the selected one is solid. */
    public TextView chip(String label, boolean selected, View.OnClickListener onClick) {
        TextView c = text(label, 13, selected ? bg : text2);
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(12), dp(6), dp(12), dp(6));
        c.setBackground(touchable(selected ? shape(text, 0, 999) : shape(card, stroke, 999), 999));
        if (onClick != null) c.setOnClickListener(onClick);
        return c;
    }

    /** A status capsule: a colored dot and a word. */
    public LinearLayout status(String word, int color) {
        LinearLayout p = row();
        p.setPadding(dp(8), dp(3), dp(10), dp(3));
        p.setBackground(shape(Color.TRANSPARENT, stroke, 999));
        p.addView(dot(color, 6));
        TextView t = text(word, 11, text2);
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(6);
        p.addView(t, lp);
        return p;
    }

    public View dot(int color, float sizeDp) {
        View d = new View(activity);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        d.setBackground(g);
        d.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return d;
    }

    /** A horizontal strip of chips that scrolls when it overflows. */
    public HorizontalScrollView chips(LinearLayout strip) {
        HorizontalScrollView h = new HorizontalScrollView(activity);
        h.setHorizontalScrollBarEnabled(false);
        h.setClipToPadding(false);
        h.addView(strip);
        return h;
    }

    public void addChip(LinearLayout strip, View chip) {
        LinearLayout.LayoutParams p = wrap();
        if (strip.getChildCount() > 0) p.leftMargin = dp(8);
        strip.addView(chip, p);
    }

    public EditText field(String hint, boolean multiline) {
        EditText e = new EditText(activity);
        e.setHint(hint);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setTextColor(text);
        e.setHintTextColor(text3);
        e.setBackground(shape(dark ? 0xFF111114 : 0xFFF9F9F7, stroke, 14));
        e.setPadding(dp(14), dp(11), dp(14), dp(11));
        if (multiline) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(3);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setSingleLine(true);
        }
        return e;
    }

    // ------------------------------------------------------------------ page chrome

    /** The page header: the app's own family icon, the title and subtitle, and capsule actions on the right. */
    public final class Header {
        public final LinearLayout view, actions;
        public final TextView title, subtitle;

        Header(String titleText, String subtitleText) {
            view = column();
            view.setPadding(dp(20), dp(12), dp(20), dp(14));
            LinearLayout top = row();
            ImageView icon = new ImageView(activity);
            icon.setImageDrawable(activity.getApplicationInfo().loadIcon(activity.getPackageManager()));
            top.addView(icon, new LinearLayout.LayoutParams(dp(30), dp(30)));
            View flex = new View(activity);
            top.addView(flex, weight(1));
            actions = row();
            top.addView(actions, wrap());
            view.addView(top, fill());
            title = Ui.this.title(titleText);
            view.addView(title, gap(fill(), 16));
            subtitle = muted(subtitleText);
            view.addView(subtitle, gap(fill(), 6));
        }

        public TextView action(String label, View.OnClickListener onClick) {
            TextView b = button(label, false, onClick);
            b.setPadding(dp(14), dp(7), dp(14), dp(7));
            b.setMinHeight(dp(34));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            LinearLayout.LayoutParams p = wrap();
            if (actions.getChildCount() > 0) p.leftMargin = dp(8);
            actions.addView(b, p);
            return b;
        }
    }

    public Header header(String title, String subtitle) { return new Header(title, subtitle); }

    /** A centered message for empty, failed or waiting states, with an optional action. */
    public LinearLayout message(String headline, String detail, String actionLabel, View.OnClickListener onAction) {
        LinearLayout m = column();
        m.setGravity(Gravity.CENTER_HORIZONTAL);
        m.setPadding(dp(28), dp(48), dp(28), dp(48));
        TextView h = heading(headline);
        h.setGravity(Gravity.CENTER);
        m.addView(h, fill());
        if (detail != null && !detail.isEmpty()) {
            TextView d = muted(detail);
            d.setGravity(Gravity.CENTER);
            m.addView(d, gap(fill(), 8));
        }
        if (actionLabel != null) {
            LinearLayout.LayoutParams p = wrap();
            p.topMargin = dp(20);
            m.addView(button(actionLabel, true, onAction), p);
        }
        return m;
    }

    public View spinner() {
        FrameLayout f = new FrameLayout(activity);
        ProgressBar p = new ProgressBar(activity);
        p.setIndeterminateTintList(ColorStateList.valueOf(text3));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER);
        f.addView(p, lp);
        f.setPadding(0, dp(56), 0, dp(56));
        return f;
    }

    public void toast(String message) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show(); }

    /** A human sentence for a broker error code (the code itself stays visible for support). */
    public static String explain(String code) {
        switch (code) {
            case "ASSISTANT_UNAVAILABLE": return t("找不到 Taku 助理服务（org.agentos.assistant）", "The Taku Assistant service is not available");
            case "SOURCE_UNAVAILABLE": return t("任务服务暂时没有回应", "The task service did not answer");
            case "HAIPRO_UNAVAILABLE": return t("HaiPro 组件未在任务服务中启用", "HaiPro is not enabled in the task service");
            case "RESULT_BUFFER_FULL": return t("结果太多，请稍后重试", "Too many large results in flight, try again");
            default: return t("请求失败", "Request failed");
        }
    }
}
