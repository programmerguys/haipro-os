package org.haipro.suite;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A suite-styled dialog: a card on a dimmed canvas with a title, free content and capsule actions. */
public final class Sheet {
    public final Dialog dialog;
    public final LinearLayout content;
    private final LinearLayout actions;
    private final Ui ui;

    @SuppressWarnings("deprecation") // SOFT_INPUT_ADJUST_RESIZE still resizes a dialog window over the IME.
    public Sheet(Ui ui, String title) {
        this.ui = ui;
        dialog = new Dialog(ui.activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = ui.column();
        card.setBackground(ui.shape(ui.card, ui.stroke, 22));
        card.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(16));
        card.addView(ui.heading(title), Ui.fill());
        content = ui.column();
        ScrollView scroll = new ScrollView(ui.activity);
        scroll.addView(content);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sp.topMargin = ui.dp(12);
        card.addView(scroll, sp);
        actions = ui.row();
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        card.addView(actions, ui.gap(Ui.fill(), 16));
        dialog.setContentView(card);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (ui.activity.getResources().getDisplayMetrics().widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    public Sheet field(String label, View input) {
        if (content.getChildCount() > 0) content.addView(ui.space(12));
        content.addView(ui.label(label));
        content.addView(input, ui.gap(Ui.fill(), 6));
        return this;
    }

    public Sheet text(String body) {
        if (content.getChildCount() > 0) content.addView(ui.space(10));
        TextView t = ui.body(body);
        t.setTextIsSelectable(true);
        content.addView(t, Ui.fill());
        return this;
    }

    public Sheet view(View child) {
        if (content.getChildCount() > 0) content.addView(ui.space(10));
        content.addView(child, Ui.fill());
        return this;
    }

    /** Adds an action; returning false from {@code onClick} keeps the sheet open (for example on a refused save). */
    public Sheet action(String label, boolean primary, java.util.function.BooleanSupplier onClick) {
        TextView b = ui.button(label, primary, v -> { if (onClick == null || onClick.getAsBoolean()) dialog.dismiss(); });
        LinearLayout.LayoutParams p = Ui.wrap();
        if (actions.getChildCount() > 0) p.leftMargin = ui.dp(8);
        actions.addView(b, p);
        return this;
    }

    public Sheet show() { dialog.show(); return this; }
}
