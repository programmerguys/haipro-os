package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

/**
 * {@code connection.json}: the Gemini model the main assistant uses through {@code agy acp}. Pure file
 * rules, shared by {@link ModelConnection} and its tests.
 *
 * <p>The only record is {@code {"mode":"agy_acp","model":"<agy model id>"}}. A missing file, or a record
 * from an older build with another mode, reads as the default Gemini model, so every device lands on the
 * one runtime without a manual step. Writes are temp + fsync + atomic rename, owner-only.
 */
final class ModelConnectionFile {
    static final String AGY = AgyAcpPolicy.DIRECT_MODE;

    private ModelConnectionFile() {}

    /** The stored settings (the default Gemini model when absent or from an older mode). Throws for a bad model id. */
    static JSONObject read(File file) throws Exception {
        JSONObject value = file.isFile() ? new JSONObject(text(file)) : new JSONObject();
        if (!AGY.equals(value.optString("mode"))) return next(AgyAcpPolicy.DEFAULT_MODEL);
        if (!AgyAcpPolicy.validModel(value.optString("model")))
            throw new IOException("Invalid model connection configuration. Select the model again.");
        return new JSONObject().put("mode", AGY).put("model", value.getString("model"));
    }

    /** The record to store for the agy model [model]. */
    static JSONObject next(String model) throws Exception {
        if (model == null || !AgyAcpPolicy.validModel(model)) throw new IOException("INVALID_ARGUMENT");
        return new JSONObject().put("mode", AGY).put("model", model);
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
