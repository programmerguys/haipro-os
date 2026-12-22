package org.haipro.liveos.floatqa;

import static org.haipro.liveos.floatqa.GenerationSettings.MODE;
import static org.haipro.liveos.floatqa.GenerationSettings.ON_DEMAND;
import static org.haipro.liveos.floatqa.GenerationSettings.PARALLEL;
import static org.haipro.liveos.floatqa.GenerationSettings.URI;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.app.Activity;
import android.content.ContentValues;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** The launcher opens only this local preference. It does not arm an overlay or start a model. */
public final class SettingsActivity extends Activity {
    private int ink, secondary, paper, surface, faint;
    private Option demand, parallel;
    private final ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) { refresh(); }
    };

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = dark ? 0xfff6f6f6 : 0xff171717;
        secondary = dark ? 0xffb8b8bd : 0xff5e5e63;
        paper = dark ? 0xff101011 : 0xfff6f6f6;
        surface = dark ? 0xff202022 : Color.WHITE;
        faint = dark ? 0xff49494c : 0xffdddddf;
        getWindow().setDecorFitsSystemWindows(false);
        int systemBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        LinearLayout outer = column();
        outer.setBackgroundColor(paper);
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            var edge = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(6), dp(16), dp(6));
        Icon back = new Icon("back");
        back.setContentDescription("返回");
        back.setOnClickListener(v -> finish());
        back.setBackground(ripple());
        bar.addView(back, dp(48), dp(48));
        TextView heading = text("悬浮工具", 22, true);
        heading.setAccessibilityHeading(true);
        bar.addView(heading);
        outer.addView(bar, MATCH_PARENT, WRAP_CONTENT);

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        int side = Math.max(dp(16), (getResources().getDisplayMetrics().widthPixels - dp(560)) / 2);
        content.setPadding(side, dp(26), side, dp(28));
        TextView section = text("生成方式", 15, true);
        section.setTextColor(secondary);
        section.setAccessibilityHeading(true);
        section.setPadding(dp(6), 0, dp(6), dp(12));
        content.addView(section);
        demand = new Option(ON_DEMAND, "点开时生成", "点开一个工具才开始生成。没点开的工具不消耗生成额度。");
        parallel = new Option(PARALLEL, "并行生成全部", "标注出现时，同时生成所有工具。没点开的工具也会消耗生成额度。");
        content.addView(demand, MATCH_PARENT, WRAP_CONTENT);
        content.addView(new View(this), MATCH_PARENT, dp(12));
        content.addView(parallel, MATCH_PARENT, WRAP_CONTENT);
        TextView note = text("下次标注时生效。每个工具独立运行，操作互不影响。", 14, false);
        note.setPadding(dp(6), dp(16), dp(6), 0);
        content.addView(note);
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT);
        outer.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        setContentView(outer);
        // On Android 17 the window has no DecorView until content is installed.
        outer.post(() -> {
            WindowInsetsController controller = outer.getWindowInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(dark ? 0 : systemBars, systemBars);
        });
    }

    private LinearLayout column() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }
    private TextView text(String value, int size, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextColor(medium ? ink : secondary);
        t.setTextSize(size);
        t.setIncludeFontPadding(false);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, medium ? 550 : 400, false));
        t.setLineSpacing(dp(3), 1);
        return t;
    }
    private RippleDrawable ripple() {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(0x20808080), null, mask);
    }
    @Override protected void onStart() {
        super.onStart();
        getContentResolver().registerContentObserver(URI, false, observer);
        refresh();
    }
    @Override protected void onStop() {
        getContentResolver().unregisterContentObserver(observer);
        super.onStop();
    }
    private void refresh() {
        String saved = GenerationSettings.read(this);
        demand.mark(ON_DEMAND.equals(saved));
        parallel.mark(PARALLEL.equals(saved));
    }
    private void choose(String mode) {
        ContentValues values = new ContentValues();
        values.put(MODE, mode);
        try {
            if (getContentResolver().update(URI, values, null, null) != 1) throw new IllegalStateException();
        } catch (RuntimeException e) {
            Toast.makeText(this, "未能保存生成方式", Toast.LENGTH_SHORT).show();
        }
        refresh();
    }

    private final class Option extends LinearLayout {
        final GradientDrawable card = new GradientDrawable();
        final Icon marker = new Icon("check");
        Option(String mode, String title, String description) {
            super(SettingsActivity.this);
            setFocusable(true);
            setOnClickListener(v -> choose(mode));
            setContentDescription(title + "。" + description);
            setPadding(dp(17), dp(20), dp(17), dp(20));
            setGravity(Gravity.TOP);
            card.setColor(surface);
            card.setCornerRadius(dp(20));
            setBackground(new RippleDrawable(ColorStateList.valueOf(0x16808080), card, null));
            addView(new Icon(mode), dp(26), dp(26));
            LinearLayout words = column();
            words.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            words.setPadding(dp(13), 0, dp(14), 0);
            TextView label = text(title, 17, true);
            label.setMinHeight(dp(26));
            label.setGravity(Gravity.CENTER_VERTICAL);
            words.addView(label);
            TextView detail = text(description, 14, false);
            detail.setPadding(0, dp(7), 0, 0);
            words.addView(detail);
            addView(words, new LayoutParams(0, WRAP_CONTENT, 1));
            addView(marker, dp(26), dp(26));
        }
        void mark(boolean active) {
            setSelected(active);
            marker.setSelected(active);
            marker.invalidate();
            card.setStroke(active ? dp(2) : 1, active ? ink : faint);
        }
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName(RadioButton.class.getName());
            info.setCheckable(true);
            info.setChecked(isSelected());
        }
    }
    private final class Icon extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String name;
        private final Path path = new Path();
        Icon(String name) {
            super(SettingsActivity.this);
            this.name = name;
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
            if (!name.equals("back")) setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override protected void onDraw(Canvas c) {
            float scale = Math.min(getWidth(), getHeight()) / (name.equals("back") ? 48f : 26f);
            c.translate(getWidth() * .5f, getHeight() * .5f);
            c.scale(scale,scale);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(1.8f);
            pen.setColor(ink);
            path.reset();
            switch(name) {
                case "back" -> {
                    path.moveTo(3,-8); path.lineTo(-5,0); path.lineTo(3,8);
                }
                case "check" -> {
                    if (!isSelected()) {
                        pen.setColor(secondary);
                        pen.setStrokeWidth(1.4f);
                        c.drawCircle(0,0,9.5f,pen);
                        return;
                    }
                    pen.setStyle(Paint.Style.FILL);
                    c.drawCircle(0,0,10.5f,pen);
                    pen.setStyle(Paint.Style.STROKE);
                    pen.setColor(surface);
                    path.moveTo(-4.5f,0); path.lineTo(-1.3f,3.3f); path.lineTo(4.7f,-3.2f);
                }
                case ON_DEMAND -> {
                    path.moveTo(-4,-4); path.lineTo(10,1.2f); path.lineTo(4.6f,3.5f);
                    path.lineTo(8.8f,7.7f); path.lineTo(6,10.5f); path.lineTo(1.8f,6.3f);
                    path.lineTo(-.4f,11); path.close();
                    c.drawLine(-6,-7,-8,-9,pen);
                    c.drawLine(-8,-3,-11,-3,pen);
                    c.drawLine(-4,-8,-4,-11,pen);
                    c.drawLine(0,-7,2,-9,pen);
                    c.drawLine(-7,1,-9,3,pen);
                }
                case PARALLEL -> {
                    for (int x = -8; x <= 8; x += 8) {
                        c.drawLine(x,-8,x,7,pen);
                        path.moveTo(x-3.1f,-4.5f); path.lineTo(x,-8); path.lineTo(x+3.1f,-4.5f);
                    }
                }
            }
            c.drawPath(path,pen);
        }
    }
}
