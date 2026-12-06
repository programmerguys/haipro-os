package org.haipro.daily;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.haipro.suite.Ui;

/**
 * What HaiPro Daily is printed with, on top of the suite's design system: ink on the suite's paper (the theme's
 * text color on its canvas, so light and dark both read as newsprint), a heavy serif for the nameplate and
 * headlines, the book serif for running text, small spaced capitals for kickers, single and double ink rules, the
 * square-cornered leader box and a drop cap. Monochrome on purpose, like the Renma Times; the one ember dot marks an
 * unread issue.
 */
final class Press {
    final Ui ui;
    final Typeface heavy, bold, book, italic;

    Press(Ui ui) {
        this.ui = ui;
        heavy = Typeface.create(Typeface.SERIF, 900, false);
        bold = Typeface.create(Typeface.SERIF, Typeface.BOLD);
        book = Typeface.create(Typeface.SERIF, Typeface.NORMAL);
        italic = Typeface.create(Typeface.SERIF, Typeface.ITALIC);
    }

    int ink() { return ui.text; }

    TextView type(CharSequence value, float sp, int color, Typeface face) {
        TextView v = ui.text(value, sp, color);
        v.setTypeface(face);
        return v;
    }

    /** The nameplate and a headline that carries a page. */
    TextView headline(CharSequence value, float sp) {
        TextView v = type(value, sp, ink(), heavy);
        v.setLetterSpacing(-0.01f);
        v.setLineSpacing(ui.dp(2), 1f);
        return v;
    }

    TextView title(CharSequence value, float sp) { return type(value, sp, ink(), bold); }

    TextView deck(CharSequence value) { return type(value, 15, ui.text2, italic); }

    /** Running text: the book serif with newspaper leading. */
    TextView body(CharSequence value, float sp) {
        TextView v = type(value, sp, ui.text, book);
        v.setLineSpacing(ui.dp(5), 1f);
        return v;
    }

    /** Small spaced capitals above a headline: the column, a section, the leader's head. */
    TextView kicker(CharSequence value) {
        TextView v = ui.label(value);
        v.setTextColor(ui.text2);
        v.setLetterSpacing(0.18f);
        return v;
    }

    TextView mono(CharSequence value, float sp, int color) { return ui.mono(value, sp, color); }

    TextView clamp(TextView v, int lines) {
        v.setMaxLines(lines);
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    /** A rule in ink, {@code thicknessDp} high. */
    View rule(float thicknessDp) {
        View v = new View(ui.activity);
        v.setBackgroundColor(ink());
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(thicknessDp))));
        return v;
    }

    /** A hairline between stories, in the suite's stroke color. */
    View hairline() { return ui.rule(); }

    /** The masthead's double rule: a heavy line over a thin one. */
    View doubleRule() {
        LinearLayout r = ui.column();
        r.addView(rule(2.5f));
        r.addView(ui.space(2.5f));
        r.addView(rule(0.8f));
        return r;
    }

    /** A vertical hairline between two columns of briefs. */
    View columnRule() {
        View v = new View(ui.activity);
        v.setBackgroundColor(ui.stroke);
        return v;
    }

    /** A square-cornered ink frame: the leader box, the editor's take, the seal. */
    GradientDrawable frame(float strokeDp, int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(0);
        d.setStroke(Math.max(1, ui.dp(strokeDp)), ink());
        return d;
    }

    /** The first paragraph of a lead with its first character set as a drop cap. */
    CharSequence dropCap(String paragraph) {
        if (paragraph == null || paragraph.isEmpty()) return "";
        int end = paragraph.offsetByCodePoints(0, 1);
        SpannableString s = new SpannableString(paragraph);
        s.setSpan(new RelativeSizeSpan(2.1f), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** A two-way capsule (晨刊 | 夜刊): the current side solid ink, the other an outline, disabled when it has no issue. */
    LinearLayout segmented(String[] labels, int selected, boolean[] enabled, View.OnClickListener[] onClick) {
        LinearLayout pill = ui.row();
        pill.setBackground(capsule(Color.TRANSPARENT));
        pill.setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(2));
        for (int i = 0; i < labels.length; i++) {
            boolean on = i == selected;
            TextView t = ui.text(labels[i], 12, on ? ui.bg : enabled[i] ? ui.text : ui.text3);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setGravity(Gravity.CENTER);
            t.setPadding(ui.dp(12), ui.dp(5), ui.dp(12), ui.dp(5));
            if (on) t.setBackground(capsule(ink()));
            if (!on && enabled[i]) t.setOnClickListener(onClick[i]);
            t.setEnabled(on || enabled[i]);
            t.setContentDescription(labels[i]);
            pill.addView(t, Ui.wrap());
        }
        return pill;
    }

    private GradientDrawable capsule(int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(ui.dp(999));
        d.setStroke(Math.max(1, ui.dp(1)), ink());
        return d;
    }

    /** A plain ink text button, as the paper's own links read: 阅读原文 ↗, 回到最新一期 ▸. */
    TextView link(String label, View.OnClickListener onClick) {
        TextView t = ui.text(label, 13, ink());
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPaintFlags(t.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        t.setPadding(0, ui.dp(8), 0, ui.dp(8));
        t.setOnClickListener(onClick);
        return t;
    }
}
