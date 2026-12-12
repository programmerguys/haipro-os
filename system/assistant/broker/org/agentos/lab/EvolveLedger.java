// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The evolve ledger's history (spec §4.5): a Git-like chain of commits over {@link EvolveObjects}.
 *
 * <pre>
 * &lt;root&gt;/HEAD            current commit id
 * &lt;root&gt;/objects/…       blobs and commits, content-addressed
 * &lt;root&gt;/refs/clean      the genesis commit: every table built in, no overlay, every shell golden
 * &lt;root&gt;/refs/good       the newest commit whose every lane committed
 * &lt;root&gt;/journal.ndjson  append-only log of every attempt (a torn last line is skipped)
 * </pre>
 *
 * <p>A commit ({@code haipro.evolve-commit/1}) carries the complete {@code state} tree, so checking out any commit
 * needs no replay. History is never rewritten: undo, checkout and clean append a commit whose state is an older one.
 * {@code kind} says how it came about ({@code genesis|commit|undo|checkout|clean|auto}); an {@code undo} names the
 * commit it restored in {@code target}, which is how a second undo continues backwards instead of redoing.
 * {@code actor} is provenance only and never gates anything.
 *
 * <p>Damage is survivable: if HEAD, its commit, {@code refs/clean} or a blob HEAD's state names is missing or corrupt,
 * the ledger opens read-only ({@link #readOnlyReason}) instead of throwing, so the broker starts and the rescue path
 * ({@code evolve/clean}, which needs no history) still works. An empty directory is a fresh ledger.
 */
final class EvolveLedger {
    static final String SCHEMA = "haipro.evolve-commit/1";
    static final String READONLY = "EVOLVE_LEDGER_READONLY";
    static final String NOT_FOUND = "EVOLVE_COMMIT_NOT_FOUND";
    static final int MAX_WALK = 100_000;

    final File root;
    final EvolveObjects objects;
    final LongSupplier clock;
    /** Serializes every mutation (commit, undo, checkout, clean, reconcile) across the agent, the tile and adb. */
    final ReentrantLock lock = new ReentrantLock(true);
    private volatile String readOnly;
    private volatile String head;

    EvolveLedger(File root, LongSupplier clock) {
        this.root = root;
        this.objects = new EvolveObjects(new File(root, "objects"));
        this.clock = clock;
    }

    File headFile() { return new File(root, "HEAD"); }
    File refFile(String name) { return new File(new File(root, "refs"), name); }
    File journalFile() { return new File(root, "journal.ndjson"); }

    /** A durable single-writer continuation, independent of the best-effort diagnostic journal. */
    private File intentFile() { return new File(root, "pending.json"); }

    boolean pending() { return intentFile().exists(); }

    void checkpoint(JSONObject intent) throws Exception {
        if (!lock.isHeldByCurrentThread()) throw new IllegalStateException("EVOLVE_LOCK_NOT_HELD");
        JSONObject record = new JSONObject().put("schema", "haipro.evolve-pending/1")
                .put("payload", intent).put("sha256", EvolveObjects.sha256(EvolveObjects.canonical(intent)));
        EvolveObjects.writeAtomic(intentFile(), record.toString().getBytes(StandardCharsets.UTF_8));
        syncRoot();
    }

    JSONObject intent() throws Exception {
        if (!pending()) return null;
        JSONObject record = new JSONObject(new String(Files.readAllBytes(intentFile().toPath()), StandardCharsets.UTF_8));
        JSONObject tx = record.getJSONObject("payload");
        if (!"haipro.evolve-pending/1".equals(record.optString("schema"))
                || !EvolveObjects.sha256(EvolveObjects.canonical(tx)).equals(record.optString("sha256")))
            throw new IOException("EVOLVE_PENDING_CORRUPT");
        return tx;
    }

    void clearIntent() throws IOException {
        if (!lock.isHeldByCurrentThread()) throw new IllegalStateException("EVOLVE_LOCK_NOT_HELD");
        if (!pending()) return;
        syncRoot(); // persist the new HEAD before discarding its recovery record
        if (Files.deleteIfExists(intentFile().toPath())) syncRoot();
    }

    private void syncRoot() throws IOException {
        // Android's file stream APIs can reject directory descriptors. Keep the SDK-free host build.
        try {
            Class<?> os = Class.forName("android.system.Os"), flags = Class.forName("android.system.OsConstants");
            int mode = flags.getField("O_RDONLY").getInt(null) | flags.getField("O_DIRECTORY").getInt(null);
            Object fd = os.getMethod("open", String.class, int.class, int.class).invoke(null, root.getPath(), mode, 0);
            try { os.getMethod("fsync", java.io.FileDescriptor.class).invoke(null, fd); }
            finally { os.getMethod("close", java.io.FileDescriptor.class).invoke(null, fd); }
        } catch (ClassNotFoundException host) {
            try (FileChannel channel = FileChannel.open(root.toPath(), StandardOpenOption.READ)) { channel.force(true); }
        } catch (ReflectiveOperationException error) {
            throw new IOException("EVOLVE_STORE_UNWRITABLE:directory fsync", error);
        }
    }

    boolean readOnly() { return readOnly != null; }
    String readOnlyReason() { return readOnly; }

    /**
     * Opens the ledger. A fresh (absent or empty) directory gets a genesis commit with {@code genesisState} (asked
     * for only then). Any damage leaves the ledger read-only with the reason; this never throws for damage.
     */
    synchronized void open(StateSource genesisState) {
        readOnly = null;
        head = null;
        try {
            File headFile = headFile();
            if (!headFile.exists()) {
                if (isFresh()) { genesis(genesisState.get()); return; }
                readOnly = "HEAD_MISSING";
                return;
            }
            String id = new String(Files.readAllBytes(headFile.toPath()), StandardCharsets.UTF_8).trim();
            if (!EvolveObjects.isId(id)) { readOnly = "HEAD_INVALID"; return; }
            JSONObject commit;
            try { commit = commit(id); }
            catch (IOException damaged) { readOnly = "HEAD_COMMIT:" + EvolveLane.codeOf(damaged, "UNREADABLE"); return; }
            String clean = refOrNull("clean");
            if (clean == null) { readOnly = "CLEAN_MISSING"; return; }
            try { commit(clean); }
            catch (IOException damaged) { readOnly = "CLEAN_COMMIT:" + EvolveLane.codeOf(damaged, "UNREADABLE"); return; }
            String missing = missingBlob(commit.getJSONObject("state"));
            if (missing != null) { readOnly = "BLOB_MISSING:" + missing; return; }
            head = id;
        } catch (Exception unexpected) {
            readOnly = "OPEN_FAILED:" + EvolveLane.codeOf(unexpected, unexpected.getClass().getSimpleName());
        }
    }

    interface StateSource { JSONObject get() throws Exception; }

    private boolean isFresh() {
        if (!root.exists()) return true;
        String[] names = root.list();
        if (names == null) return false;
        for (String name : names) {
            if (name.equals("objects")) {
                String[] inside = new File(root, "objects").list();
                if (inside != null && inside.length > 0) return false;
            } else if (name.equals("refs") || name.equals("journal.ndjson")) {
                return false;
            }
        }
        return true;
    }

    private void genesis(JSONObject state) throws Exception {
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) throw new IOException("EVOLVE_STORE_UNWRITABLE:" + root);
        JSONObject commit = new JSONObject().put("schema", SCHEMA).put("parent", JSONObject.NULL).put("seq", 0)
                .put("atMs", clock.getAsLong()).put("actor", "system").put("kind", "genesis")
                .put("message", "clean: every table built in, no overlay, every shell golden")
                .put("changes", new JSONArray()).put("state", normalize(state)).put("outcome", "committed");
        String id = objects.putJson(commit);
        EvolveObjects.writeAtomic(refFile("clean"), (id + "\n").getBytes(StandardCharsets.UTF_8));
        EvolveObjects.writeAtomic(refFile("good"), (id + "\n").getBytes(StandardCharsets.UTF_8));
        EvolveObjects.writeAtomic(headFile(), (id + "\n").getBytes(StandardCharsets.UTF_8));
        head = id;
        journal(new JSONObject().put("op", "genesis").put("commit", id));
    }

    /** A state with all four lanes present (missing lanes get their empty state). */
    static JSONObject normalize(JSONObject state) throws Exception {
        JSONObject out = new JSONObject();
        for (String lane : EvolveLane.ORDER) {
            JSONObject laneState = state == null ? null : state.optJSONObject(lane);
            out.put(lane, laneState == null ? EvolveLane.emptyState(lane) : new JSONObject(laneState.toString()));
        }
        return out;
    }

    static String stateDigest(JSONObject state) throws Exception {
        JSONObject units = new JSONObject();
        for (String lane : EvolveLane.ORDER) {
            JSONObject u = new JSONObject();
            JSONObject laneUnits = EvolveLane.units(lane, state.optJSONObject(lane));
            for (Iterator<String> it = laneUnits.keys(); it.hasNext(); ) {
                String unit = it.next();
                String value = EvolveLane.value(laneUnits, unit);
                if (value != null) u.put(unit, value); // null and absent are the same: built in
            }
            units.put(lane, u);
        }
        return EvolveObjects.sha256(EvolveObjects.canonical(units));
    }

    static boolean sameState(JSONObject a, JSONObject b) throws Exception { return stateDigest(a).equals(stateDigest(b)); }

    /** The first blob id {@code state} names that is not in the store, or null. */
    String missingBlob(JSONObject state) {
        for (String lane : EvolveLane.ORDER) {
            JSONObject units = EvolveLane.units(lane, state.optJSONObject(lane));
            for (Iterator<String> it = units.keys(); it.hasNext(); ) {
                String value = EvolveLane.value(units, it.next());
                // Shell values are APK hashes that may live only in the guard's golden/prev copies.
                if (value != null && EvolveObjects.isId(value) && !EvolveLane.SHELL.equals(lane) && !objects.has(value)) return value;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ reading

    String head() { return head; }

    JSONObject headCommit() throws IOException {
        if (head == null) throw new IllegalStateException(READONLY + ":" + readOnly);
        return commit(head);
    }

    /** A verified commit with its {@code id} added. */
    JSONObject commit(String id) throws IOException {
        JSONObject commit = objects.getJson(id);
        if (!SCHEMA.equals(commit.optString("schema")) || commit.optJSONObject("state") == null) throw new EvolveObjects.StoreException(EvolveObjects.CORRUPT, id);
        try { return commit.put("id", id); }
        catch (Exception impossible) { throw new IOException(impossible); }
    }

    String refOrNull(String name) {
        try {
            String id = new String(Files.readAllBytes(refFile(name).toPath()), StandardCharsets.UTF_8).trim();
            return EvolveObjects.isId(id) ? id : null;
        } catch (IOException missing) {
            return null;
        }
    }

    static String parentOf(JSONObject commit) {
        Object parent = commit.opt("parent");
        return parent instanceof String s && EvolveObjects.isId(s) ? s : null;
    }

    /**
     * A commit by: full id, a unique prefix of 7+ hex digits, {@code HEAD}, {@code HEAD~n}, {@code clean}, {@code good},
     * or a sequence number ({@code 17} or {@code seq:17}, newest match on the HEAD chain).
     */
    String resolve(String spec) throws Exception {
        if (spec == null || spec.isEmpty()) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:commit");
        if (head == null) throw new IllegalStateException(READONLY + ":" + readOnly);
        if (EvolveObjects.isId(spec)) { commit(spec); return spec; }
        if (spec.equals("HEAD")) return head;
        if (spec.equals("clean") || spec.equals("good")) {
            String id = refOrNull(spec);
            if (id == null) throw new IllegalStateException(NOT_FOUND + ":" + spec);
            return id;
        }
        if (spec.startsWith("HEAD~")) {
            int n = parseCount(spec.substring(5));
            String id = head;
            for (int i = 0; i < n; i++) {
                id = parentOf(commit(id));
                if (id == null) throw new IllegalArgumentException(NOT_FOUND + ":" + spec);
            }
            return id;
        }
        String seqText = spec.startsWith("seq:") ? spec.substring(4) : spec;
        if (spec.startsWith("seq:") && !seqText.matches("[0-9]{1,9}")) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:" + spec);
        // Up to 6 digits is a sequence number; 7 or more digits could be an id prefix and is tried as one.
        if (spec.startsWith("seq:") || seqText.matches("[0-9]{1,6}")) {
            long seq = Long.parseLong(seqText);
            String id = head;
            for (int i = 0; id != null && i < MAX_WALK; i++) {
                JSONObject c = commit(id);
                if (c.optLong("seq", -1) == seq) return id;
                if (c.optLong("seq", -1) < seq) break;
                id = parentOf(c);
            }
            throw new IllegalArgumentException(NOT_FOUND + ":" + spec);
        }
        if (spec.matches("[0-9a-f]{7,63}")) {
            String match = null;
            File dir = new File(objects.root, spec.substring(0, 2));
            String[] names = dir.list();
            if (names != null) {
                for (String name : names) {
                    if (!(spec.substring(0, 2) + name).startsWith(spec) || name.startsWith(".")) continue;
                    String id = spec.substring(0, 2) + name;
                    try { commit(id); } catch (IOException notACommit) { continue; }
                    if (match != null) throw new IllegalArgumentException("EVOLVE_COMMIT_AMBIGUOUS:" + spec);
                    match = id;
                }
            }
            if (match != null) return match;
        }
        throw new IllegalArgumentException(NOT_FOUND + ":" + spec);
    }

    private static int parseCount(String text) {
        if (!text.matches("[0-9]{1,5}")) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:" + text);
        return Integer.parseInt(text);
    }

    /** Newest first; stops at {@code limit} or at a damaged parent (reported as the last row's {@code truncated}). */
    List<JSONObject> log(int limit) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String id = head;
        while (id != null && out.size() < limit) {
            JSONObject commit;
            try { commit = commit(id); }
            catch (IOException damaged) {
                out.add(new JSONObject().put("id", id).put("truncated", EvolveLane.codeOf(damaged, "UNREADABLE")));
                break;
            }
            out.add(commit);
            id = parentOf(commit);
        }
        return out;
    }

    /** Follows undo commits to the commit each one restored. */
    JSONObject followUndo(JSONObject commit) throws Exception {
        for (int i = 0; i < 10_000 && "undo".equals(commit.optString("kind")); i++) {
            Object target = commit.opt("target");
            if (!(target instanceof String t) || !EvolveObjects.isId(t)) break;
            commit = commit(t);
        }
        return commit;
    }

    /**
     * The commit whose state {@code evolve/undo n} restores: walk back over {@code n} changes. A change is a commit
     * whose state differs from its parent's; an undo stands for the commit it restored (so undo, undo walks back two
     * changes instead of redoing), and an {@code auto-revert} record is not a change anyone wants undone (the lane
     * already undid it). If the result equals the current state (the last change was already auto-reverted), one more
     * change is undone.
     */
    String undoTarget(int n) throws Exception {
        if (n < 1 || n > 1000) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:n");
        JSONObject current = headCommit();
        JSONObject c = followUndo(current);
        String digestNow = stateDigest(current.getJSONObject("state"));
        int steps = n;
        for (int i = 0; i < steps; i++) {
            JSONObject change = latestChange(c);
            String parent = change == null ? null : parentOf(change);
            if (parent == null) {
                if (i == 0) throw new IllegalStateException("EVOLVE_NOTHING_TO_UNDO");
                break;
            }
            c = followUndo(commit(parent));
            if (i == steps - 1 && steps < n + 1 && stateDigest(c.getJSONObject("state")).equals(digestNow)) steps++;
        }
        return c.getString("id");
    }

    /** The newest commit at or before {@code c} whose state differs from its parent's (auto-reverts skipped), or null. */
    private JSONObject latestChange(JSONObject c) throws Exception {
        for (int i = 0; c != null && i < MAX_WALK; i++) {
            String parent = parentOf(c);
            if (parent == null) return null;
            JSONObject p = commit(parent);
            boolean autoRevert = "auto-revert".equals(c.optString("actor"));
            if (!autoRevert && !sameState(c.getJSONObject("state"), p.getJSONObject("state"))) return c;
            c = followUndo(p);
        }
        return null;
    }

    // ------------------------------------------------------------------ writing

    /**
     * Appends a commit on top of HEAD and moves HEAD to it. {@code fields} supplies kind, actor, message, state,
     * outcome and optional target, attempted, health; parent, seq, atMs and changes are filled in here.
     */
    JSONObject append(JSONObject fields) throws Exception {
        if (!lock.isHeldByCurrentThread()) throw new IllegalStateException("EVOLVE_LOCK_NOT_HELD");
        if (head == null) throw new IllegalStateException(READONLY + ":" + readOnly);
        JSONObject parent = headCommit();
        JSONObject state = normalize(fields.getJSONObject("state"));
        JSONObject commit = new JSONObject(fields.toString())
                .put("schema", SCHEMA).put("parent", head).put("seq", parent.optLong("seq") + 1)
                .put("atMs", clock.getAsLong()).put("state", state)
                .put("changes", changes(parent.getJSONObject("state"), state));
        commit.remove("id");
        String id = objects.putJson(commit);
        EvolveObjects.writeAtomic(headFile(), (id + "\n").getBytes(StandardCharsets.UTF_8));
        head = id;
        if ("committed".equals(commit.optString("outcome"))) {
            EvolveObjects.writeAtomic(refFile("good"), (id + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return commit.put("id", id);
    }

    /** {@code [{lane, unit, before, after}]} for every unit whose value differs. */
    static JSONArray changes(JSONObject from, JSONObject to) throws Exception {
        JSONArray out = new JSONArray();
        for (String lane : EvolveLane.ORDER) {
            JSONObject a = from.optJSONObject(lane), b = to.optJSONObject(lane);
            JSONObject ua = EvolveLane.units(lane, a), ub = EvolveLane.units(lane, b);
            for (String unit : EvolveLane.differing(lane, a, b)) {
                String before = EvolveLane.value(ua, unit), after = EvolveLane.value(ub, unit);
                out.put(new JSONObject().put("lane", lane).put("unit", unit)
                        .put("before", before == null ? JSONObject.NULL : before).put("after", after == null ? JSONObject.NULL : after));
            }
        }
        return out;
    }

    /** Appends one line to the journal. Best effort: a journal failure never fails the operation it records. */
    void journal(JSONObject entry) {
        try {
            JSONObject line = new JSONObject(entry.toString());
            if (!line.has("atMs")) line.put("atMs", clock.getAsLong());
            File file = journalFile();
            File dir = file.getParentFile();
            if (!dir.isDirectory()) dir.mkdirs();
            if (file.length() > 4L << 20) rotateJournal(file);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write((line.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
        } catch (Exception unwritable) {
            System.err.println("HaiPro evolve journal: " + unwritable);
        }
    }

    private static void rotateJournal(File file) throws IOException {
        File old = new File(file.getParentFile(), file.getName() + ".1");
        Files.move(file.toPath(), old.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** The journal's newest {@code limit} entries (a torn or garbled line is skipped). */
    List<JSONObject> journalTail(int limit) {
        List<JSONObject> out = new ArrayList<>();
        try {
            List<String> lines = Files.readAllLines(journalFile().toPath(), StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0 && out.size() < limit; i--) {
                try { out.add(new JSONObject(lines.get(i))); } catch (Exception torn) { /* skip */ }
            }
        } catch (IOException none) { /* empty journal */ }
        return out;
    }
}
