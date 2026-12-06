package org.haipro.inkboard;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.HashSet;
import org.haipro.inkboard.core.Board;
import org.haipro.suite.Broker;
import org.haipro.suite.Taku;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;

/**
 * The full-screen player of one ink board, after Renma's board player: xuan paper canvas on top, a slim
 * control deck below. The board plays beat by beat ("逐步讲", the default): each beat draws and moves its props,
 * then rests on the finished picture until the owner taps "继续下一步"; "连续讲" carries on by itself after the
 * narration's length. A beat with a checkpoint stops on a gate card: a choice can ring its props, ask Taku about
 * them (a draft in the Agent, never sent on its own) or carry on. Pinch, drag and double-tap move the camera;
 * "回到画笔" hands it back to auto-follow.
 */
public final class PlayerActivity extends Activity implements InkCanvasView.Listener {
    static final String EXTRA_ID = "org.haipro.inkboard.extra.ID", EXTRA_TITLE = "org.haipro.inkboard.extra.TITLE";
    private static final int INK = Ink.INK, MUTED = Ink.MUTED, ACCENT = Ink.ACCENT, PAPER = Ink.PAPER, WASH = Ink.WASH, RULE = 0x221A1A1A;

    private Ui ui;
    private FrameLayout stage;
    private InkCanvasView canvas;
    private TextView titleView, stepView, caption, nextButton, prevButton, modeButton, followButton;
    private LinearLayout progress, gateCard, deck;
    private Board board;
    private boolean continuous, settledShown, gateShown;
    private int restoreBeat = -1;
    private String boardId;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = Ui.of(this);
        boardId = getIntent().getStringExtra(EXTRA_ID);
        if (state != null) { restoreBeat = state.getInt("beat", -1); continuous = state.getBoolean("continuous"); }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAPER);
        root.addView(topBar(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        stage = new FrameLayout(this);
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        deck = deck();
        root.addView(deck, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        getWindow().getDecorView().setBackgroundColor(PAPER);
        WindowInsetsController bars = getWindow().getInsetsController();
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(light, light);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        load();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (canvas != null) out.putInt("beat", canvas.beat());
        out.putBoolean("continuous", continuous);
    }

    @Override protected void onPause() {
        super.onPause();
        if (canvas != null) canvas.pause();
    }

    // ------------------------------------------------------------------ chrome

    private TextView ink(CharSequence value, float sp, int color) {
        TextView t = ui.text(value, sp, color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private GradientDrawable pill(int fill, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(ui.dp(999));
        if (stroke != 0) d.setStroke(Math.max(1, ui.dp(1)), stroke);
        return d;
    }

    private TextView chip(String label, boolean primary, View.OnClickListener onClick) {
        TextView b = ink(label, 13, primary ? PAPER : INK);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
        b.setMinHeight(ui.dp(36));
        b.setBackground(primary ? pill(INK, 0) : pill(PAPER, RULE));
        b.setOnClickListener(onClick);
        return b;
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(8), ui.dp(6), ui.dp(12), ui.dp(6));
        TextView back = ink("‹", 28, INK);
        back.setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(6));
        back.setContentDescription(Ui.t("返回", "Back"));
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        String initial = getIntent().getStringExtra(EXTRA_TITLE);
        titleView = ink(initial == null ? Ui.t("白板", "InkBoard") : initial, 16, INK);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        ui.oneLine(titleView);
        titles.addView(titleView);
        stepView = ink("", 12, MUTED);
        ui.oneLine(stepView);
        titles.addView(stepView, ui.gap(Ui.fill(), 3));
        bar.addView(titles, Ui.weight(1));
        followButton = chip(Ui.t("看全图", "Overview"), false, v -> {
            if (canvas == null) return;
            if (canvas.following()) canvas.overview(); else canvas.recenter();
        });
        bar.addView(followButton);
        modeButton = chip("", false, v -> {
            continuous = !continuous;
            updateMode();
            if (continuous && canvas != null && !canvas.running() && !gateShown) advanceLater();
        });
        LinearLayout.LayoutParams mp = Ui.wrap();
        mp.leftMargin = ui.dp(6);
        bar.addView(modeButton, mp);
        updateMode();
        return bar;
    }

    private LinearLayout deck() {
        LinearLayout d = new LinearLayout(this);
        d.setOrientation(LinearLayout.VERTICAL);
        d.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(12));
        GradientDrawable top = new GradientDrawable();
        top.setColor(PAPER);
        d.setBackground(top);
        View rule = new View(this);
        rule.setBackgroundColor(RULE);
        d.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(1))));
        gateCard = new LinearLayout(this);
        gateCard.setOrientation(LinearLayout.VERTICAL);
        gateCard.setVisibility(View.GONE);
        d.addView(gateCard, ui.gap(Ui.fill(), 10));
        caption = ink("", 16, INK);
        caption.setLineSpacing(ui.dp(4), 1f);
        caption.setTypeface(Typeface.create(Typeface.SERIF, Typeface.NORMAL));
        caption.setMinLines(2);
        caption.setMaxLines(5);
        d.addView(caption, ui.gap(Ui.fill(), 12));
        progress = new LinearLayout(this);
        progress.setOrientation(LinearLayout.HORIZONTAL);
        d.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(4)));
        ((LinearLayout.LayoutParams) progress.getLayoutParams()).topMargin = ui.dp(14);
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        prevButton = chip(Ui.t("‹ 上一节", "‹ Back"), false, v -> step(-1));
        controls.addView(prevButton);
        controls.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));
        nextButton = chip(Ui.t("下一节 ›", "Next ›"), true, v -> next());
        controls.addView(nextButton);
        d.addView(controls, ui.gap(Ui.fill(), 12));
        return d;
    }

    private void updateMode() {
        modeButton.setText(continuous ? Ui.t("连续讲", "Auto") : Ui.t("逐步讲", "Step"));
        modeButton.setBackground(continuous ? pill(WASH, ACCENT) : pill(PAPER, RULE));
    }

    // ------------------------------------------------------------------ load

    private void load() {
        deck.setVisibility(View.GONE);
        stage.removeAllViews();
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(MUTED));
        stage.addView(spinner, new FrameLayout.LayoutParams(ui.dp(28), ui.dp(28), Gravity.CENTER));
        if (boardId == null || boardId.isEmpty()) { problem(Ui.t("没有指定白板", "No board was given"), "INKBOARD_ID_INVALID", false); return; }
        Broker.call(this, "inkboard/get", Broker.args("id", boardId), reply -> {
            if (!reply.ok) {
                problem(explain(reply), reply.code, reply.needsGrant());
                return;
            }
            try {
                board = Board.parse(reply.result.optJSONObject("board"));
            } catch (Board.BoardException broken) {
                problem(broken.getMessage(), "INKBOARD_FORMAT_INVALID", false);
                return;
            }
            start();
        });
    }

    static String explain(Envelope reply) {
        switch (reply.code) {
            case "INKBOARD_NOT_FOUND": return Ui.t("这块白板已被删除", "This board was deleted");
            case "INKBOARD_UNAVAILABLE": return Ui.t("任务服务的白板存储不可用", "Board storage is unavailable in the task service");
            case "HAIPRO_ACTION_INVALID": return Ui.t("任务服务版本过旧，还不支持白板（inkboard/*）", "The task service is too old for ink boards (inkboard/*)");
            case "PERMISSION_DENIED": return Ui.t("需要在 Taku Agent › 应用权限中为「HaiPro 白板」打开「Root 与底层插件执行」",
                    "Switch on Root & native plugin execution for HaiPro InkBoard in Taku Agent › App permissions");
            default: return Ui.explain(reply.code);
        }
    }

    private void problem(String message, String code, boolean grant) {
        stage.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(28), ui.dp(28), ui.dp(28), ui.dp(28));
        TextView head = ink(message, 17, INK);
        head.setGravity(Gravity.CENTER);
        box.addView(head, Ui.fill());
        TextView c = ink(code, 12, MUTED);
        c.setGravity(Gravity.CENTER);
        c.setTypeface(Typeface.MONOSPACE);
        box.addView(c, ui.gap(Ui.fill(), 8));
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER);
        if (grant) actions.addView(chip(Ui.t("打开应用权限", "Open App permissions"), true, v -> {
            if (!Taku.openAppPermissions(this)) ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
        }));
        LinearLayout.LayoutParams p = Ui.wrap();
        p.leftMargin = ui.dp(8);
        actions.addView(chip(Ui.t("重试", "Retry"), !grant, v -> load()), p);
        box.addView(actions, ui.gap(Ui.fill(), 18));
        stage.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
    }

    @Override protected void onRestart() {
        super.onRestart();
        if (board == null) load();
    }

    private void start() {
        titleView.setText(board.title);
        stage.removeAllViews();
        canvas = new InkCanvasView(this, false);
        canvas.setListener(this);
        canvas.setKeepScreenOn(true);
        canvas.setContentDescription(board.title);
        stage.addView(canvas, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        canvas.setBoard(board);
        deck.setVisibility(View.VISIBLE);
        progress.removeAllViews();
        for (int i = 0; i < board.beats.size(); i++) {
            View seg = new View(this);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) p.leftMargin = ui.dp(4);
            int index = i;
            seg.setOnClickListener(v -> go(index, false));
            progress.addView(seg, p);
        }
        int first = restoreBeat >= 0 && restoreBeat < board.beats.size() ? restoreBeat : 0;
        go(first, restoreBeat >= 0);
    }

    // ------------------------------------------------------------------ playback

    /** Shows beat {@code index}: replays its drawing, or shows it finished when {@code finished}. */
    private void go(int index, boolean finished) {
        if (board == null) return;
        int beat = Math.max(0, Math.min(board.beats.size() - 1, index));
        settledShown = false;
        gateShown = false;
        hideGate();
        canvas.removeCallbacks(autoAdvance);
        canvas.seek(beat, finished ? canvas.timeline().beatEnd(beat) : 0, true);
        Board.Beat b = board.beats.get(beat);
        stepView.setText(Ui.t("第 " + (beat + 1) + " / " + board.beats.size() + " 节", "Beat " + (beat + 1) + " / " + board.beats.size())
                + (b.title().isEmpty() ? "" : " · " + b.title()));
        caption.setText(b.say.isEmpty() ? Ui.t("（这一节没有口播）", "(No narration for this beat)") : b.say);
        caption.setTextColor(b.say.isEmpty() ? MUTED : INK);
        for (int i = 0; i < progress.getChildCount(); i++) {
            View seg = progress.getChildAt(i);
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(ui.dp(2));
            d.setColor(i < beat ? INK : i == beat ? ACCENT : RULE);
            seg.setBackground(d);
        }
        prevButton.setEnabled(beat > 0);
        prevButton.setAlpha(beat > 0 ? 1f : 0.35f);
        nextButton.setText(beat == board.beats.size() - 1 ? Ui.t("跳到结尾", "Finish") : Ui.t("下一节 ›", "Next ›"));
    }

    private void step(int delta) {
        if (canvas == null) return;
        go(canvas.beat() + delta, false);
    }

    /** The primary button: finish the current beat at once, or move on once it has settled. */
    private void next() {
        if (canvas == null) return;
        int beat = canvas.beat();
        if (!settledShown) { canvas.seek(beat, canvas.timeline().beatEnd(beat), true); return; }
        if (beat == board.beats.size() - 1) { go(0, false); return; }
        go(beat + 1, false);
    }

    private final Runnable autoAdvance = () -> {
        if (canvas == null || gateShown || !continuous) return;
        if (canvas.beat() < board.beats.size() - 1) go(canvas.beat() + 1, false);
    };

    private void advanceLater() {
        if (canvas == null) return;
        int beat = canvas.beat();
        double wait = Math.max(600, canvas.timeline().holdMs(beat) - canvas.local());
        canvas.removeCallbacks(autoAdvance);
        canvas.postDelayed(autoAdvance, (long) wait);
    }

    @Override public void onSettled(int beat) {
        if (settledShown) return;
        settledShown = true;
        canvas.pause();
        Board.Beat b = board.beats.get(beat);
        boolean last = beat == board.beats.size() - 1;
        nextButton.setText(last ? Ui.t("重看一遍", "Replay") : Ui.t("继续下一步 →", "Continue →"));
        if (b.gate != null) { showGate(b); return; }
        if (continuous && !last) advanceLater();
    }

    @Override public void onFollowChanged(boolean following) {
        followButton.setText(following ? Ui.t("看全图", "Overview") : Ui.t("回到画笔", "Follow"));
    }

    // ------------------------------------------------------------------ checkpoint

    private void hideGate() {
        gateCard.removeAllViews();
        gateCard.setVisibility(View.GONE);
        if (canvas != null) canvas.highlight(null);
    }

    private void showGate(Board.Beat beat) {
        gateShown = true;
        gateCard.removeAllViews();
        gateCard.setVisibility(View.VISIBLE);
        gateCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(WASH);
        bg.setCornerRadius(ui.dp(14));
        bg.setStroke(Math.max(1, ui.dp(1)), 0x55C83E2B);
        gateCard.setBackground(bg);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = ink(Ui.t("检查点", "Checkpoint"), 11, ACCENT);
        mark.setLetterSpacing(0.12f);
        mark.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(mark);
        gateCard.addView(head);
        TextView prompt = ink(beat.gate.prompt, 15, INK);
        prompt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        gateCard.addView(prompt, ui.gap(Ui.fill(), 6));
        TextView hint = ink("", 13, MUTED);
        hint.setVisibility(View.GONE);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String markers = "①②③④⑤⑥⑦⑧⑨";
        for (int i = 0; i < beat.gate.choices.size(); i++) {
            Board.Choice choice = beat.gate.choices.get(i);
            String marker = markers.substring(i, i + 1);
            TextView c = chip(marker + " " + choice.label, false, v -> choose(beat, choice, hint));
            LinearLayout.LayoutParams p = Ui.wrap();
            if (i > 0) p.leftMargin = ui.dp(8);
            row.addView(c, p);
        }
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        strip.addView(row);
        gateCard.addView(strip, ui.gap(Ui.fill(), 10));
        gateCard.addView(hint, ui.gap(Ui.fill(), 8));
    }

    private void choose(Board.Beat beat, Board.Choice choice, TextView hint) {
        switch (choice.action) {
            case "ask": {
                String context = Ui.t("关于白板《" + board.title + "》第 " + (beat.index + 1) + " 节「" + beat.title() + "」（boardId=" + board.id + "）：",
                        "About ink board \"" + board.title + "\", beat " + (beat.index + 1) + " \"" + beat.title() + "\" (boardId=" + board.id + "): ");
                String question = choice.prompt.isEmpty() ? choice.label : choice.prompt;
                if (!Taku.draft(this, context + question)) ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
                break;
            }
            case "focus": {
                canvas.highlight(new HashSet<>(choice.targets));
                hint.setText(choice.hint.isEmpty() ? Ui.t("已圈出 " + choice.label, "Showing " + choice.label) : choice.hint);
                hint.setVisibility(View.VISIBLE);
                break;
            }
            default: {
                if (!choice.hint.isEmpty()) ui.toast(choice.hint);
                gateShown = false;
                hideGate();
                if (beat.index < board.beats.size() - 1) go(beat.index + 1, false);
                break;
            }
        }
    }
}
