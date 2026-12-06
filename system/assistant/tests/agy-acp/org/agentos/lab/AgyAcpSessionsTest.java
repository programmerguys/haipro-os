package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;

/** Taku thread ↔ runtime ↔ ACP session bindings persist and never move a conversation between runtimes. */
public final class AgyAcpSessionsTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    interface Io { Object run() throws Exception; }
    private static void unreadable(Io read, String what) throws Exception {
        try { read.run(); throw new AssertionError("must fail closed: " + what); }
        catch (IOException e) { check("AGY_SESSIONS_UNREADABLE".equals(e.getMessage()), what + " → " + e.getMessage()); }
    }

    public static void main(String[] args) throws Exception {
        File file = new File(Files.createTempDirectory("agy-sessions").toFile(), "agy-acp/sessions.json");
        AgyAcpSessions sessions = new AgyAcpSessions(file);
        String agy = "0b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", codex = "1b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        check(sessions.runtime(agy).equals("codex") && sessions.runtime(codex).equals("codex"), "unknown conversations are Codex");
        check(sessions.runtime("not-a-uuid").equals("codex") && sessions.runtime(null).equals("codex"), "invalid ids are Codex");
        sessions.registerAgy(agy);
        check(sessions.agy(agy) && !sessions.agy(codex), "registered agy conversation");
        try { sessions.registerAgy(agy); throw new AssertionError("re-register"); } catch (IOException e) { check(e.getMessage().equals("THREAD_ALREADY_BOUND"), "no re-owning"); }
        try { sessions.registerAgy("../x"); throw new AssertionError("bad id"); } catch (IOException e) { check(e.getMessage().equals("INVALID_THREAD_ID"), "invalid id refused"); }
        try { sessions.bindAcpSession(codex, "s1"); throw new AssertionError("codex bind"); } catch (IOException e) { check(e.getMessage().equals("THREAD_NOT_AGY"), "a Codex conversation never gets an ACP session"); }
        sessions.bindAcpSession(agy, "acp-123");
        check(sessions.acpSession(agy).equals("acp-123"), "binding stored");

        // A new broker process reads the same bindings.
        AgyAcpSessions reopened = new AgyAcpSessions(file);
        check(reopened.agy(agy) && reopened.acpSession(agy).equals("acp-123") && reopened.runtime(codex).equals("codex"), "bindings persist across restarts");
        check(reopened.agyThreads().size() == 1 && reopened.agyThreads().get(0).equals(agy), "agy conversation list");
        JSONObject raw = new JSONObject(new String(Files.readAllBytes(file.toPath()), "UTF-8"));
        JSONObject entry = raw.getJSONObject("threads").getJSONObject(agy);
        check(raw.getInt("version") == 1 && entry.getString("runtime").equals("agy_acp") && entry.getString("acpSessionId").equals("acp-123"), "file format");
        check(entry.length() == 4, "identifiers and times only: " + entry.keySet());
        check(!new File(file.getPath() + ".tmp").exists(), "atomic replace leaves no temp file");
        check(file.canRead() && !file.canExecute(), "record readable by its owner");

        // P1: a damaged file never answers "codex" for a conversation it may own (fail-closed), and is
        // neither overwritten nor treated as empty.
        Files.write(file.toPath(), "{broken".getBytes("UTF-8"));
        AgyAcpSessions damaged = new AgyAcpSessions(file);
        unreadable(() -> damaged.runtime(agy), "damaged file: the agy conversation is not routed to Codex");
        unreadable(() -> damaged.runtime(codex), "damaged file: no conversation is guessed to be Codex");
        unreadable(() -> damaged.agy(agy), "agy() fails closed too");
        unreadable(() -> damaged.acpSession(agy), "no ACP session is read from a damaged file");
        check(damaged.runtime("not-a-uuid").equals("codex"), "ids that can never be agy-owned stay Codex");
        check(new String(Files.readAllBytes(file.toPath()), "UTF-8").equals("{broken"), "damaged file preserved");
        try { damaged.registerAgy(codex); throw new AssertionError("write over damaged"); }
        catch (IOException expected) { check(expected.getMessage().equals("AGY_SESSIONS_UNREADABLE"), "no write over a damaged record"); }
        check(new String(Files.readAllBytes(file.toPath()), "UTF-8").equals("{broken"), "still preserved after a refused write");
        // Wrong version / missing threads: also unreadable, not empty.
        Files.write(file.toPath(), "{\"version\":2,\"threads\":{}}".getBytes("UTF-8"));
        unreadable(() -> new AgyAcpSessions(file).runtime(agy), "unknown version fails closed");
        Files.write(file.toPath(), "{\"version\":1}".getBytes("UTF-8"));
        unreadable(() -> new AgyAcpSessions(file).runtime(agy), "missing threads fails closed");
        // One malformed record or an unknown runtime: the whole file fails closed, never falls back to "codex".
        String good = "\"" + agy + "\":{\"runtime\":\"agy_acp\",\"acpSessionId\":\"acp-123\"}";
        String[] badRecords = {
                "\"" + codex + "\":{\"runtime\":\"gemini\"}",
                "\"" + codex + "\":{\"runtime\":\"\"}",
                "\"" + codex + "\":{}",
                "\"" + codex + "\":{\"runtime\":7}",
                "\"" + codex + "\":\"agy_acp\"",
                "\"" + codex + "\":null",
                "\"" + codex + "\":{\"runtime\":\"agy_acp\",\"acpSessionId\":42}",
                "\"not-a-uuid\":{\"runtime\":\"agy_acp\"}",
        };
        for (String bad : badRecords) {
            Files.write(file.toPath(), ("{\"version\":1,\"threads\":{" + good + "," + bad + "}}").getBytes("UTF-8"));
            AgyAcpSessions broken = new AgyAcpSessions(file);
            unreadable(() -> broken.runtime(codex), "malformed record " + bad + ": its thread is not guessed to be Codex");
            unreadable(() -> broken.runtime(agy), "malformed record " + bad + ": the rest of the file is not trusted either");
            unreadable(broken::agyThreads, "malformed record " + bad + ": no partial agy list");
        }
        Files.write(file.toPath(), ("{\"version\":1,\"threads\":{" + good + ",\"" + codex + "\":{\"runtime\":\"codex\"}}}").getBytes("UTF-8"));
        AgyAcpSessions explicit = new AgyAcpSessions(file);
        check(explicit.runtime(codex).equals("codex") && explicit.agy(agy), "an explicit codex record is valid");
        // A failure is not cached: once repaired, routing resumes.
        Files.write(file.toPath(), raw.toString().getBytes("UTF-8"));
        check(damaged.agy(agy) && damaged.runtime(codex).equals("codex"), "a repaired file is picked up");

        // Size: an oversized file is unreadable (fail-closed); a write that would exceed the limit is refused
        // before anything is written, so normal growth can never produce a file that cannot be read back.
        File small = new File(file.getParentFile(), "small.json");
        AgyAcpSessions bounded = new AgyAcpSessions(small, 600);
        int registered = 0;
        IOException full = null;
        for (int i = 0; i < 20 && full == null; i++) {
            try { bounded.registerAgy(String.format("%08x-1c2d-4e5f-8a9b-0c1d2e3f4a5b", i)); registered++; }
            catch (IOException e) { full = e; }
        }
        check(full != null && full.getMessage().equals("AGY_SESSIONS_FULL") && registered > 0, "growth past the limit is refused: " + full);
        check(small.length() <= 600, "the stored file stays within the limit: " + small.length());
        AgyAcpSessions reread = new AgyAcpSessions(small, 600);
        check(reread.agyThreads().size() == registered, "every accepted registration reads back");
        Files.write(small.toPath(), new byte[700]);
        unreadable(() -> new AgyAcpSessions(small, 600).runtime(agy), "an oversized file fails closed");
        check(AgyAcpSessions.MAX_BYTES >= 16 * 1024 * 1024, "production limit leaves room for ~100k conversations");
        // forget() keeps the file small when a conversation goes away.
        AgyAcpSessions fresh = new AgyAcpSessions(new File(file.getParentFile(), "forget.json"));
        fresh.registerAgy(agy);
        fresh.forget(agy);
        check(!fresh.agy(agy) && fresh.agyThreads().isEmpty(), "forget removes the record");

        // P2: readers take no lock a writer holds while it fsyncs: routing stays live during a slow write.
        AgyAcpSessions live = new AgyAcpSessions(file);
        check(live.agy(agy), "warm snapshot");
        java.lang.reflect.Field lock = AgyAcpSessions.class.getDeclaredField("writing");
        lock.setAccessible(true);
        Object writing = lock.get(live);
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> { synchronized (writing) { held.countDown(); try { release.await(); } catch (InterruptedException ignored) { } } });
        writer.start();
        held.await();
        java.util.concurrent.CompletableFuture<String> read = java.util.concurrent.CompletableFuture.supplyAsync(() -> { try { return live.runtime(agy) + "/" + live.acpSession(agy); } catch (Exception e) { throw new RuntimeException(e); } });
        check(read.get(2, java.util.concurrent.TimeUnit.SECONDS).equals("agy_acp/acp-123"), "routing reads do not wait for a writer");
        release.countDown();
        writer.join();
        removal();
        removalFence();
        System.out.println("AgyAcpSessionsTest: " + checks + " checks passed");
    }

    /** Archive/delete marks: archived conversations leave the list, deleted ones leave the file. */
    static void removal() throws Exception {
        File file = new File(Files.createTempDirectory("agy-removal").toFile(), "sessions.json");
        AgyAcpSessions sessions = new AgyAcpSessions(file);
        String kept = "4b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", archived = "5b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b",
                deleted = "6b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", codex = "7b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        for (String t : new String[]{kept, archived, deleted}) sessions.registerAgy(t);
        sessions.bindAcpSession(deleted, "acp-deleted");
        long sizeBefore = file.length();
        check(sessions.removal(kept).isEmpty() && sessions.removal(codex).isEmpty(), "nothing removed yet");
        sessions.markRemoved(archived, "archive");
        sessions.markRemoved(deleted, "delete");
        check(sessions.removal(archived).equals("archive") && sessions.removal(deleted).equals("delete"), "marks recorded");
        check(sessions.agy(archived) && sessions.agy(deleted), "a removed conversation still belongs to agy (never handed to Codex)");
        check(sessions.agyThreads().equals(java.util.List.of(kept)), "only live conversations are restored into the list: " + sessions.agyThreads());
        sessions.markRemoved(deleted, "archive");
        check(sessions.removal(deleted).equals("delete"), "a deletion is final");
        try { sessions.markRemoved(codex, "delete"); throw new AssertionError("codex marked"); } catch (IOException e) { check(e.getMessage().equals("THREAD_NOT_AGY"), "only agy conversations are marked"); }
        try { sessions.markRemoved(kept, "purge"); throw new AssertionError("bad target"); } catch (IOException e) { check(e.getMessage().equals("INVALID_REMOVAL"), "only archive|delete"); }
        AgyAcpSessions reread = new AgyAcpSessions(file);
        check(reread.removal(archived).equals("archive") && reread.removal(deleted).equals("delete"), "marks survive a broker restart");
        // Unarchive (sessions/unarchive): the archive mark is cleared and the conversation is listed again; a deletion stays final.
        reread.restoreArchived(archived);
        check(reread.removal(archived).isEmpty() && !reread.removed(archived) && reread.agyThreads().contains(archived)
                && new AgyAcpSessions(file).removal(archived).isEmpty(), "an archived conversation comes back, durably");
        reread.restoreArchived(kept);
        check(reread.removal(kept).isEmpty(), "unarchiving a live conversation changes nothing");
        try { reread.restoreArchived(deleted); throw new AssertionError("deleted restored"); } catch (IOException e) { check(e.getMessage().equals("THREAD_DELETED"), "a deleted conversation cannot be unarchived"); }
        try { reread.restoreArchived(codex); throw new AssertionError("codex restored"); } catch (IOException e) { check(e.getMessage().equals("THREAD_NOT_AGY"), "only agy conversations are restored here"); }
        reread.markRemoved(archived, "archive");
        reread.forget(deleted);
        check(!reread.agy(deleted) && reread.acpSession(deleted).isEmpty(), "a deleted conversation's record is gone");
        check(file.length() < sizeBefore + 40, "forgetting shrinks the file (it does not only grow): " + sizeBefore + " -> " + file.length());
        // A damaged mark fails closed like any damaged record.
        File bad = new File(file.getParentFile(), "bad.json");
        Files.write(bad.toPath(), ("{\"version\":1,\"threads\":{\"" + kept + "\":{\"runtime\":\"agy_acp\",\"removed\":\"maybe\"}}}").getBytes("UTF-8"));
        try { new AgyAcpSessions(bad).agy(kept); throw new AssertionError("bad mark read"); }
        catch (IOException e) { check(e.getMessage().equals("AGY_SESSIONS_UNREADABLE"), "an invalid removal mark makes the file unreadable"); }
    }

    /** The removal fence: pending removal, a removal mark, or lost ownership all stop late opens. */
    static void removalFence() throws Exception {
        File file = new File(Files.createTempDirectory("agy-fence").toFile(), "sessions.json");
        AgyAcpSessions sessions = new AgyAcpSessions(file);
        String live = "2b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", pending = "3b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", gone = "4b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        java.util.Set<String> removing = java.util.concurrent.ConcurrentHashMap.newKeySet();
        sessions.removalFence(removing::contains);
        for (String t : new String[]{live, pending, gone}) sessions.registerAgy(t);
        check(!sessions.removed(live), "a live conversation is not fenced");
        removing.add(pending);
        check(sessions.removed(pending), "fenced from the moment its removal is pending, before any mark");
        try { sessions.bindAcpSession(pending, "late"); throw new AssertionError("rebound while pending"); }
        catch (IOException e) { check(e.getMessage().equals("THREAD_REMOVED"), "no rebind while the removal is pending"); }
        removing.clear();
        sessions.markRemoved(pending, "archive");
        check(sessions.removed(pending), "fenced once marked archived");
        try { sessions.bindAcpSession(pending, "late"); throw new AssertionError("rebound after archive"); }
        catch (IOException e) { check(e.getMessage().equals("THREAD_REMOVED") && sessions.acpSession(pending).isEmpty(), "an archived binding is never revived"); }
        sessions.markRemoved(gone, "delete");
        sessions.forget(gone);
        check(sessions.removed(gone), "a forgotten (deleted) conversation stays fenced");
        try { sessions.bindAcpSession(gone, "late"); throw new AssertionError("revived"); }
        catch (IOException e) { check(e.getMessage().equals("THREAD_NOT_AGY") && !sessions.agy(gone), "a deleted binding is never revived"); }
        check(sessions.removed("1b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b") && sessions.removed("bad"), "a conversation agy does not own is fenced");
        sessions.bindAcpSession(live, "acp-live");
        check(sessions.acpSession(live).equals("acp-live"), "live conversations still bind");
        Files.write(file.toPath(), "{broken".getBytes("UTF-8"));
        AgyAcpSessions damaged = new AgyAcpSessions(file);
        check(damaged.removed(live), "unreadable ownership fails closed");
    }
}
