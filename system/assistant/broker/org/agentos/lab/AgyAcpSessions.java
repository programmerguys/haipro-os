package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONObject;

/**
 * Which runtime owns each Taku conversation, and for {@code agy_acp} conversations the bound ACP
 * session id. A conversation's runtime is fixed when it is created; changing the default connection
 * later never moves an existing conversation, so Codex and agy turns cannot cross threads.
 * Conversations missing here are Codex conversations (everything created before this file existed).
 *
 * <p>Fail-closed. When the file exists but cannot be read (I/O error, damaged JSON, wrong version,
 * over {@link #MAX_BYTES}, or any single record malformed or naming a runtime other than
 * {@code codex}/{@code agy_acp}), no conversation is answered as {@code codex}: {@link #runtime} throws
 * {@code AGY_SESSIONS_UNREADABLE}, so an agy conversation is never handed to another provider. The
 * damaged file is left in place for recovery; nothing is written over it. A write that would grow the
 * file past the limit is refused ({@code AGY_SESSIONS_FULL}) instead of producing a file that could
 * not be read back. At about 160 bytes per conversation the limit holds roughly 100,000 of them.
 *
 * <p>Concurrency. Readers (every routed call) take no lock: they read an immutable snapshot published
 * through a volatile field. Writers serialize on their own lock and fsync outside any lock a reader
 * waits for, then publish the new snapshot.
 *
 * <p>File: {@code {"version":1,"threads":{"<uuid>":{"runtime":"agy_acp","acpSessionId":"…",
 * "createdAt":…,"updatedAt":…[,"removed":"archive|delete"]}}}}, owner-only, replaced atomically
 * (temp + fsync + rename). It holds identifiers only: never prompts, replies or credentials.
 *
 * <p>Removal. The shared removal store ({@link SessionRemovalRuntime}) marks a conversation
 * {@code removed} when it archives or deletes it ({@link #markRemoved}); a deleted conversation's record
 * is then dropped when the removal completes ({@link #forget}), so the file does not only grow.
 */
final class AgyAcpSessions implements AgyAcpRuntime.Bindings {
    static final String CODEX = "codex";
    static final String AGY = AgyAcpPolicy.DIRECT_MODE;
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private final File file;
    private final int maxBytes;
    /** The last read or written content. Never mutated once published. */
    private volatile JSONObject snapshot;
    private final Object loading = new Object(), writing = new Object();
    /**
     * The shared removal store's fence ({@link SessionRemovalRuntime#pending}): true from the moment an
     * archive or delete of a conversation is accepted, before this file is marked.
     */
    private volatile java.util.function.Predicate<String> removalPending = thread -> false;

    void removalFence(java.util.function.Predicate<String> pending) { removalPending = pending == null ? thread -> false : pending; }

    AgyAcpSessions(File file) { this(file, MAX_BYTES); }
    /** Tests use a small limit. */
    AgyAcpSessions(File file, int maxBytes) { this.file = file; this.maxBytes = maxBytes; }

    static boolean validThread(String thread) { return thread != null && thread.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"); }

    /**
     * {@code agy_acp} for a registered agy conversation, {@code codex} for any other valid one.
     * Throws {@code AGY_SESSIONS_UNREADABLE} when ownership cannot be read: never guesses.
     */
    String runtime(String thread) throws IOException {
        if (!validThread(thread)) return CODEX;
        JSONObject entry = threads().optJSONObject(thread);
        return entry != null && AGY.equals(entry.optString("runtime")) ? AGY : CODEX;
    }

    boolean agy(String thread) throws IOException { return AGY.equals(runtime(thread)); }

    /** Records a new agy conversation. Refuses to re-own a thread already registered. */
    void registerAgy(String thread) throws Exception {
        if (!validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject threads = all.getJSONObject("threads");
            if (threads.has(thread)) throw new IOException("THREAD_ALREADY_BOUND");
            long now = System.currentTimeMillis();
            threads.put(thread, new JSONObject().put("runtime", AGY).put("acpSessionId", "").put("createdAt", now).put("updatedAt", now));
            save(all);
        }
    }

    @Override
    public String acpSession(String thread) throws Exception {
        JSONObject entry = threads().optJSONObject(thread);
        return entry == null ? "" : entry.optString("acpSessionId");
    }

    @Override
    public void bindAcpSession(String thread, String session) throws Exception {
        if (session == null || session.isEmpty() || session.length() > 256) throw new IOException("INVALID_ACP_SESSION");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject entry = all.getJSONObject("threads").optJSONObject(thread);
            if (entry == null || !AGY.equals(entry.optString("runtime"))) throw new IOException("THREAD_NOT_AGY");
            // Removal fence: an open that finishes after the archive/delete began never rebinds the conversation.
            if (!entry.optString("removed").isEmpty() || removalPending.test(thread)) throw new IOException("THREAD_REMOVED");
            entry.put("acpSessionId", session).put("updatedAt", System.currentTimeMillis());
            save(all);
        }
    }

    /**
     * The removal fence for the agy lane: true while [thread]'s archive/delete is pending in the shared
     * store, once it is marked here, or when it is not (any longer) an agy conversation. Unreadable
     * ownership counts as removed (fail closed).
     */
    @Override
    public boolean removed(String thread) {
        if (!validThread(thread) || removalPending.test(thread)) return true;
        try {
            JSONObject entry = threads().optJSONObject(thread);
            return entry == null || !AGY.equals(entry.optString("runtime")) || !entry.optString("removed").isEmpty();
        } catch (IOException unreadable) {
            return true;
        }
    }

    /** {@code archive} or {@code delete} once the removal store reached [thread]; empty otherwise (or not agy). */
    String removal(String thread) throws IOException {
        if (!validThread(thread)) return "";
        JSONObject entry = threads().optJSONObject(thread);
        return entry == null || !AGY.equals(entry.optString("runtime")) ? "" : entry.optString("removed");
    }

    /** Records that [thread] was archived or deleted. A deletion is final; archiving a deleted one keeps it deleted. */
    void markRemoved(String thread, String target) throws Exception {
        if (!"archive".equals(target) && !"delete".equals(target)) throw new IOException("INVALID_REMOVAL");
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject entry = all.getJSONObject("threads").optJSONObject(thread);
            if (entry == null || !AGY.equals(entry.optString("runtime"))) throw new IOException("THREAD_NOT_AGY");
            if ("delete".equals(entry.optString("removed")) || target.equals(entry.optString("removed"))) return;
            entry.put("removed", target).put("updatedAt", System.currentTimeMillis());
            save(all);
        }
    }

    /**
     * Clears [thread]'s archive mark (unarchive), so the agy lane serves it and it is listed again. A deleted
     * conversation stays deleted ({@code THREAD_DELETED}); one that is not archived is left as it is.
     */
    void restoreArchived(String thread) throws Exception {
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            JSONObject entry = all.getJSONObject("threads").optJSONObject(thread);
            if (entry == null || !AGY.equals(entry.optString("runtime"))) throw new IOException("THREAD_NOT_AGY");
            String removed = entry.optString("removed");
            if ("delete".equals(removed)) throw new IOException("THREAD_DELETED");
            if (!"archive".equals(removed)) return;
            entry.remove("removed");
            entry.put("updatedAt", System.currentTimeMillis());
            save(all);
        }
    }

    /** Removes [thread]'s record (the conversation itself was deleted). */
    void forget(String thread) throws Exception {
        synchronized (writing) {
            JSONObject all = new JSONObject(load().toString());
            if (all.getJSONObject("threads").remove(thread) != null) save(all);
        }
    }

    List<String> agyThreads() throws Exception {
        List<String> ids = new ArrayList<>();
        JSONObject threads = threads();
        for (Iterator<String> it = threads.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject entry = threads.optJSONObject(id);
            if (entry != null && AGY.equals(entry.optString("runtime")) && entry.optString("removed").isEmpty()) ids.add(id);
        }
        return ids;
    }

    /** Present in every loaded snapshot ({@link #load} validates it). */
    private JSONObject threads() throws IOException { return load().optJSONObject("threads"); }

    /** The current content; read from disk once. A failure is not cached, so a repaired file is picked up. */
    private JSONObject load() throws IOException {
        JSONObject current = snapshot;
        if (current != null) return current;
        synchronized (loading) {
            if (snapshot != null) return snapshot;
            JSONObject value;
            if (!file.exists()) value = empty();
            else {
                try {
                    if (!file.isFile() || file.length() > maxBytes) throw new IOException("too large or not a file");
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (FileInputStream in = new FileInputStream(file)) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = in.read(buffer)) > 0) { out.write(buffer, 0, n); if (out.size() > maxBytes) throw new IOException("too large"); }
                    }
                    value = new JSONObject(out.toString("UTF-8"));
                    if (value.optInt("version") != 1 || value.optJSONObject("threads") == null) throw new IOException("invalid");
                    validRecords(value.getJSONObject("threads"));
                } catch (Exception unreadable) {
                    System.err.println("agy conversation bindings unreadable: " + unreadable.getClass().getSimpleName());
                    throw new IOException("AGY_SESSIONS_UNREADABLE");
                }
            }
            snapshot = value;
            return value;
        }
    }

    /**
     * Every record must be well formed: a valid thread id mapped to an object whose {@code runtime} is
     * {@code codex} or {@code agy_acp} and whose {@code acpSessionId}, when present, is a short string.
     * One damaged record makes the whole file unreadable rather than letting it read as {@code codex}.
     */
    private static void validRecords(JSONObject threads) throws IOException {
        for (Iterator<String> it = threads.keys(); it.hasNext(); ) {
            String id = it.next();
            Object entry = threads.opt(id);
            if (!validThread(id) || !(entry instanceof JSONObject)) throw new IOException("invalid record");
            JSONObject record = (JSONObject) entry;
            Object runtime = record.opt("runtime");
            if (!CODEX.equals(runtime) && !AGY.equals(runtime)) throw new IOException("invalid runtime");
            Object session = record.opt("acpSessionId");
            if (session != null && !(session instanceof String && ((String) session).length() <= 256)) throw new IOException("invalid session");
            Object removed = record.opt("removed");
            if (removed != null && !"archive".equals(removed) && !"delete".equals(removed)) throw new IOException("invalid removal");
        }
    }

    private static JSONObject empty() throws IOException {
        try { return new JSONObject().put("version", 1).put("threads", new JSONObject()); }
        catch (Exception impossible) { throw new IOException("AGY_SESSIONS_UNREADABLE"); }
    }

    /** Called with {@link #writing} held. Readers keep the previous snapshot until the rename is done. */
    private void save(JSONObject value) throws Exception {
        byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) throw new IOException("AGY_SESSIONS_FULL");
        File directory = file.getParentFile();
        if (directory != null && !directory.isDirectory() && !directory.mkdirs()) throw new IOException("AGY_SESSIONS_UNWRITABLE");
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(bytes);
            out.getFD().sync();
        }
        temporary.setReadable(false, false);
        temporary.setReadable(true, true);
        temporary.setWritable(false, false);
        temporary.setWritable(true, true);
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        snapshot = value;
    }
}
