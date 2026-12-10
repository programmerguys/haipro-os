// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;

/** FM-1 Assistant side (test-fusion-tasks-host.sh): FusionTaskNoticesText wording and red lines R5 / R6 in the notifier. */
public final class FusionTaskNoticesTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    public static void main(String[] args) throws Exception {
        FusionTaskNoticesText.Words words = new FusionTaskNoticesText.Words("在跑", "等你", "完成", "没做完", "查看");
        FusionTaskNoticesText.Notice running = FusionTaskNoticesText.notice(new JSONObject().put("state", "running")
                .put("prompt", "整理今天的邮件\n然后发给我").put("message", "Taku is working."), words);
        check(running.getTitle().equals("在跑 · 整理今天的邮件") && running.getText().isEmpty(), "running: state word · first line of the task, no text repeating it");
        check(running.getOngoing() && !running.getView() && !running.getCancel(), "running is ongoing, without a button");
        check(FusionTaskNoticesText.notice(new JSONObject().put("state", "queued").put("prompt", "x"), words).getOngoing(), "queued counts as running");
        FusionTaskNoticesText.Notice needs = FusionTaskNoticesText.notice(new JSONObject().put("state", "needs_user")
                .put("prompt", "付款").put("message", "确认向楼下咖啡付款 ¥32？"), words);
        check(needs.getTitle().equals("等你 · 付款") && needs.getView() && !needs.getOngoing(), "needs: titled, with the View button");
        check(needs.getPublicTitle().equals("等你"), "on the lock screen only the state word shows, never the question");
        FusionTaskNoticesText.Notice done = FusionTaskNoticesText.notice(new JSONObject().put("state", "completed")
                .put("prompt", "查天气").put("message", "明天晴，最高 12 度。"), words);
        check(done.getTitle().equals("完成 · 查天气") && done.getText().equals("明天晴，最高 12 度。") && !done.getOngoing(), "done: the result as text, dismissable");
        FusionTaskNoticesText.Notice failed = FusionTaskNoticesText.notice(new JSONObject().put("state", "failed").put("prompt", "发周报"), words);
        check(failed.getTitle().equals("没做完 · 发周报") && failed.getText().isEmpty(), "failed with no message: no text repeating the title");
        check(FusionTaskNoticesText.notice(new JSONObject().put("state", "completed").put("prompt", "查天气").put("message", " 查天气 "), words)
                .getText().isEmpty(), "a message that only repeats the task adds no text");
        check(FusionTaskNoticesText.notice(new JSONObject().put("state", "cancelled"), words).getCancel(), "a task the user stopped takes its notification away");
        check(FusionTaskNoticesText.notice(new JSONObject().put("state", "weird"), words) == null, "an unknown state falls back to the receiver's path");
        StringBuilder longTitle = new StringBuilder();
        for (int i = 0; i < 100; i++) longTitle.append('字');
        String cut = FusionTaskNoticesText.notice(new JSONObject().put("state", "running").put("prompt", longTitle), words).getTitle();
        check(cut.codePointCount(0, cut.length()) == "在跑 · ".length() + 81, "the task title is cut to 80 code points plus an ellipsis");

        String source = new String(Files.readAllBytes(Path.of("system/assistant/src/org/agentos/assistant/FusionTaskNotices.kt")), StandardCharsets.UTF_8);
        check(!source.contains("setRequestPromotedOngoing"), "R6: the notifier never asks for promotion");
        check(source.contains("IMPORTANCE_LOW") && !source.contains("IMPORTANCE_DEFAULT") && !source.contains("IMPORTANCE_HIGH")
                && !source.contains("setSound") && !source.contains("Vibrat"), "R5: a low-importance channel, no sound, no vibration");
        check(source.contains("if (notice.text.isNotEmpty()) builder.setContentText"), "an empty text sets neither the content text nor BigText");
        check(source.contains("setOnlyAlertOnce(true)") && source.contains("setAuthenticationRequired(true)"), "alerts once; the needs button asks for an unlock");
        System.out.println("FusionTaskNoticesTest: " + checks + " checks passed");
    }
}
