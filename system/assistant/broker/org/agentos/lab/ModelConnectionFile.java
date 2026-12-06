package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;

/**
 * {@code connection.json}: which connection the main assistant uses. Pure file rules, shared by
 * {@link ModelConnection} and its tests.
 *
 * <ul>
 * <li>{@code {"mode":"openai"}}: Codex with the signed-in ChatGPT account.</li>
 * <li>{@code {"mode":"magpie"}}: Codex through local Magpie; the model is the Magpie
 *     {@code assistant} scene binding, kept in Settings, not here.</li>
 * <li>{@code {"mode":"agy_acp","model":"<agy model id>","codex":"openai|magpie"}}: new conversations
 *     go to {@code agy acp} directly. {@code codex} is the route Codex keeps for the conversations it
 *     already owns (the connection in use before the switch), so a Magpie conversation stays on Magpie
 *     and is never moved to the ChatGPT account. The Magpie {@code assistant} scene binding is left
 *     exactly as it was, so switching back to Magpie restores the previous route.</li>
 * </ul>
 * Writes are temp + fsync + atomic rename, owner-only.
 */
final class ModelConnectionFile {
    static final String OPENAI = "openai", MAGPIE = "magpie", AGY = AgyAcpPolicy.DIRECT_MODE;
    static final List<String> MODES = Arrays.asList(OPENAI, MAGPIE, AGY);

    private ModelConnectionFile() {}

    /** The stored settings ({@code openai} when absent). Throws for an unknown mode. */
    static JSONObject read(File file) throws Exception {
        JSONObject value = file.isFile() ? new JSONObject(text(file)) : new JSONObject().put("mode", OPENAI);
        if (!MODES.contains(value.optString("mode")))
            throw new IOException("Invalid model connection configuration. Select the connection again.");
        if (AGY.equals(value.optString("mode"))) {
            if (!AgyAcpPolicy.validModel(value.optString("model")))
                throw new IOException("Invalid model connection configuration. Select the connection again.");
            // Absent only in records written before the Codex route was kept; ModelConnection resolves it.
            if (value.has("codex") && !CODEX_ROUTES.contains(value.optString("codex")))
                throw new IOException("Invalid model connection configuration. Select the connection again.");
        }
        return value;
    }

    /** The routes Codex itself can run on. */
    static final List<String> CODEX_ROUTES = Arrays.asList(OPENAI, MAGPIE);

    /** The record to store for [mode]; [model] is the agy model id for {@code agy_acp}, ignored otherwise. */
    static JSONObject next(String mode, String model) throws Exception { return next(mode, model, OPENAI); }

    /** As {@link #next(String, String)}; [codex] is the route Codex keeps for its own conversations in {@code agy_acp}. */
    static JSONObject next(String mode, String model, String codex) throws Exception {
        if (!MODES.contains(mode)) throw new IOException("Unknown model connection");
        if (AGY.equals(mode)) {
            if (model == null || !AgyAcpPolicy.validModel(model)) throw new IOException("INVALID_ARGUMENT");
            if (!CODEX_ROUTES.contains(codex)) throw new IOException("INVALID_ARGUMENT");
            return new JSONObject().put("mode", AGY).put("model", model).put("codex", codex);
        }
        return new JSONObject().put("mode", mode);
    }

    static void write(File file, JSONObject next) throws Exception {
        File directory = file.getParentFile();
        if (directory != null) {
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Model connection directory unavailable");
            directory.setReadable(false, false); directory.setReadable(true, true);
            directory.setExecutable(false, false); directory.setExecutable(true, true);
        }
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(next.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        temporary.setReadable(false, false); temporary.setReadable(true, true);
        temporary.setWritable(false, false); temporary.setWritable(true, true);
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static String text(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) { out.write(buffer, 0, n); if (out.size() > 65536) throw new IOException("Model connection record too large"); }
        }
        return out.toString("UTF-8");
    }
}
