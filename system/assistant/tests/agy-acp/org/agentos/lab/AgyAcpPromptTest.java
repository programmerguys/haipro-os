package org.agentos.lab;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** The agy prompt is the Codex turn input plus the harness context, in ACP content blocks. */
public final class AgyAcpPromptTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3};
    static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0};

    public static void main(String[] args) throws Exception {
        Map<String, byte[]> disk = Map.of("/shot.png", PNG, "/photo.jpg", JPEG, "/notes.bin", new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});
        AgyAcpPrompt.Files files = (path, max) -> { byte[] b = disk.get(path); if (b == null || b.length > max) throw new IOException("missing"); return b; };
        JSONArray input = new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", "Book a table"))
                .put(new JSONObject().put("type", "localImage").put("path", "/shot.png"))
                .put(new JSONObject().put("type", "skill").put("name", "taku-open-access").put("path", "/skills/taku-open-access/SKILL.md"))
                .put(new JSONObject().put("type", "localImage").put("path", "/photo.jpg"))
                .put(new JSONObject().put("type", "localImage").put("path", "/notes.bin"))
                .put(new JSONObject().put("type", "localImage").put("path", "/missing.png"))
                .put(new JSONObject().put("type", "mention").put("name", "ignored"));
        JSONArray prompt = AgyAcpPrompt.prompt(List.of("<taku_context_update revision=\"1\">A</taku_context_update>", "<taku_context_update revision=\"2\">B</taku_context_update>"), input, true, files);
        check(prompt.length() == 8, "two context blocks then six input blocks: " + prompt.length());
        check(prompt.getJSONObject(0).getString("text").contains("revision=\"1\"") && prompt.getJSONObject(1).getString("text").contains("revision=\"2\""), "context first, in order");
        check(prompt.getJSONObject(2).getString("text").equals("Book a table"), "the user's text as is");
        JSONObject png = prompt.getJSONObject(3);
        check(png.getString("type").equals("image") && png.getString("mimeType").equals("image/png")
                && java.util.Arrays.equals(Base64.getDecoder().decode(png.getString("data")), PNG), "screenshot embedded as an ACP image block");
        check(prompt.getJSONObject(4).getString("text").contains("taku-open-access") && prompt.getJSONObject(4).getString("text").contains("SKILL.md"), "selected skill named with its file");
        check(prompt.getJSONObject(5).getString("mimeType").equals("image/jpeg"), "jpeg detected from its bytes");
        check(prompt.getJSONObject(6).getString("type").equals("text") && prompt.getJSONObject(6).getString("text").contains("/notes.bin"), "not an image: described by path");
        check(prompt.getJSONObject(7).getString("type").equals("text") && prompt.getJSONObject(7).getString("text").contains("/missing.png"), "unreadable image: described by path");

        JSONArray textOnly = AgyAcpPrompt.blocks(input, false, files);
        for (int i = 0; i < textOnly.length(); i++) check(textOnly.getJSONObject(i).getString("type").equals("text"), "an agent without image input gets text only");
        check(AgyAcpPrompt.mime(new byte[]{'G', 'I', 'F', '8', '9', 'a'}).equals("image/gif") && AgyAcpPrompt.mime(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'}).equals("image/webp")
                && AgyAcpPrompt.mime(new byte[]{1, 2}) == null && AgyAcpPrompt.mime(null) == null, "image types by signature only");
        AgyAcpPrompt.Files huge = (path, max) -> { throw new IOException("too large"); };
        check(AgyAcpPrompt.image("/shot.png", huge) == null, "an image over the limit is not embedded");
        JSONArray hinted = AgyAcpPrompt.blocks(new JSONArray().put(new JSONObject().put("type", "skillHint")
                .put("name", "taku-app-development").put("path", "/skills/taku-app-development/SKILL.md")), false, files);
        check(hinted.length() == 1 && hinted.getJSONObject(0).getString("text").contains("taku-app-development")
                && hinted.getJSONObject(0).getString("text").contains("/skills/taku-app-development/SKILL.md")
                && hinted.getJSONObject(0).getString("text").contains("ignore this note"), "a skill hint names the skill and its file, and stays advisory");
        imageBudget();
        trustedPaths();
        System.out.println("AgyAcpPromptTest: " + checks + " checks passed");
    }

    static byte[] png(int size) { byte[] b = new byte[size]; System.arraycopy(PNG, 0, b, 0, PNG.length); return b; }

    /** One raw-byte budget for every image of a turn (screenshot and attachments). */
    static void imageBudget() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("agy-budget").toFile();
        int mib = 1024 * 1024;
        JSONArray over = new JSONArray().put(new JSONObject().put("type", "text").put("text", "hi"));
        JSONArray within = new JSONArray(over.toString());
        for (int i = 0; i < 4; i++) {
            java.io.File f = new java.io.File(dir, "big" + i + ".png");
            java.nio.file.Files.write(f.toPath(), png(4 * mib));
            over.put(new JSONObject().put("type", "localImage").put("path", f.getPath()));
            if (i < 2) within.put(new JSONObject().put("type", "localImage").put("path", f.getPath()));
        }
        AgyAcpPrompt.checkImageBudget(within);
        check(true, "8 MiB of images in one turn is within budget");
        try { AgyAcpPrompt.checkImageBudget(over); throw new AssertionError("16 MiB accepted"); }
        catch (IOException e) { check(e.getMessage().equals("AGY_IMAGES_TOO_LARGE"), "16 MiB of images is refused up front"); }
        // Enforced again while embedding (files that grew after the check).
        AgyAcpPrompt.Files grown = (path, max) -> png(7 * mib);
        JSONArray three = new JSONArray();
        for (int i = 0; i < 3; i++) three.put(new JSONObject().put("type", "localImage").put("path", "/x" + i + ".png"));
        try { AgyAcpPrompt.blocks(three, true, grown); throw new AssertionError("21 MiB embedded"); }
        catch (IOException e) { check(e.getMessage().equals("AGY_IMAGES_TOO_LARGE"), "embedding stops at the turn budget"); }
        check(AgyAcpPrompt.blocks(three, false, grown).length() == 3, "nothing is read when images are not embedded");
        check(AgyAcpPrompt.MAX_TURN_IMAGE_BYTES >= 12L * mib && AgyAcpPrompt.MAX_TURN_IMAGE_BYTES <= 16L * mib, "budget in the 12-16 MiB range");
    }

    /** Screenshot and attachments share one canonical trusted-directory check (no symlink escapes). */
    static void trustedPaths() throws Exception {
        java.io.File base = java.nio.file.Files.createTempDirectory("agy-trusted").toFile().getCanonicalFile();
        java.io.File tasks = new java.io.File(base, "tasks"), task = new java.io.File(tasks, "task-1"), other = new java.io.File(base, "secret");
        task.mkdirs(); other.mkdirs();
        java.io.File shot = new java.io.File(task, "context.png");
        java.nio.file.Files.write(shot.toPath(), PNG);
        java.io.File secret = new java.io.File(other, "context.png");
        java.nio.file.Files.write(secret.toPath(), PNG);
        check(shot.getPath().equals(ComposerInput.trustedScreenshot(tasks, task, shot.getPath())), "the task's own screenshot is accepted");
        check(ComposerInput.trustedScreenshot(tasks, task, secret.getPath()) == null, "a file outside the task directory is refused");
        check(ComposerInput.trustedScreenshot(tasks, task, task.getPath() + "/../../secret/context.png") == null, "dot-dot escapes are refused");
        check(ComposerInput.trustedScreenshot(tasks, other, secret.getPath()) == null, "a directory outside the task root is refused");
        java.io.File linked = new java.io.File(tasks, "task-2");
        linked.mkdirs();
        java.nio.file.Files.createSymbolicLink(new java.io.File(linked, "context.png").toPath(), secret.toPath());
        check(ComposerInput.trustedScreenshot(tasks, linked, new java.io.File(linked, "context.png").getPath()) == null, "a screenshot symlink out of the task directory is refused");
        java.nio.file.Files.write(new java.io.File(task, "other.png").toPath(), PNG);
        check(ComposerInput.trustedScreenshot(tasks, task, new java.io.File(task, "other.png").getPath()) == null, "only context.png is a screenshot");
        check(ComposerInput.trustedScreenshot(tasks, task, "") == null && ComposerInput.trustedScreenshot(tasks, task, new java.io.File(task, "missing.png").getPath()) == null, "missing files are refused");

        java.io.File attachments = new java.io.File(base, "composer-attachments");
        attachments.mkdirs();
        java.io.File photo = new java.io.File(attachments, "photo.png");
        java.nio.file.Files.write(photo.toPath(), PNG);
        java.nio.file.Files.createSymbolicLink(new java.io.File(attachments, "escape.png").toPath(), secret.toPath());
        JSONArray input = new JSONArray();
        ComposerInput.appendAttachments(input, new JSONArray().put(new JSONObject().put("path", photo.getPath()).put("name", "photo.png").put("mime", "image/png")), attachments);
        check(input.length() == 1 && input.getJSONObject(0).getString("type").equals("localImage"), "an attachment inside the trusted directory is accepted");
        try {
            ComposerInput.appendAttachments(new JSONArray(), new JSONArray().put(new JSONObject().put("path", new java.io.File(attachments, "escape.png").getPath()).put("name", "e").put("mime", "image/png")), attachments);
            throw new AssertionError("symlinked attachment accepted");
        } catch (IOException e) { check(e.getMessage().equals("ATTACHMENT_UNAVAILABLE"), "an attachment symlink out of the trusted directory is refused (same check)"); }

        // The Assistant writes attachments to the shared runtime folder whenever it exists: agy reads either folder.
        java.io.File runtime = new java.io.File(base, "runtime-attachments");
        runtime.mkdirs();
        java.io.File wakeShot = new java.io.File(runtime, "00000000-0000-4000-8000-0000000000aa");
        java.nio.file.Files.write(wakeShot.toPath(), PNG);
        JSONArray wake = new JSONArray().put(new JSONObject().put("path", wakeShot.getPath()).put("name", "screenshot.png")
                .put("mime", "image/png").put("size", PNG.length).put("source", "invocation"));
        JSONArray both = new JSONArray();
        ComposerInput.appendAttachments(both, wake, runtime, attachments);
        check(both.length() == 1 && both.getJSONObject(0).getString("type").equals("localImage")
                && both.getJSONObject(0).getString("path").equals(wakeShot.getCanonicalPath()),
                "the side-key screenshot in the runtime folder reaches agy once, as a localImage");
        try {
            ComposerInput.appendAttachments(new JSONArray(), wake, attachments);
            throw new AssertionError("a file outside every trusted folder was accepted");
        } catch (IOException e) { check(e.getMessage().equals("ATTACHMENT_UNAVAILABLE"), "a folder not trusted is still refused"); }

        // A text-only runtime (T3) shows the images in the chat and is told the truth about them.
        JSONArray images = ComposerInput.imageItems(new JSONArray(wake.toString())
                .put(new JSONObject().put("path", new java.io.File(attachments, "escape.png").getPath()).put("mime", "image/png"))
                .put(new JSONObject().put("path", photo.getPath()).put("mime", "application/pdf")), runtime, attachments);
        check(images.length() == 1 && images.getJSONObject(0).getString("path").equals(wakeShot.getCanonicalPath()),
                "only trusted image attachments become chat images");
        JSONObject request = new JSONObject().put("prompt", "我在干什么").put("foreground", "com.xingin.xhs/.index.v2.IndexActivityV2");
        String note = ComposerInput.textOnlyContext(request, 1);
        check(note.contains("com.xingin.xhs") && note.contains("receives text only"), "T3 learns the app and that it cannot see the image");
        check(ComposerInput.textOnlyContext(new JSONObject().put("foreground", "Taku Agent"), 0).isEmpty(), "nothing to add, nothing added");
        check(ComposerInput.textOnlyContext(new JSONObject().put("foreground", "org.agentos.agent/.home.HomeActivity"), 0).isEmpty(),
                "Taku's own window is not where the user was");
        check(ComposerInput.textOnlyContext(new JSONObject().put("foreground", "com.xingin.xhs/.A").put("invocationScreenshotSkip", "screenshot_disabled"), 0)
                .contains("(screenshot_disabled)"), "the skip reason is stated");
        check(!ComposerInput.isNote("我在干什么"), "the user's words stay the user's");
    }
}
