package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One agy turn's {@code session/prompt} content, built from exactly what a Codex turn receives: the
 * harness context messages ({@link HarnessContext}'s {@code <taku_context_update>} blocks, which Codex
 * gets through {@code thread/inject_items}) followed by the native turn input ({@link ComposerInput}:
 * the user's text, a panel note, attached plugins, the opted-in screenshot, selected skills and
 * attachments). Pure: file reads go through {@link Files}.
 */
final class AgyAcpPrompt {
    private AgyAcpPrompt() {}

    /** Larger images are described by path instead of embedded (the prompt is one stdio line). */
    static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    /**
     * All images of one turn together (screenshot and attachments, raw bytes): the prompt is one stdio
     * line, Base64 grows it by a third and the broker holds it in memory, so eight 8 MiB images must not
     * become one 85 MB line. A turn over this budget is refused with {@code AGY_IMAGES_TOO_LARGE}.
     */
    static final long MAX_TURN_IMAGE_BYTES = 12L * 1024 * 1024;

    /** Refuses ({@code AGY_IMAGES_TOO_LARGE}) a turn whose image files together exceed {@link #MAX_TURN_IMAGE_BYTES}. */
    static void checkImageBudget(JSONArray input) throws IOException {
        long total = 0;
        if (input != null) for (int i = 0; i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item == null || !"localImage".equals(item.optString("type"))) continue;
            total += Math.max(0, new File(item.optString("path")).length());
            if (total > MAX_TURN_IMAGE_BYTES) throw new IOException(AgyAcpRuntime.IMAGES_TOO_LARGE);
        }
    }

    interface Files { byte[] read(String path, int max) throws IOException; }

    static final Files DISK = (path, max) -> {
        File file = new File(path);
        if (!file.isFile() || file.length() > max) throw new IOException("IMAGE_UNAVAILABLE");
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) != -1) { out.write(buffer, 0, n); if (out.size() > max) throw new IOException("IMAGE_UNAVAILABLE"); }
            return out.toByteArray();
        }
    };

    /** The whole prompt: context messages first, then the turn input. */
    static JSONArray prompt(List<String> context, JSONArray input, boolean images, Files files) throws Exception {
        JSONArray blocks = new JSONArray();
        for (String message : context) blocks.put(text(message));
        JSONArray turn = blocks(input, images, files);
        for (int i = 0; i < turn.length(); i++) blocks.put(turn.get(i));
        return blocks;
    }

    /**
     * Native input items as ACP content blocks: {@code text} as is; {@code localImage} embedded as an
     * {@code image} block when the agent takes images (else, or when unreadable, described by path);
     * {@code skill} as an instruction naming its file, {@code skillHint} as a softer pointer to one. Anything else is dropped.
     */
    static JSONArray blocks(JSONArray input, boolean images, Files files) throws Exception {
        JSONArray blocks = new JSONArray();
        if (input == null) return blocks;
        long[] embedded = {0};
        for (int i = 0; i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item == null) continue;
            switch (item.optString("type")) {
                case "text": blocks.put(text(item.optString("text"))); break;
                case "localImage": {
                    String path = item.optString("path");
                    JSONObject image = images ? image(path, files, embedded) : null;
                    blocks.put(image != null ? image : text("User-selected image (not embedded): " + path));
                    break;
                }
                case "skill":
                    blocks.put(text("Use the Taku skill \"" + item.optString("name") + "\" for this request. Its instructions are at "
                            + item.optString("path") + "; read them before acting."));
                    break;
                case "skillHint":
                    String intro = "taku-app-development".equals(item.optString("name"))
                            ? "This request looks like it asks for an app to build and install. " : "";
                    blocks.put(text(intro + "Before choosing how, read the Taku skill \""
                            + item.optString("name") + "\" at " + item.optString("path")
                            + " and follow its route guidance. If the user wants something else, ignore this note."));
                    break;
                default:
            }
        }
        return blocks;
    }

    static JSONObject text(String value) throws Exception { return new JSONObject().put("type", "text").put("text", value); }

    /** An ACP image block for [path], or null when it is not a readable PNG/JPEG/GIF/WebP within the limit. */
    static JSONObject image(String path, Files files) {
        try { return image(path, files, new long[]{0}); } catch (IOException tooLarge) { return null; }
    }

    /**
     * As {@link #image(String, Files)}, counting the bytes embedded so far this turn in [embedded];
     * throws {@code AGY_IMAGES_TOO_LARGE} once they exceed {@link #MAX_TURN_IMAGE_BYTES}.
     */
    static JSONObject image(String path, Files files, long[] embedded) throws IOException {
        byte[] bytes;
        try { bytes = files.read(path, MAX_IMAGE_BYTES); } catch (Exception unavailable) { return null; }
        String mime = mime(bytes);
        if (mime == null) return null;
        embedded[0] += bytes.length;
        if (embedded[0] > MAX_TURN_IMAGE_BYTES) throw new IOException(AgyAcpRuntime.IMAGES_TOO_LARGE);
        try { return new JSONObject().put("type", "image").put("mimeType", mime).put("data", Base64.getEncoder().encodeToString(bytes)); }
        catch (Exception impossible) { return null; }
    }

    /** The image type from its leading bytes; null for anything else. */
    static String mime(byte[] b) {
        if (b == null) return null;
        if (b.length >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length >= 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff) return "image/jpeg";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return "image/gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }
}
