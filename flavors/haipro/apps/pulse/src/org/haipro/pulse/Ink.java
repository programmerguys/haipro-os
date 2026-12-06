package org.haipro.pulse;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.BooleanSupplier;
import org.haipro.suite.Ui;

/**
 * HaiPro Pulse's e-ink command-deck language, after Renma's e-ink shell: sage paper and near-black ink only (no
 * accent colour, no grey pills), square corners everywhere, 1.5 dp solid ink frames and rules, monospace
 * labels, and inverted ink blocks for states and counts ({@code 进行中}, {@code !3}). Night inverts the two inks.
 * Built on the suite's {@link Ui} for type and layout helpers; only the surfaces are its own.
 */
final class Ink {
    /** Renma e-ink palette: sage paper, ink, block and the words on a block. */
    static final int PAPER = 0xFFC7CEC0, INK = 0xFF161B16, BLOCK = 0xFF191F19, BLOCK_WORDS = 0xFFCBD2C4;
    static final int NIGHT_PAPER = 0xFF0E110E, NIGHT_INK = 0xFFCBD2C4;

    final Ui ui;
    final int paper, ink, ink2, ink3, block, blockWords, pressed;
    final int stroke;

    Ink(Ui ui) {
        this.ui = ui;
        paper = ui.dark ? NIGHT_PAPER : PAPER;
        ink = ui.dark ? NIGHT_INK : INK;
        ink2 = (ink & 0x00FFFFFF) | 0xB3000000;
        ink3 = (ink & 0x00FFFFFF) | 0x80000000;
        block = ui.dark ? NIGHT_INK : BLOCK;
        blockWords = ui.dark ? NIGHT_PAPER : BLOCK_WORDS;
        pressed = (ink & 0x00FFFFFF) | 0x26000000;
        stroke = Math.max(2, Math.round(1.5f * ui.density));
    }

    // ---------------------------------------------------------------- surfaces

    GradientDrawable square(int fill, boolean framed) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(0);
        if (framed) d.setStroke(stroke, ink);
        return d;
    }

    Drawable touchable(Drawable base) {
        return new RippleDrawable(ColorStateList.valueOf(pressed), base, square(Color.WHITE, false));
    }

    /** A square ink frame: 1.5 dp rule all round, paper inside. */
    LinearLayout frame() {
        LinearLayout c = ui.column();
        c.setBackground(square(paper, true));
        c.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        return c;
    }

    /** A solid 1.5 dp ink rule. */
    View rule() {
        View v = new View(ui.activity);
        v.setBackgroundColor(ink);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, stroke));
        return v;
    }

    /** A dotted-feel thin rule for rows inside a frame (1 dp at a third of the ink). */
    View hairline() {
        View v = new View(ui.activity);
        v.setBackgroundColor(ink3);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(1))));
        return v;
    }

    // ---------------------------------------------------------------- type

    TextView text(CharSequence value, float sp, int color) { return ui.text(value, sp, color); }

    TextView body(CharSequence value) { return text(value, 15, ink); }

    TextView muted(CharSequence value) { return text(value, 13, ink2); }

    TextView small(CharSequence value) { return text(value, 12, ink3); }

    TextView mono(CharSequence value, float sp, int color) { return ui.mono(value, sp, color); }

    TextView heading(CharSequence value) {
        TextView v = text(value, 17, ink);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    /** The big readout on the pulse card (the mood word, a count). */
    TextView display(CharSequence value, float sp) {
        TextView v = text(value, sp, ink);
        v.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        v.setLetterSpacing(-0.02f);
        return v;
    }

    /** Monospace spaced capitals: section and field labels. */
    TextView label(CharSequence value) {
        TextView v = mono(value.toString().toUpperCase(java.util.Locale.ROOT), 11, ink2);
        v.setLetterSpacing(0.12f);
        v.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        return v;
    }

    TextView oneLine(TextView v) {
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    // ---------------------------------------------------------------- marks

    /** An inverted ink block: states and counts ({@code 进行中}, {@code !3}, {@code ONLINE}). */
    TextView block(String word) {
        TextView t = mono(word, 11, blockWords);
        t.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        t.setPadding(ui.dp(7), ui.dp(3), ui.dp(7), ui.dp(3));
        t.setBackground(square(block, false));
        t.setLayoutParams(Ui.wrap());
        return t;
    }

    /** An outlined square tag: a quieter state, a capability capsule ({@code T3}, {@code screen}). */
    TextView tag(String word) {
        TextView t = mono(word, 11, ink);
        t.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
        GradientDrawable d = square(Color.TRANSPARENT, false);
        d.setStroke(Math.max(1, ui.dp(1)), ink);
        t.setBackground(d);
        t.setLayoutParams(Ui.wrap());
        return t;
    }

    /** A wrapping strip of tags (horizontal, scrolls if it overflows). */
    HorizontalScrollView strip(LinearLayout row) {
        HorizontalScrollView h = new HorizontalScrollView(ui.activity);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(row);
        return h;
    }

    void addInline(LinearLayout row, View child, float gapDp) {
        LinearLayout.LayoutParams p = Ui.wrap();
        if (row.getChildCount() > 0) p.leftMargin = ui.dp(gapDp);
        row.addView(child, p);
    }

    // ---------------------------------------------------------------- controls

    /** A square key. Primary is solid ink with paper words; secondary is an ink outline. */
    TextView key(String label, boolean primary, View.OnClickListener onClick) {
        TextView b = mono(label, 13, primary ? paper : ink);
        b.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        b.setGravity(Gravity.CENTER);
        b.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        b.setMinHeight(ui.dp(38));
        b.setBackground(touchable(square(primary ? ink : paper, true)));
        b.setOnClickListener(onClick);
        b.setLayoutParams(Ui.wrap());
        return b;
    }

    /** A selectable square chip: selected is an ink block, unselected an outline. */
    TextView chip(String label, boolean selected, View.OnClickListener onClick) {
        TextView c = mono(label, 13, selected ? paper : ink);
        c.setGravity(Gravity.CENTER);
        c.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        GradientDrawable d = square(selected ? ink : paper, false);
        d.setStroke(Math.max(1, ui.dp(1)), ink);
        c.setBackground(touchable(d));
        if (onClick != null) c.setOnClickListener(onClick);
        return c;
    }

    /** Re-marks a chip made by {@link #chip} as selected or not (for in-sheet pickers). */
    void mark(TextView chip, boolean on) {
        chip.setTextColor(on ? paper : ink);
        GradientDrawable d = square(on ? ink : paper, false);
        d.setStroke(Math.max(1, ui.dp(1)), ink);
        chip.setBackground(touchable(d));
    }

    /** A two-state square switch: {@code ■ 开} as a block when on, {@code □ 关} outlined when off. */
    TextView toggle(boolean on, View.OnClickListener onClick) {
        TextView t = key(on ? Ui.t("■ 开", "■ ON") : Ui.t("□ 关", "□ OFF"), on, onClick);
        t.setMinHeight(ui.dp(32));
        t.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        return t;
    }

    EditText field(String hint, boolean multiline) {
        EditText e = new EditText(ui.activity);
        e.setHint(hint);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setTextColor(ink);
        e.setHintTextColor(ink3);
        e.setBackground(square(paper, true));
        e.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        if (multiline) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(2);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setSingleLine(true);
        }
        return e;
    }

    // ---------------------------------------------------------------- page parts

    /** A section head: monospace label (and a note at the right) over a solid rule. */
    LinearLayout section(String name, String note) {
        LinearLayout s = ui.column();
        LinearLayout r = ui.row();
        r.addView(label(name), Ui.weight(1));
        if (note != null && !note.isEmpty()) r.addView(small(note));
        s.addView(r, Ui.fill());
        s.addView(rule(), ui.gap(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, stroke), 6));
        return s;
    }

    /**
     * A failure shown where its data would be: an inverted {@code ! CODE} block, the sentence for it and, when
     * given, a retry key. Permission and connection errors are never swallowed into an empty list.
     */
    LinearLayout problem(String code, View.OnClickListener retry) {
        LinearLayout c = frame();
        LinearLayout top = ui.row();
        addInline(top, block("! " + code), 0);
        c.addView(top);
        c.addView(muted(Deck.explain(code, Ui.zh())), ui.gap(Ui.fill(), 8));
        if (retry != null) {
            LinearLayout keys = ui.row();
            addInline(keys, key(Ui.t("重试", "Retry"), false, retry), 0);
            c.addView(keys, ui.gap(Ui.fill(), 10));
        }
        return c;
    }

    /** A centred quiet line for an empty list. */
    TextView empty(String line) {
        TextView t = muted(line);
        t.setPadding(0, ui.dp(10), 0, ui.dp(4));
        return t;
    }

    ScrollView scroll(LinearLayout content) {
        ScrollView s = new ScrollView(ui.activity);
        s.setFillViewport(true);
        s.setClipToPadding(false);
        content.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(28));
        s.addView(content, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    /** The bottom tab bar: a solid rule on top, equal square cells, the selected one inverted. */
    LinearLayout tabs(String[] names, int selected, java.util.function.IntConsumer onSelect) {
        LinearLayout bar = ui.column();
        bar.setBackgroundColor(paper);
        bar.addView(rule());
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(8));
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            boolean on = i == selected;
            TextView cell = mono(names[i], 14, on ? paper : ink);
            cell.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, ui.dp(10), 0, ui.dp(10));
            cell.setBackground(touchable(square(on ? ink : paper, false)));
            cell.setContentDescription(names[i]);
            cell.setSelected(on);
            cell.setOnClickListener(v -> onSelect.accept(index));
            LinearLayout.LayoutParams p = Ui.weight(1);
            if (i > 0) p.leftMargin = ui.dp(6);
            row.addView(cell, p);
        }
        bar.addView(row, Ui.fill());
        return bar;
    }

    // ---------------------------------------------------------------- dialog

    /** A square ink sheet: title, scrolling content, keys. A key returning false keeps it open (a refused save). */
    final class Sheet {
        final Dialog dialog;
        final LinearLayout content;
        private final LinearLayout keys;
        private final TextView error;

        @SuppressWarnings("deprecation") // SOFT_INPUT_ADJUST_RESIZE still resizes a dialog window over the IME.
        Sheet(String title) {
            dialog = new Dialog(ui.activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout card = ui.column();
            card.setBackground(square(paper, true));
            card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(14));
            card.addView(heading(title), Ui.fill());
            card.addView(rule(), ui.gap(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, stroke), 10));
            content = ui.column();
            ScrollView scroll = new ScrollView(ui.activity);
            scroll.addView(content);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            sp.topMargin = ui.dp(12);
            card.addView(scroll, sp);
            error = mono("", 12, ink);
            error.setVisibility(View.GONE);
            card.addView(error, ui.gap(Ui.fill(), 10));
            keys = ui.row();
            keys.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            card.addView(keys, ui.gap(Ui.fill(), 14));
            dialog.setContentView(card);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.setLayout((int) (ui.activity.getResources().getDisplayMetrics().widthPixels * 0.94f), ViewGroup.LayoutParams.WRAP_CONTENT);
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        }

        Sheet field(String name, View input) {
            if (content.getChildCount() > 0) content.addView(ui.space(12));
            content.addView(label(name));
            content.addView(input, ui.gap(Ui.fill(), 6));
            return this;
        }

        Sheet view(View child) {
            if (content.getChildCount() > 0) content.addView(ui.space(10));
            content.addView(child, Ui.fill());
            return this;
        }

        Sheet key(String name, boolean primary, BooleanSupplier onClick) {
            TextView b = Ink.this.key(name, primary, v -> { if (onClick == null || onClick.getAsBoolean()) dialog.dismiss(); });
            LinearLayout.LayoutParams p = Ui.wrap();
            if (keys.getChildCount() > 0) p.leftMargin = ui.dp(8);
            keys.addView(b, p);
            return this;
        }

        /** Shows a refused save inside the sheet: {@code ! CODE · sentence}; the sheet stays open with what was typed. */
        void fail(String code) {
            error.setText("! " + code + " · " + Deck.explain(code, Ui.zh()));
            error.setVisibility(View.VISIBLE);
        }

        Sheet show() { dialog.show(); return this; }
    }
}
