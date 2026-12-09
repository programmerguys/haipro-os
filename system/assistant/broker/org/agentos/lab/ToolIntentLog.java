package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/**
 * What the broker set out to do for a detached child, and what it finished: one append-only
 * {@code intents.ndjson} beside the child's journal.
 *
 * <p>Order is the whole contract. {@link #intent} is written before the broker acts on a call (answers
 * a permission request, runs a phone tool) and {@link #result} only after the action's effect left the
 * broker (the answer line was written to the child, the tool returned). A broker that dies in between
 * leaves the call {@link #unresolved}, and the next broker decides from {@link Pending#mutating}:
 * a call that changes nothing is simply run again; one that may have changed something is never
 * repeated and is reported as {@code INTERRUPTED_UNKNOWN}. That is at-most-once for mutating calls,
 * which is more honest than guessing whether the effect happened.
 *
 * <p>A torn last line (the broker was killed mid-append) is ignored. Once nothing is unresolved and
 * the file has grown past {@link #compactBytes}, it is rewritten empty, so it never grows without bound.
 */
final class ToolIntentLog {
    static final class Pending {
        final String callId, tool;
        final boolean mutating;
        /** Who the call acted for ({@code thread}, {@code turn}); empty when not recorded. */
        final JSONObject context;
        Pending(String callId, String tool, boolean mutating, JSONObject context) {
            this.callId = callId; this.tool = tool; this.mutating = mutating; this.context = context;
        }
    }

    private final File file;
    long compactBytes = 256 * 1024;

    ToolIntentLog(File file) { this.file = file; }

    void intent(String callId, String tool, boolean mutating) throws IOException { intent(callId, tool, mutating, null); }

    synchronized void intent(String callId, String tool, boolean mutating, JSONObject context) throws IOException {
        if (callId == null || callId.isEmpty() || callId.length() > 256) throw new IOException("INTENT_BAD_CALL");
        try {
            JSONObject line = new JSONObject().put("t", "intent").put("id", callId).put("tool", tool == null ? "" : tool).put("mutating", mutating);
            if (context != null) line.put("context", context);
            append(line);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("INTENT_NOT_WRITTEN", e); }
    }

    synchronized void result(String callId) throws IOException {
        try { append(new JSONObject().put("t", "result").put("id", callId)); }
        catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("INTENT_NOT_WRITTEN", e); }
        if (file.length() > compactBytes && unresolved().isEmpty()) compact();
    }

    /** True once [callId] has a result (or was never logged at all). */
    synchronized boolean resolved(String callId) throws IOException {
        for (Pending p : unresolved()) if (p.callId.equals(callId)) return false;
        return true;
    }

    /** Intents without a result, in the order they were logged. */
    synchronized List<Pending> unresolved() throws IOException {
        Map<String, Pending> open = new LinkedHashMap<>();
        if (!file.isFile()) return new ArrayList<>();
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        int end = text.lastIndexOf('\n');
        // Everything after the last newline is a torn append: never trusted.
        for (String raw : (end < 0 ? "" : text.substring(0, end)).split("\n")) {
            if (raw.isEmpty()) continue;
            JSONObject line;
            try { line = new JSONObject(raw); } catch (Exception damaged) { continue; }
            String id = line.optString("id");
            if (id.isEmpty()) continue;
            if ("intent".equals(line.optString("t"))) {
                JSONObject context = line.optJSONObject("context");
                open.put(id, new Pending(id, line.optString("tool"), line.optBoolean("mutating", true), context == null ? new JSONObject() : context));
            } else if ("result".equals(line.optString("t"))) open.remove(id);
        }
        return new ArrayList<>(open.values());
    }

    private void append(JSONObject line) throws IOException {
        byte[] bytes = (line.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        // One write per line: an O_APPEND write lands whole at the end of the file.
        try (FileOutputStream out = new FileOutputStream(file, true)) { out.write(bytes); }
    }

    private void compact() throws IOException {
        File next = new File(file.getParentFile(), file.getName() + ".next");
        Files.write(next.toPath(), new byte[0]);
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
