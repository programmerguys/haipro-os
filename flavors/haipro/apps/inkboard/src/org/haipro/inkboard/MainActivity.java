package org.haipro.inkboard;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.haipro.inkboard.core.Board;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Taku;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.json.JSONObject;

/**
 * HaiPro InkBoard, the catalog: every ink board the Agent drew for the owner ({@code inkboard/list}), newest
 * first, as cards with a thumbnail of the finished board, the title, the summary, the number of beats and when it
 * changed. Search narrows by title, summary and narration; a long press archives, restores or deletes. Tapping a
 * card opens the step-by-step player ({@link PlayerActivity}). New boards come from the Agent: "Ask Taku" opens
 * it with a draft, nothing is sent until the owner sends it.
 */
public final class MainActivity extends SuiteActivity {
    /** Finished boards by id and version, for thumbnails; the player fetches its own copy. */
    static final Map<String, Board> BOARDS = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private String query = "";
    private boolean archived;
    private EditText search;
    private LinearLayout list;
    private TextView archiveToggle;
    private int generation;

    @Override protected String pageTitle() { return Ui.t("白板", "InkBoard"); }

    @Override protected String pageSubtitle() {
        return Ui.t("Taku 边画边讲的分节墨水白板，点开逐步看", "Step-by-step ink boards Taku drew for you; open one to walk through it");
    }

    @Override protected void onHeader(Ui.Header header) {
        archiveToggle = header.action(Ui.t("已归档", "Archived"), v -> {
            archived = !archived;
            archiveToggle.setText(archived ? Ui.t("全部", "Active") : Ui.t("已归档", "Archived"));
            showLoading();
            load();
        });
        header.action(Ui.t("让 Taku 画", "Ask Taku"), v -> askTaku(null));
    }

    @Override protected void load() {
        int ticket = ++generation;
        JSONObject args = Broker.args("limit", 200);
        try {
            if (!query.isBlank()) args.put("query", query);
            if (archived) args.put("includeArchived", true);
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        Broker.call(this, "inkboard/list", args, reply -> {
            if (ticket != generation) return;
            if (!reply.ok) { fail(reply); return; }
            List<Board.Summary> rows = Board.Summary.list(reply.result);
            if (archived) rows.removeIf(row -> !row.archived);
            render(rows, reply.result.optInt("total", rows.size()));
        });
    }

    private void render(List<Board.Summary> rows, int total) {
        LinearLayout page = ui.column();
        if (search == null) {
            search = ui.field(Ui.t("搜索标题、摘要或讲解内容", "Search titles, summaries and narration"), false);
            search.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                public void onTextChanged(CharSequence s, int a, int b, int c) {}
                public void afterTextChanged(Editable s) {
                    String next = s.toString().strip();
                    if (next.equals(query)) return;
                    query = next;
                    main.removeCallbacksAndMessages(null);
                    main.postDelayed(MainActivity.this::load, 250);
                }
            });
        }
        if (search.getParent() != null) ((LinearLayout) search.getParent()).removeView(search);
        page.addView(search, Ui.fill());
        TextView count = ui.label(archived ? Ui.t("已归档 · " + rows.size(), "Archived · " + rows.size())
                : query.isEmpty() ? Ui.t("全部白板 · " + total, "All boards · " + total) : Ui.t("搜索结果 · " + rows.size(), "Results · " + rows.size()));
        page.addView(count, ui.gap(Ui.fill(), 18));
        list = ui.column();
        page.addView(list, ui.gap(Ui.fill(), 10));
        if (rows.isEmpty()) {
            if (!query.isEmpty()) list.addView(ui.message(Ui.t("没有匹配的白板", "No board matches"), Ui.t("换个词试试", "Try other words"), null, null));
            else if (archived) list.addView(ui.message(Ui.t("没有归档的白板", "No archived boards"), null, null, null));
            else list.addView(ui.message(Ui.t("还没有白板", "No boards yet"),
                    Ui.t("让 Taku 用一块会逐步讲的墨水白板解释一个流程、一个机制或一段架构。", "Ask Taku to explain a flow, a mechanism or an architecture on an ink board it draws step by step."),
                    Ui.t("让 Taku 画一块", "Ask Taku for one"), v -> askTaku(null)));
        }
        for (Board.Summary row : rows) list.addView(card(row), ui.gap(Ui.fill(), 12));
        show(ui.scroll(page));
    }

    private View card(Board.Summary row) {
        LinearLayout card = ui.card(v -> open(row));
        card.setOnLongClickListener(v -> { manage(row); return true; });
        FrameLayout thumb = new FrameLayout(this);
        thumb.setBackground(ui.shape(Ink.PAPER, ui.stroke, 12));
        thumb.setClipToOutline(true);
        card.addView(thumb, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(164)));
        loadThumb(row, thumb);
        TextView title = ui.heading(row.title);
        card.addView(title, ui.gap(Ui.fill(), 12));
        if (!row.summary.isEmpty()) {
            TextView summary = ui.muted(row.summary);
            summary.setMaxLines(2);
            summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
            card.addView(summary, ui.gap(Ui.fill(), 6));
        }
        LinearLayout meta = ui.row();
        meta.addView(ui.status(Ui.t(row.beatCount + " 节", row.beatCount + (row.beatCount == 1 ? " beat" : " beats")), Ink.ACCENT));
        if (row.gateCount > 0) {
            LinearLayout.LayoutParams p = Ui.wrap();
            p.leftMargin = ui.dp(6);
            meta.addView(ui.status(Ui.t(row.gateCount + " 个检查点", row.gateCount + " checkpoint" + (row.gateCount == 1 ? "" : "s")), ui.text3), p);
        }
        if (row.archived) {
            LinearLayout.LayoutParams p = Ui.wrap();
            p.leftMargin = ui.dp(6);
            meta.addView(ui.status(Ui.t("已归档", "Archived"), ui.text3), p);
        }
        meta.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));
        meta.addView(ui.text(Ui.t("更新于 ", "Updated ") + Fmt.ago(row.updatedAt, System.currentTimeMillis(), Ui.zh()), 12, ui.text3));
        card.addView(meta, ui.gap(Ui.fill(), 12));
        if (!row.outline.isEmpty()) {
            StringBuilder outline = new StringBuilder();
            for (int i = 0; i < row.outline.size() && i < 4; i++) {
                if (i > 0) outline.append("  ·  ");
                outline.append(i + 1).append(' ').append(row.outline.get(i));
            }
            if (row.outline.size() > 4) outline.append("  …");
            card.addView(ui.oneLine(ui.text(outline, 12, ui.text2)), ui.gap(Ui.fill(), 8));
        }
        return card;
    }

    private void loadThumb(Board.Summary row, FrameLayout frame) {
        String key = row.id + "@" + row.updatedAt;
        Board cached = BOARDS.get(key);
        if (cached != null) { thumb(frame, cached); return; }
        Broker.call(this, "inkboard/get", Broker.args("id", row.id), reply -> {
            if (!reply.ok) { thumbNote(frame, Ui.t("预览不可用", "Preview unavailable") + " · " + reply.code); return; }
            try {
                Board board = Board.parse(reply.result.optJSONObject("board"));
                BOARDS.put(key, board);
                thumb(frame, board);
            } catch (Board.BoardException broken) {
                thumbNote(frame, broken.getMessage());
            }
        });
    }

    private void thumb(FrameLayout frame, Board board) {
        frame.removeAllViews();
        InkCanvasView view = new InkCanvasView(this, true);
        view.setBoard(board);
        frame.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void thumbNote(FrameLayout frame, String note) {
        frame.removeAllViews();
        TextView t = ui.text(note, 12, Ink.MUTED);
        t.setGravity(Gravity.CENTER);
        frame.addView(t, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void open(Board.Summary row) {
        startActivity(new Intent(this, PlayerActivity.class).putExtra(PlayerActivity.EXTRA_ID, row.id).putExtra(PlayerActivity.EXTRA_TITLE, row.title));
    }

    private void manage(Board.Summary row) {
        Sheet sheet = new Sheet(ui, row.title);
        sheet.text(Ui.t(row.beatCount + " 节 · 创建于 " + Fmt.ago(row.createdAt, System.currentTimeMillis(), true),
                row.beatCount + " beats · created " + Fmt.ago(row.createdAt, System.currentTimeMillis(), false)));
        sheet.action(Ui.t("删除", "Delete"), false, () -> { confirmDelete(row); return true; });
        sheet.action(row.archived ? Ui.t("恢复", "Restore") : Ui.t("归档", "Archive"), false, () -> {
            mutate(row.archived ? "inkboard/unarchive" : "inkboard/archive", row,
                    row.archived ? Ui.t("已恢复", "Restored") : Ui.t("已归档", "Archived"));
            return true;
        });
        sheet.action(Ui.t("打开", "Open"), true, () -> { open(row); return true; });
        sheet.show();
    }

    private void confirmDelete(Board.Summary row) {
        new Sheet(ui, Ui.t("删除《" + row.title + "》？", "Delete \"" + row.title + "\"?"))
                .text(Ui.t("白板和它的每一节都会从本机任务服务中删除，不能撤销。只是不想看到它可以先归档。",
                        "The board and every beat are removed from the task service on this phone. This cannot be undone; archive it to just hide it."))
                .action(Ui.t("取消", "Cancel"), false, null)
                .action(Ui.t("删除", "Delete"), true, () -> { mutate("inkboard/delete", row, Ui.t("已删除", "Deleted")); return true; })
                .show();
    }

    private void mutate(String method, Board.Summary row, String done) {
        Broker.call(this, method, Broker.args("id", row.id), reply -> {
            if (!reply.ok) {
                if (reply.needsGrant()) { show(gate(reply)); return; }
                ui.toast(PlayerActivity.explain(reply) + " · " + reply.code);
                return;
            }
            ui.toast(done);
            load();
        });
    }

    /** Opens the Taku Agent with a draft asking for a board; the owner edits and sends it. */
    void askTaku(String topic) {
        String text = Ui.t("请用 HaiPro 白板（inkboard/save）画一块分节讲解的墨水白板：" + (topic == null ? "" : topic),
                "Draw me a step-by-step HaiPro ink board (inkboard/save) that explains: " + (topic == null ? "" : topic));
        if (!Taku.draft(this, text)) ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
    }

    /** Failures name the board-specific cause (old task service, storage off) instead of a generic "request failed". */
    @Override protected void fail(Envelope reply) {
        if (reply.needsGrant()) { show(gate(reply)); return; }
        LinearLayout page = ui.column();
        page.addView(ui.message(PlayerActivity.explain(reply), reply.code, Ui.t("重试", "Retry"), v -> { showLoading(); load(); }), Ui.fill());
        show(ui.scroll(page));
    }
}
