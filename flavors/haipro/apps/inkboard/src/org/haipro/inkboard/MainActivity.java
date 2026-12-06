package org.haipro.inkboard;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.Taku;
import org.haipro.suite.Ui;

/**
 * HaiPro InkBoard: a full-screen ink board. The board survives restarts in an app-private file; "Save"
 * writes a cropped PNG to {@code Pictures/HaiPro/InkBoard/} through MediaStore (no storage permission), from
 * where it can be shared or handed to the Taku Agent as a draft that names the file, so a conversation can
 * refer to it. No network, no broker data.
 */
public final class MainActivity extends Activity {
    static final String FOLDER = Environment.DIRECTORY_PICTURES + "/HaiPro/InkBoard";
    private Ui ui;
    private InkView board;
    private TextView undo, count, width;
    private File state;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = Ui.of(this);
        state = new File(getFilesDir(), "board.bin");
        FrameLayout root = new FrameLayout(this);
        board = new InkView(this, ui.text, ui.bg);
        root.addView(board, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Top: the family mark, the name and a quiet stroke count; nothing else over the paper.
        LinearLayout top = ui.row();
        top.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        top.addView(icon, new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
        TextView name = ui.heading(Ui.t("白板", "InkBoard"));
        LinearLayout.LayoutParams np = Ui.weight(1);
        np.leftMargin = ui.dp(10);
        top.addView(name, np);
        count = ui.text("", 12, ui.text3);
        top.addView(count);
        root.addView(top, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Bottom: one capsule toolbar.
        LinearLayout bar = ui.row();
        bar.setBackground(ui.shape(ui.card, ui.stroke, 999));
        bar.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        undo = tool(bar, Ui.t("撤销", "Undo"), () -> board.undo());
        tool(bar, Ui.t("清空", "Clear"), () -> {
            if (board.strokeCount() == 0) return;
            new Sheet(ui, Ui.t("清空白板？", "Clear the board?")).text(Ui.t("清空后仍可撤销。", "You can still undo it."))
                    .action(Ui.t("取消", "Cancel"), false, null).action(Ui.t("清空", "Clear"), true, () -> { board.clear(); return true; }).show();
        });
        width = tool(bar, "", this::toggleWidth);
        tool(bar, Ui.t("适配", "Fit"), () -> board.fit());
        TextView save = ui.button(Ui.t("保存", "Save"), true, v -> save());
        save.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
        save.setMinHeight(ui.dp(36));
        LinearLayout.LayoutParams sp = Ui.wrap();
        sp.leftMargin = ui.dp(4);
        bar.addView(save, sp);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bp.bottomMargin = ui.dp(18);
        root.addView(bar, bp);

        board.setListener((strokes, canUndo) -> {
            count.setText(strokes == 0 ? Ui.t("单指书写 · 双指缩放平移", "One finger draws · two fingers pan and zoom") : strokes + Ui.t(" 笔", " strokes"));
            undo.setAlpha(canUndo ? 1f : 0.35f);
        });
        drawWidth();
        ui.install(root);
        restore();
    }

    private TextView tool(LinearLayout bar, String label, Runnable action) {
        TextView t = ui.text(label, 14, ui.text);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        t.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(ui.pressed), null, ui.shape(0xFFFFFFFF, 0, 999)));
        t.setOnClickListener(v -> action.run());
        bar.addView(t, Ui.wrap());
        return t;
    }

    private void toggleWidth() {
        float d = getResources().getDisplayMetrics().density;
        board.setPenWidth(board.penWidth() < 4 * d ? 7f * d : 3.2f * d);
        drawWidth();
    }

    private void drawWidth() {
        boolean bold = board.penWidth() >= 4 * getResources().getDisplayMetrics().density;
        width.setText(bold ? Ui.t("粗笔", "Bold") : Ui.t("细笔", "Fine"));
    }

    // ---------------------------------------------------------------- the board file

    private void restore() {
        if (!state.isFile()) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(state)))) {
            board.read(in);
        } catch (Exception unreadable) {
            // Keep the damaged file aside instead of drawing over it.
            state.renameTo(new File(getFilesDir(), "board.invalid-" + System.currentTimeMillis() + ".bin"));
        }
    }

    @Override protected void onPause() {
        super.onPause();
        File next = new File(getFilesDir(), "board.bin.tmp");
        try (FileOutputStream file = new FileOutputStream(next);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
            board.write(out);
            out.flush();
            file.getFD().sync();
        } catch (Exception failed) {
            next.delete();
            return;
        }
        if (!next.renameTo(state)) next.delete();
    }

    // ---------------------------------------------------------------- snapshots

    private void save() {
        Bitmap bitmap = board.snapshot(2048);
        if (bitmap == null) { ui.toast(Ui.t("白板还是空的", "The board is empty")); return; }
        String file = "inkboard-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now()) + ".png";
        Broker.background(() -> {
            Uri uri = null;
            ContentResolver resolver = getContentResolver();
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, file);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER);
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                if (uri == null) throw new IllegalStateException("insert");
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IllegalStateException("write");
                }
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
                Uri saved = uri;
                runOnUiThread(() -> saved(saved, file, bitmap.getWidth(), bitmap.getHeight()));
            } catch (Exception failed) {
                if (uri != null) resolver.delete(uri, null, null);
                runOnUiThread(() -> ui.toast(Ui.t("保存失败", "Could not save")));
            }
        });
    }

    private void saved(Uri uri, String file, int w, int h) {
        if (isDestroyed()) return;
        String path = Environment.getExternalStorageDirectory().getPath() + "/" + FOLDER + "/" + file;
        new Sheet(ui, Ui.t("已保存快照", "Snapshot saved"))
                .text(path + "\n" + w + " × " + h)
                .action(Ui.t("分享", "Share"), false, () -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, Ui.t("分享白板", "Share board")));
                    return true;
                })
                .action(Ui.t("在 Taku 中引用", "Use in Taku"), true, () -> {
                    if (!Taku.draft(this, Ui.t("看看我刚画的白板：", "Have a look at the board I just drew: ") + path))
                        ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
                    return true;
                }).show();
    }
}
