package org.haipro.liveos.ledger;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

public class MainActivity extends Activity {
    private static final int INK = 0xff202823, MUTED = 0xff72766f, GREEN = 0xff17634e;
    private static final int[] ICONS = { R.drawable.toast, R.drawable.taxi, R.drawable.bowl,
            R.drawable.shopping, R.drawable.coffee, R.drawable.metro };
    private static final int[] TINTS = { 0xffffefdb, 0xffe5efff, 0xffffe8e0,
            0xffe7f3e4, 0xfff4e9dd, 0xffedebfd };
    private final List<View> todayRows = new ArrayList<>();
    private ScrollView scroll;
    private LinearLayout body;
    private ImageButton eye;
    private TextView month;
    private LocalDate today;
    private YearMonth filter;
    private boolean hidden;
    private String previous;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = column();
        root.setBackgroundColor(0xfffaf9f5);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bar = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bar.left, bar.top, bar.right, bar.bottom);
            return insets;
        });
        LinearLayout toolbar = line();
        toolbar.setPadding(dp(22), 0, dp(17), 0);
        toolbar.addView(text("账单", 26, INK, 720));
        eye = new ImageButton(this);
        eye.setId(R.id.toggle_amounts);
        eye.setBackground(ripple(Color.TRANSPARENT, 24));
        eye.setOnClickListener(v -> { hidden = !hidden; render(false); });
        toolbar.addView(eye, dp(48), dp(48));
        toolbar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        month = text("", 15, INK, 580);
        month.setId(R.id.month);
        month.setGravity(Gravity.CENTER);
        month.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.arrow, 0);
        month.setCompoundDrawablePadding(dp(2));
        month.setPadding(dp(16), 0, dp(9), 0);
        month.setBackground(ripple(0xffefeee8, 24));
        month.setOnClickListener(this::chooseMonth);
        toolbar.addView(month, WRAP_CONTENT, dp(48));
        root.addView(toolbar, MATCH_PARENT, dp(62));
        scroll = new ScrollView(this);
        scroll.setId(R.id.transactions);
        scroll.setVerticalScrollBarEnabled(false);
        body = column();
        body.setPadding(dp(16), dp(6), dp(16), dp(28));
        scroll.addView(body, MATCH_PARENT, WRAP_CONTENT);
        root.addView(scroll, MATCH_PARENT, MATCH_PARENT);
        setContentView(root);
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> updateAfterLayout());
        root.getViewTreeObserver().addOnGlobalLayoutListener(this::updateAfterLayout);
        reset();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        reset();
    }

    private void reset() {
        today = LocalDate.now();
        filter = today.getDayOfMonth() >= 4 ? YearMonth.from(today) : null;
        hidden = false;
        render(true);
    }

    private void chooseMonth(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "近一个月");
        YearMonth last = null;
        for (Ledger item : Ledger.payments(today)) {
            YearMonth ym = YearMonth.from(item.day);
            if (ym.equals(last)) continue;
            last = ym;
            menu.getMenu().add(ym.format(DateTimeFormatter.ofPattern("yyyy年M月")))
                    .setOnMenuItemClickListener(choice -> { filter = ym; render(true); return true; });
        }
        menu.setOnMenuItemClickListener(choice -> {
            if (choice.getItemId() != 1) return false;
            filter = null;
            render(true);
            return true;
        });
        menu.show();
    }

    private void render(boolean resetScroll) {
        if (resetScroll) scroll.scrollTo(0, 0);
        eye.setImageResource(hidden ? R.drawable.hidden : R.drawable.eye);
        eye.setContentDescription(hidden ? "显示金额" : "隐藏金额");
        month.setText(filter == null ? "近一个月" : filter.getMonthValue() + "月");
        body.removeAllViews();
        todayRows.clear();
        List<Ledger> visible = new ArrayList<>();
        for (Ledger item : Ledger.payments(today)) {
            if (filter == null ? item.day.isAfter(today.minusMonths(1)) : filter.equals(YearMonth.from(item.day))) {
                visible.add(item);
            }
        }
        body.addView(summary(visible), MATCH_PARENT, dp(74));
        for (int i = 0; i < visible.size();) {
            LocalDate day = visible.get(i).day;
            int end = i + 1;
            while (end < visible.size() && day.equals(visible.get(end).day)) end++;
            body.addView(dayLabel(day, end - i), MATCH_PARENT, dp(42));
            LinearLayout group = column();
            group.setBackground(pill(Color.WHITE, 20));
            body.addView(group, MATCH_PARENT, WRAP_CONTENT);
            for (; i < end; i++) {
                View row = payment(visible.get(i));
                group.addView(row, MATCH_PARENT, dp(69));
                if (day.equals(today)) todayRows.add(row);
                if (i + 1 < end) {
                    View rule = new View(this);
                    rule.setBackgroundColor(0xffeeeee9);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, 1);
                    params.setMargins(dp(70), 0, dp(16), 0);
                    group.addView(rule, params);
                }
            }
        }
    }

    private LinearLayout summary(List<Ledger> entries) {
        LinearLayout band = line();
        band.setPadding(dp(18), 0, dp(18), 0);
        band.setBackground(pill(0xffe5efe7, 19));
        LinearLayout labels = column();
        labels.addView(text("支出记录", 13, 0xff50695d, 500));
        LinearLayout count = line();
        count.addView(text(String.valueOf(entries.size()), 25, GREEN, 700));
        count.addView(text(" 笔", 14, GREEN, 550));
        labels.addView(count);
        band.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        View bars = new View(this) {
            final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                int max = 1;
                for (Ledger entry : entries) max = Math.max(max, entry.cents);
                float step = getWidth() / (float)Math.max(12, entries.size());
                for (int i = 0; i < entries.size(); i++) {
                    Ledger entry = entries.get(i);
                    float x = getWidth() - step * (i + 1);
                    float h = hidden ? dp(5) : Math.max(dp(4), getHeight() * (float)entry.cents / max);
                    paint.setColor(entry.day.equals(today) && !hidden ? GREEN : 0xff8cb49d);
                    c.drawRoundRect(x + step * .18f, getHeight() - h, x + step * .82f, getHeight(),
                            dp(3), dp(3), paint);
                }
            }
        };
        band.addView(bars, dp(164), dp(42));
        return band;
    }

    private View dayLabel(LocalDate day, int count) {
        LinearLayout row = line();
        row.setPadding(dp(6), dp(2), dp(6), 0);
        String label = day.equals(today) ? "今天" : day.equals(today.minusDays(1)) ? "昨天" : "";
        if (!label.isEmpty()) row.addView(text(label + "  ", 16, INK, 650));
        String date = day.format(DateTimeFormatter.ofPattern("M月d日"));
        row.addView(text(date, label.isEmpty() ? 15 : 13, label.isEmpty() ? INK : MUTED, 500),
                new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        row.addView(text(count + " 笔", 13, MUTED, 450));
        return row;
    }

    private View payment(Ledger entry) {
        LinearLayout row = line();
        row.setTag(entry);
        row.setPadding(dp(15), 0, dp(16), 0);
        ImageView icon = new ImageView(this);
        icon.setBackground(pill(TINTS[entry.icon.ordinal()], 20));
        icon.setImageResource(ICONS[entry.icon.ordinal()]);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        row.addView(icon, dp(40), dp(40));
        LinearLayout details = column();
        details.setPadding(dp(13), 0, dp(6), 0);
        TextView title = text(entry.title, 16, INK, 580);
        title.setId(R.id.title);
        details.addView(title);
        TextView detail = text(entry.time + "  ·  " + entry.method, 13, MUTED, 400);
        detail.setPadding(0, dp(4), 0, 0);
        detail.setId(R.id.time);
        details.addView(detail);
        row.addView(details, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        TextView amount = text(hidden ? "••••" : entry.displayAmount(), 19, INK, 630);
        amount.setId(R.id.amount);
        amount.setFontFeatureSettings("tnum");
        row.addView(amount);
        return row;
    }

    private final Runnable publish = this::writeSnapshot;
    private void updateAfterLayout() {
        scroll.removeCallbacks(publish);
        scroll.postDelayed(publish, 32);
    }

    /** Atomically replace the debug snapshot after layout/scroll has settled. */
    private void writeSnapshot() {
        try {
            JSONArray rows = new JSONArray();
            for (View row : todayRows) {
                Rect local = new Rect();
                if (!row.getLocalVisibleRect(local) || local.height() != row.getHeight()) continue;
                Ledger entry = (Ledger)row.getTag();
                int[] xy = new int[2];
                row.getLocationOnScreen(xy);
                rows.put(new JSONObject().put("title", entry.title).put("time", entry.time)
                        .put("amount", hidden ? JSONObject.NULL : entry.cents / 100.0)
                        .put("x", xy[0] + row.getWidth() / 2).put("y", xy[1] + row.getHeight() / 2));
            }
            String json = new JSONObject().put("date", today.toString()).put("label", "今天")
                    .put("hidden", hidden).put("rows", rows).toString();
            if (json.equals(previous)) return;
            File tmp = new File(getFilesDir(), "visible.tmp");
            Files.write(tmp.toPath(), json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), new File(getFilesDir(), "visible.json").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            previous = json;
        } catch (IOException | JSONException e) {
            Log.e("Ledger", "Visible row export failed", e);
        }
    }

    private LinearLayout column() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    private LinearLayout line() {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    private TextView text(String value, int size, int color, int weight) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(color);
        v.setTypeface(Typeface.create(Typeface.DEFAULT, weight, false));
        v.setTextSize(size);
        v.setIncludeFontPadding(false);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    private GradientDrawable pill(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private RippleDrawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x2017634e), pill(color, radius), pill(Color.WHITE, radius));
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
