// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Only local decisions belong in this file. No remote effects are performed inside a transaction.
 * A commit publishes its new root and idempotency receipt by one rename. A stale client cannot
 * replace a root, even if a previous undo brought back the very same set of definitions.
 */
final class LiveCapabilityStore {
    static final String SCHEMA = "haipro.live-root/1";
    static final String RECEIPT = "haipro.live-receipt/1";
    static final int MAX_RECEIPTS = 256;
    private static final int MAX_STATE = 2 * 1024 * 1024;
    final File directory;
    final Blobs blobs;
    private final File head, previous, clean;
    private JSONObject state;
    private BasicFileAttributes headStamp;
    /** Reachable at the last successful sweep, plus objects allocated since. Null forces a cold scan. */
    private Set<String> retained;

    LiveCapabilityStore(File directory) {
        this.directory = directory;
        head = new File(directory, "current.json");
        previous = new File(directory, "previous.json");
        clean = new File(directory, "clean.pending");
        blobs = new Blobs();
    }

    interface Change {
        /** Mutate a private copy. Return only small non-sensitive receipt fields. */
        JSONObject apply(JSONObject next) throws Exception;
    }

    static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;
        Refusal(String code) { super(code); }
    }

    static void require(boolean condition, String code) throws Refusal {
        if (!condition) throw new Refusal(code);
    }

    static String key(JSONObject input, String field) throws Refusal {
        Object v = input.opt(field);
        require(v instanceof String && ((String) v).matches("[a-zA-Z0-9][a-zA-Z0-9:_.-]{0,127}"), "INVALID_" + field);
        return (String) v;
    }

    /** Copy JSON containers without repeatedly round-tripping the whole receipt and history graph
     * through JSONTokener. Primitive wire values are immutable. Keep the same canonical depth bound. */
    static JSONObject copy(JSONObject obj) throws Exception { return (JSONObject) cloneValue(obj, 0); }

    private static Object cloneValue(Object value, int depth) throws Exception {
        require(depth <= 64, "INVALID_ARGUMENT");
        if (value instanceof JSONObject obj) {
            JSONObject result = new JSONObject();
            for (var it = obj.keys(); it.hasNext();) {
                String key = it.next();
                result.put(key, cloneValue(obj.get(key), depth + 1));
            }
            return result;
        }
        if (value instanceof JSONArray list) {
            JSONArray result = new JSONArray();
            for (int i = 0; i < list.length(); i++) result.put(cloneValue(list.get(i), depth + 1));
            return result;
        }
        return value;
    }

    private static JSONObject initial() throws Exception {
        return new JSONObject().put("schema", SCHEMA).put("rootRev", "r0").put("seq", 0)
                .put("active", new JSONObject()).put("bindings", new JSONObject())
                .put("receipts", new JSONArray()).put("history", new JSONArray());
    }

    /** Never follow a symlink placed in the owner directory or under objects/. The parent is
     * the broker's own livecap directory. The outer system paths (e.g. /var on Mac) may be aliases. */
    private void safeDirectory() throws Exception {
        File parent = directory.getAbsoluteFile().getParentFile();
        require(parent != null && !Files.isSymbolicLink(parent.toPath()) && !Files.isSymbolicLink(directory.toPath()),
                "STORE_UNAVAILABLE");
        if (exists(directory)) require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS), "STORE_UNAVAILABLE");
    }

    private static boolean exists(File file) { return Files.exists(file.toPath(), NOFOLLOW_LINKS); }

    private static void folder(File dir) throws IOException {
        if (!exists(dir)) Files.createDirectories(dir.toPath());
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) throw new IOException("STORE_UNAVAILABLE");
    }

    private static void sync(File dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static void writeAtomic(File target, byte[] bytes) throws IOException {
        File dir = target.getParentFile();
        Path path = target.toPath(), tmp = path.resolveSibling("." + target.getName() + ".tmp-" + UUID.randomUUID());
        if (Files.isSymbolicLink(path)) throw new IOException("STORE_UNAVAILABLE");
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer data = ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            }
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sync(dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] bytes(File file, int limit) throws IOException {
        Path path = file.toPath();
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("unavailable");
        try (FileChannel input = FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS)) {
            long length = input.size();
            if (length < 1 || length > limit) throw new IOException("length");
            ByteBuffer data = ByteBuffer.allocate((int) length);
            while (data.hasRemaining()) if (input.read(data) < 0) throw new IOException("short read");
            return data.array();
        }
    }

    /** Use the ledger's canonical format but a separate namespace and guarded I/O. */
    final class Blobs {
        private final File root = new File(directory, "objects");
        private final EvolveObjects names = new EvolveObjects(root);

        File path(String id) { return names.path(id); }

        private byte[] readVerified(String id) throws IOException {
            File file = path(id);
            if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) || !Files.isDirectory(file.getParentFile().toPath(), NOFOLLOW_LINKS)) {
                throw new IOException("REVISION_DAMAGED");
            }
            byte[] content = bytes(file, MAX_STATE);
            if (!id.equals(EvolveObjects.sha256(content))) throw new IOException("REVISION_DAMAGED");
            return content;
        }

        JSONObject getJson(String id) throws Exception {
            safeDirectory();
            return new JSONObject(new String(readVerified(id), StandardCharsets.UTF_8));
        }

        String putJson(JSONObject value) throws Exception {
            safeDirectory();
            byte[] encoded = EvolveObjects.canonical(value).getBytes(StandardCharsets.UTF_8);
            require(encoded.length <= MAX_STATE, "STORE_FULL");
            String id = EvolveObjects.sha256(encoded);
            File destination = path(id);
            folder(directory);
            folder(root);
            folder(destination.getParentFile());
            if (exists(destination)) {
                try { readVerified(id); }
                catch (IOException bad) { throw new Refusal("REVISION_DAMAGED"); }
            } else {
                writeAtomic(destination, encoded);
                sync(root);
                if (retained != null) retained.add(id);
            }
            return id;
        }
    }

    private static void checkBindings(JSONObject all) throws Exception {
        require(all.length() <= 16, "GROUP_CAPACITY");
        for (var it = all.keys(); it.hasNext();) {
            JSONObject row = all.optJSONObject(it.next());
            require(row != null, "INVALID_BINDING");
            Object evidence = row.opt("evidence");
            if (evidence != null) {
                require(evidence instanceof JSONArray, "INVALID_BINDING");
                require(evidence.toString().getBytes(StandardCharsets.UTF_8).length <= 8192, "EVIDENCE_TOO_LARGE");
            }
            require(row.toString().getBytes(StandardCharsets.UTF_8).length <= 16 * 1024, "GROUP_TOO_LARGE");
        }
    }

    /** Verify both the embedded definition and its independently addressed history blob. Historical
     * damage is checked when that revision is selected, so a bad old undo does not disable good work. */
    private void checkActive(JSONObject active) throws Exception {
        for (var names = active.keys(); names.hasNext();) {
            String cap = names.next();
            JSONObject item = copy(active.getJSONObject(cap));
            String rev = item.getString("revId");
            item.remove("revId");
            require(EvolveObjects.isId(rev) && rev.equals(EvolveObjects.sha256(EvolveObjects.canonical(item))), "STORE_DAMAGED");
            JSONObject def = item.getJSONObject("definition");
            require(cap.equals(def.opt("capId")) && item.opt("enabled") instanceof Boolean, "STORE_DAMAGED");
            LiveCapabilityDefinitions.validate(def);
            blobs.readVerified(rev);
        }
        LiveCapabilityDefinitions.checkGraph(active);
    }

    private JSONObject verified(File file) throws Exception {
        try {
            JSONObject disk = new JSONObject(new String(bytes(file, MAX_STATE), StandardCharsets.UTF_8));
            require(SCHEMA.equals(disk.opt("schema")), disk.has("schema") ? "BASE_INCOMPATIBLE" : "STORE_DAMAGED");
            Object digest = disk.remove("checksum");
            require(EvolveObjects.sha256(EvolveObjects.canonical(disk)).equals(digest), "STORE_DAMAGED");
            disk.put("checksum", digest);
            require(disk.optLong("seq", -1) >= 0
                    && disk.opt("rootRev") instanceof String && !disk.has("readOnly") && !disk.has("recoveryReason")
                    && disk.getJSONArray("receipts").length() <= MAX_RECEIPTS
                    && disk.getJSONArray("history").length() <= LiveCapabilityHistory.MAX_HISTORY, "STORE_DAMAGED");
            checkBindings(disk.getJSONObject("bindings"));
            checkActive(disk.getJSONObject("active"));
            return disk;
        } catch (Refusal invalid) {
            throw new Refusal("BASE_INCOMPATIBLE".equals(invalid.getMessage()) ? invalid.getMessage() : "STORE_DAMAGED");
        } catch (Exception invalid) {
            // Android's JSONException is checked, unlike the host org.json exception.
            throw new Refusal("STORE_DAMAGED");
        }
    }

    /** Recovery is read-only. Discard old mutable runs and any queued notifications from the recovered view. */
    private JSONObject read() throws Exception {
        safeDirectory();
        if (exists(clean)) {
            state = null;
            return initial().put("readOnly", true).put("recoveryReason", "CLEAN_PENDING");
        }
        BasicFileAttributes stamp = exists(head) ? Files.readAttributes(head.toPath(), BasicFileAttributes.class, NOFOLLOW_LINKS) : null;
        if (state != null && !state.optBoolean("readOnly") && stamp != null && stamp.isRegularFile() && headStamp != null
                && stamp.size() == headStamp.size() && stamp.lastModifiedTime().equals(headStamp.lastModifiedTime())
                && java.util.Objects.equals(stamp.fileKey(), headStamp.fileKey())) return state;
        state = null;
        retained = null;
        headStamp = stamp;
        if (stamp == null && !exists(previous)) return state = initial();
        try {
            return state = verified(head);
        } catch (Refusal damaged) {
            JSONObject prior;
            try { prior = verified(previous); }
            catch (Refusal unrecoverable) { throw damaged; }
            prior.remove("checksum");
            return state = prior.put("readOnly", true).put("recoveryReason", damaged.getMessage()).put("bindings", new JSONObject());
        }
    }

    private JSONObject writable() throws Exception {
        JSONObject current = read();
        require(!current.optBoolean("readOnly"), "STORE_READ_ONLY");
        return current;
    }

    synchronized JSONObject snapshot() throws Exception { return copy(read()); }

    synchronized JSONObject find(String field, String id) throws Exception {
        require(field.equals("requestId") || field.equals("operationId"), "INVALID_ARGUMENT");
        JSONArray all = read().getJSONArray("receipts");
        for (int i = all.length() - 1; i >= 0; i--) {
            JSONObject item = all.getJSONObject(i);
            if (item.getString(field).equals(id)) return copy(item);
        }
        return null;
    }

    synchronized JSONObject replay(String method, JSONObject args) throws Exception {
        JSONObject old = find("requestId", key(args, "requestId"));
        if (old == null) return null;
        require(digest(method, args).equals(old.getString("intentHash")), "IDEMPOTENCY_CONFLICT");
        return old;
    }

    static String digest(String method, JSONObject args) {
        return EvolveObjects.sha256(method + "\n" + EvolveObjects.canonical(args));
    }

    synchronized JSONObject commit(String method, JSONObject args, Change change) throws Exception {
        JSONObject before = writable();
        JSONObject old = replay(method, args);
        if (old != null) return old;
        require(before.getString("rootRev").equals(args.opt("expectedRootRev")), "REV_CONFLICT");
        JSONObject draft = copy(before);
        try {
            JSONObject detail = change.apply(draft);
            JSONObject receipt = advance(method, args, before, draft, detail);
            publish(draft, before);
            return copy(receipt);
        } catch (Exception failed) {
            // A rejected dependency check may already have materialized an unused immutable blob.
            if (state == before) collectUnused(before, null);
            throw failed;
        }
    }

    /** Older roots recorded clean only in receipts. Each commit appends exactly one receipt
     * and advances seq once. Persist the recovered boundary before the next receipt eviction. */
    static long lastRescueSeq(JSONObject root) throws Exception {
        if (root.has("lastRescueSeq")) return root.getLong("lastRescueSeq");
        JSONArray receipts = root.getJSONArray("receipts");
        for (int i = receipts.length() - 1; i >= 0; i--) {
            if ("rescue".equals(receipts.getJSONObject(i).opt("method")))
                return root.getLong("seq") - (receipts.length() - 1 - i);
        }
        return 0;
    }

    private static JSONObject advance(String method, JSONObject args, JSONObject before, JSONObject draft, JSONObject detail) throws Exception {
        long seq = before.getLong("seq") + 1;
        draft.put("lastRescueSeq", "rescue".equals(method) ? seq : lastRescueSeq(before));
        String root = "r" + seq + "-" + UUID.randomUUID();
        JSONObject receipt = new JSONObject().put("schema", RECEIPT).put("operationId", "op-" + UUID.randomUUID())
                .put("requestId", args.getString("requestId")).put("intentHash", digest(method, args))
                .put("method", method).put("previousRootRev", before.getString("rootRev")).put("rootRev", root)
                .put("activation", "committed").put("route", "local").put("desired", root).put("effective", root)
                .put("lastHealthy", JSONObject.NULL).put("targets", new JSONArray())
                .put("acceptance", "not_applicable").put("detail", detail);
        draft.put("seq", seq).put("rootRev", root);
        JSONArray receipts = draft.getJSONArray("receipts");
        receipts.put(receipt);
        if (receipts.length() > MAX_RECEIPTS) receipts.remove(0);
        return receipt;
    }

    /** The callback sees a private root so it can validate the definition/generation. Only its
     * bindings survive. No new root, history entry, receipt or sequence number is minted. */
    synchronized boolean updateBindings(Change change) throws Exception {
        JSONObject before = writable();
        JSONObject draft = copy(before);
        if (change.apply(draft) == null) return false;
        JSONObject bindings = draft.getJSONObject("bindings");
        JSONObject next = copy(before).put("bindings", bindings);
        publish(next, null);
        return true;
    }

    /** A durable barrier prevents a crash or later fallback to previous.json from resurrecting
     * work after clean. Only an explicit rescue may replace an untrusted current root. */
    synchronized void rescue() throws Exception {
        safeDirectory();
        boolean resume = exists(clean);
        JSONObject before;
        try {
            before = resume ? verified(head) : read();
        } catch (Refusal bad) {
            if (!"STORE_DAMAGED".equals(bad.getMessage()) && !"BASE_INCOMPATIBLE".equals(bad.getMessage())) throw bad;
            try { before = verified(previous); }
            catch (Refusal bothDamaged) { before = initial(); }
        }
        if (!resume && before == state && !before.optBoolean("readOnly") && before.getJSONObject("active").length() == 0
                && before.getJSONObject("bindings").length() == 0 && !exists(previous)) return;
        JSONObject next = copy(before);
        next.remove("readOnly");
        next.remove("recoveryReason");
        next.remove("retiredGroups");
        // Mark the boundary even for a declaration already absent at rescue. An earlier
        // removal must not become an implicit restore after cleaning the phone.
        JSONObject active = before.getJSONObject("active");
        for (var names = active.keys(); names.hasNext();) {
            String cap = names.next();
            LiveCapabilityHistory.entry(next, cap, "rescue", active.getJSONObject(cap).getString("revId"), "absent");
        }
        next.put("active", new JSONObject()).put("bindings", new JSONObject());
        JSONObject args = new JSONObject().put("requestId", "rescue-" + UUID.randomUUID()).put("expectedRootRev", before.get("rootRev"));
        advance("rescue", args, before, next, new JSONObject().put("clean", true));
        byte[] encoded = encoded(next);
        folder(directory);
        if (!resume) Files.createFile(clean.toPath());
        state = null;
        require(Files.isRegularFile(clean.toPath(), NOFOLLOW_LINKS), "STORE_UNAVAILABLE");
        sync(directory);
        for (File file : new File[]{head, previous}) {
            if (exists(file)) {
                try { verified(file); }
                catch (Refusal damaged) {
                    Files.move(file.toPath(), directory.toPath().resolve("damaged-" + UUID.randomUUID() + ".json"),
                            StandardCopyOption.ATOMIC_MOVE);
                }
            }
            writeAtomic(file, encoded);
        }
        Files.delete(clean.toPath());
        sync(directory);
        headStamp = Files.readAttributes(head.toPath(), BasicFileAttributes.class, NOFOLLOW_LINKS);
        state = next;
        collectUnused(next, next);
    }

    private static byte[] encoded(JSONObject draft) throws Exception {
        // Only private drafts arrive here. Reuse the exact canonical payload for both disk and
        // checksum, adding one outer field rather than encoding a graph of hundreds of entries twice.
        draft.remove("checksum");
        String payload = EvolveObjects.canonical(draft);
        String digest = EvolveObjects.sha256(payload);
        draft.put("checksum", digest);
        byte[] data = (payload.substring(0, payload.length() - 1) + ",\"checksum\":\"" + digest + "\"}").getBytes(StandardCharsets.UTF_8);
        require(data.length <= MAX_STATE, "STORE_FULL");
        return data;
    }

    /** Root files are immutable after rename. Pin the already-synced current inode at the
     * fallback name. Never overwrite it in place. Filesystems without links retain the copy path. */
    private void preservePrevious(JSONObject prior) throws Exception {
        if (headStamp != null && Files.isRegularFile(head.toPath(), NOFOLLOW_LINKS)) {
            Path temp = directory.toPath().resolve(".previous-link-" + UUID.randomUUID());
            try {
                Files.createLink(temp, head.toPath());
            } catch (IOException | UnsupportedOperationException blocked) {
                writeAtomic(previous, encoded(copy(prior)));
                return;
            }
            try {
                require(!Files.isSymbolicLink(previous.toPath()) && Files.isRegularFile(temp, NOFOLLOW_LINKS), "STORE_UNAVAILABLE");
                Files.move(temp, previous.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                sync(directory);
            } finally {
                Files.deleteIfExists(temp);
            }
        } else {
            writeAtomic(previous, encoded(copy(prior)));
        }
    }

    private void publish(JSONObject draft, JSONObject priorRoot) throws Exception {
        safeDirectory();
        checkBindings(draft.getJSONObject("bindings"));
        if (priorRoot != null) checkActive(draft.getJSONObject("active"));
        byte[] data = encoded(draft);
        folder(directory);
        require(!exists(clean), "STORE_READ_ONLY");
        if (priorRoot != null) preservePrevious(priorRoot);
        // A failure after rename but before directory sync has an ambiguous outcome.
        // Forget the cache first, so a retry re-reads the durable receipt.
        state = null;
        writeAtomic(head, data);
        headStamp = Files.readAttributes(head.toPath(), BasicFileAttributes.class, NOFOLLOW_LINKS);
        state = copy(draft);
        if (priorRoot != null) collectUnused(state, priorRoot);
    }

    /** Collection never changes a commit verdict. Protect both last-known-good and current history,
     * including a retained transition's previous revision after its creation record was pruned. */
    private void collectUnused(JSONObject current, JSONObject knownPrevious) {
        try {
            safeDirectory();
            if (exists(clean) || current.optBoolean("readOnly") || !Files.isDirectory(blobs.root.toPath(), NOFOLLOW_LINKS)) return;
            Set<String> live = LiveCapabilityHistory.references(current);
            if (knownPrevious != null) live.addAll(LiveCapabilityHistory.references(knownPrevious));
            else if (exists(previous)) live.addAll(LiveCapabilityHistory.references(verified(previous)));
            // A complete sweep at cold start handles blobs orphaned by a crashed process.
            // Afterwards delete only objects that lost their final reference, including failed
            // writes tracked by Blobs.putJson. No per-commit directory walk in the common case.
            if (retained != null) {
                for (String id : retained) {
                    if (live.contains(id)) continue;
                    File file = blobs.path(id);
                    if (Files.isDirectory(file.getParentFile().toPath(), NOFOLLOW_LINKS)
                            && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) Files.deleteIfExists(file.toPath());
                }
                retained = live;
                return;
            }
            try (var buckets = Files.newDirectoryStream(blobs.root.toPath())) {
                for (Path bucket : buckets) {
                    String prefix = bucket.getFileName().toString();
                    if (!prefix.matches("[0-9a-f]{2}") || !Files.isDirectory(bucket, NOFOLLOW_LINKS)) continue;
                    try (var files = Files.newDirectoryStream(bucket)) {
                        for (Path file : files) {
                            String id = prefix + file.getFileName();
                            if (EvolveObjects.isId(id) && !live.contains(id) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                                Files.deleteIfExists(file);
                            }
                        }
                    }
                }
            }
            retained = live;
        } catch (Exception skipped) {
            retained = null;
            // Damaged fallback, a busy filesystem or an unreadable directory: retain instead of guessing.
            System.err.println("livecap: skipping object collection (" + skipped.getClass().getSimpleName() + ")");
        }
    }
}
