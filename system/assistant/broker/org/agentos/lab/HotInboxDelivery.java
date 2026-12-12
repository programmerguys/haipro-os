// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Drops a signed build into TakuAgent's root-only {@code files/hot_inbox} from inside the broker process (Live-OS
 * spec §4.3): no {@code cp}/{@code chown}/{@code chcon} processes. Every file is created as {@code <name>.part},
 * given the inbox's owner and SELinux label, fsynced and only then renamed, layers first and
 * {@code manifest.json} last, so the app's {@code FileObserver} only ever sees complete, readable files.
 *
 * <p>Just before the manifest goes an {@code .atomic} marker holding the SHA-256 of that manifest. The app's
 * {@code HotInboxDebouncer} skips its 150 ms "let the adb push settle" wait when the marker matches the manifest
 * in the inbox; a stale marker (left by a crash) matches nothing an adb push brings, so it never shortens one.
 *
 * <p>After delivery it watches the app's own records until {@code waitMs}: the inbox being consumed,
 * {@code hot_inbox/last_result.json} (staging refused), {@code hot_slots/active_slot.json} (the build on TRIAL,
 * then COMMITTED) and {@code hot_slots/quarantine.list} (the watchdog rolled it back).
 *
 * <p>Root writing into a directory the app owns (and its JavaScript can reach through expo-file-system) is the
 * attack surface here, so on the phone ({@link AndroidFs}): the inbox is pinned by a directory descriptor and every
 * name is resolved through {@code /proc/self/fd/<dir>} (swapping the directory for a link changes nothing), files
 * are created {@code O_EXCL|O_NOFOLLOW} and chowned, chmodded and labelled through their own descriptor (a link
 * swapped in after creation is never followed), and every app file the broker reads is opened {@code O_NOFOLLOW}
 * and must be a regular file owned by the app's uid (so nothing the app could not read itself ever reaches it).
 * The trust model is otherwise the owner's 2026-12-10 decision: no permission ring.
 */
final class HotInboxDelivery {
    static final String INBOX = "hot_inbox";
    static final String SLOTS = "hot_slots";
    static final String MARKER = ".atomic";
    static final String MANIFEST = "manifest.json";
    static final String OVERLAY = "overlay.hbc";
    static final String APP_LAYER = "app.hbc";
    static final String AUTO_CUT = "auto_cut";
    /** Every name the app stages from the inbox (it deletes them all after a staging attempt). */
    static final String[] LAYER_NAMES = {"index.android.bundle", "vendor.hbc", OVERLAY, APP_LAYER, "vendor.hbc.hpd1", "app.hbc.hpd1"};
    static final int MAX_MANIFEST_BYTES = 64 * 1024;
    static final int MAX_STATE_BYTES = 1024 * 1024;
    static final int MAX_LAYER_BYTES = 64 * 1024 * 1024;
    private static final long POLL_MS = 4;

    /** Owner, group and SELinux label a delivered file takes from its directory. uid -1: unknown (host runs). */
    static final class Owner {
        final int uid, gid;
        final String label;

        Owner(int uid, int gid, String label) { this.uid = uid; this.gid = gid; this.label = label; }
    }

    /** A directory resolved once; names under it keep resolving to that directory even if its path is swapped. */
    interface Pinned extends AutoCloseable {
        File file(String name);
        @Override void close();
    }

    /** The file-system calls that differ between Android (android.system.Os) and the JVM (host tests). */
    interface Fs {
        /** Owner and label of an existing file or directory; refuses a symbolic link. */
        Owner owner(File path) throws Exception;
        Pinned pin(File dir) throws Exception;
        /** A new file (never over an existing entry, never through a link) with {@code data}, fsynced and adopted. */
        void create(File file, byte[] data, Owner owner, int mode) throws Exception;
        void mkdir(File dir, Owner owner, int mode) throws Exception;
        void rename(File from, File to) throws Exception;
        /** A regular file, not through a link, owned by {@code owner.uid} (when known), at most {@code max} bytes. */
        byte[] readOwned(File file, Owner owner, int max) throws Exception;
    }

    /** What happened to one delivery. {@code outcome}: committed, rolled_back, rejected or pending. */
    static final class Result {
        final String buildId;
        final long deliverMicros;
        final String outcome;
        final String phase;
        final long committedAtNanos;
        final String code;

        Result(String buildId, long deliverMicros, String outcome, String phase, long committedAtNanos, String code) {
            this.buildId = buildId; this.deliverMicros = deliverMicros; this.outcome = outcome; this.phase = phase;
            this.committedAtNanos = committedAtNanos; this.code = code;
        }
    }

    final File appData;
    private final Fs fs;

    HotInboxDelivery(File appData, Fs fs) {
        this.appData = appData;
        this.fs = fs;
    }

    File files() { return new File(appData, "files"); }
    File inbox() { return new File(files(), INBOX); }
    File slots() { return new File(files(), SLOTS); }

    /** The app's uid / label (from {@code files/}). */
    Owner appOwner() throws Exception {
        File files = files();
        if (!files.isDirectory()) throw new HotPatchRejected("HOTPATCH_APP_MISSING", files + " does not exist (is TakuAgent installed?)");
        return fs.owner(files);
    }

    Result deliver(byte[] overlayOrNull, byte[] manifest, long waitMs) throws Exception {
        return deliver(overlayOrNull, null, manifest, waitMs);
    }

    /**
     * {@code overlayOrNull}: the v3 overlay layer; null for a v2 back-to-base build, whose staging is triggered by a
     * copy of {@code appLayer} (the app's own base {@code app.hbc}): the app ignores an inbox holding a manifest and
     * no layer file.
     */
    Result deliver(byte[] overlayOrNull, File appLayer, byte[] manifest, long waitMs) throws Exception {
        long t0 = System.nanoTime();
        String buildId = buildIdOf(manifest);
        String manifestSha = HotPatchSigner.sha256Hex(manifest);
        Owner app = appOwner();
        File inbox = inbox();
        if (Files.isSymbolicLink(inbox.toPath())) throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", "hot_inbox is a symbolic link");
        if (!Files.exists(inbox.toPath(), LinkOption.NOFOLLOW_LINKS)) fs.mkdir(inbox, app, 0700);
        Owner owner = fs.owner(inbox);
        byte[] trigger = null;
        if (overlayOrNull == null) {
            if (appLayer == null) throw new HotPatchRejected("HOTPATCH_BASE_MISSING", "no base app.hbc to deliver");
            trigger = fs.readOwned(appLayer, app, MAX_LAYER_BYTES);
        }
        try (Pinned dir = fs.pin(inbox)) {
            clearPrevious(dir, owner);
            if (overlayOrNull != null) place(dir, OVERLAY, overlayOrNull, owner);
            else place(dir, APP_LAYER, trigger, owner);
            place(dir, MARKER, manifestSha.getBytes(StandardCharsets.US_ASCII), owner);
            place(dir, MANIFEST, manifest, owner);
        }
        long deliverMicros = (System.nanoTime() - t0) / 1000;
        if (waitMs <= 0) return new Result(buildId, deliverMicros, "pending", "delivered", 0, null);
        return observe(buildId, app, manifestSha, t0 + waitMs * 1_000_000L, deliverMicros);
    }

    /**
     * A previous atomic delivery the app never consumed (it was not running) is superseded. Anything else in the
     * inbox (an adb push still arriving) is someone else's: refuse rather than mix two builds.
     */
    private void clearPrevious(Pinned dir, Owner owner) throws Exception {
        File manifest = dir.file(MANIFEST), marker = dir.file(MARKER);
        if (Files.exists(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            boolean ours;
            try {
                String expected = new String(fs.readOwned(marker, owner, 128), StandardCharsets.US_ASCII).trim();
                ours = expected.equals(HotPatchSigner.sha256Hex(fs.readOwned(manifest, owner, MAX_MANIFEST_BYTES)));
            } catch (Exception notOurs) {
                ours = false;
            }
            if (!ours) throw new HotPatchRejected("HOTPATCH_INBOX_BUSY", "another push is waiting in hot_inbox; try again once the app staged it");
            Files.deleteIfExists(manifest.toPath());
            for (String name : LAYER_NAMES) Files.deleteIfExists(dir.file(name).toPath());
        }
        Files.deleteIfExists(marker.toPath());
    }

    /** {@code name.part} (created new, adopted through its descriptor) → rename to {@code name}. */
    private void place(Pinned dir, String name, byte[] data, Owner owner) throws Exception {
        File part = dir.file(name + ".part");
        Files.deleteIfExists(part.toPath()); // unlink never follows a link
        try {
            fs.create(part, data, owner, 0600);
            fs.rename(part, dir.file(name));
        } finally {
            Files.deleteIfExists(part.toPath());
        }
    }

    private Result observe(String buildId, Owner app, String manifestSha, long deadline, long deliverMicros) {
        File manifest = new File(inbox(), MANIFEST);
        String phase = "delivered";
        while (true) {
            AppState state = appState(app);
            if (state != null) {
                if (state.quarantined.contains(buildId)) return finish(buildId, deliverMicros, "rolled_back", "quarantined", 0, null);
                JSONObject active = state.activeRecord();
                if (active != null && buildId.equals(active.optString("buildId"))) {
                    if ("COMMITTED".equals(state.status) && active.optBoolean("committed")) return finish(buildId, deliverMicros, "committed", "committed", System.nanoTime(), null);
                    phase = "trial";
                } else if ("delivered".equals(phase) && state.holds(buildId)) {
                    phase = "staged";
                }
            }
            if ("delivered".equals(phase) && !Files.exists(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                JSONObject last = resultFor(app, buildId, manifestSha);
                if (last != null && "rejected".equals(last.optString("result"))) {
                    return finish(buildId, deliverMicros, "rejected", "staging", 0, last.optString("code", "REJECTED"));
                }
                if (last != null && "staged".equals(last.optString("result"))) phase = "staged";
            }
            if (System.nanoTime() >= deadline) return new Result(buildId, deliverMicros, "pending", phase, 0, null);
            try { Thread.sleep(POLL_MS); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); return new Result(buildId, deliverMicros, "pending", phase, 0, null); }
        }
    }

    private Result finish(String buildId, long deliverMicros, String outcome, String phase, long at, String code) {
        File inbox = inbox();
        if (!Files.exists(new File(inbox, MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            try { Files.deleteIfExists(new File(inbox, MARKER).toPath()); } catch (IOException ignored) { }
        }
        return new Result(buildId, deliverMicros, outcome, phase, at, code);
    }

    /** Poll and restart use the same correlation rule. A recent mtime is not a receipt. Rejected
     * manifests may be unparseable, so the app echoes the SHA-256 of the raw envelope instead. */
    JSONObject resultFor(String buildId, String manifestSha) {
        try { return resultFor(appOwner(), buildId, manifestSha); }
        catch (Exception unavailable) { return null; }
    }

    private JSONObject resultFor(Owner app, String buildId, String manifestSha) {
        try {
            File file = new File(inbox(), "last_result.json");
            JSONObject last = new JSONObject(new String(fs.readOwned(file, app, MAX_STATE_BYTES), StandardCharsets.UTF_8));
            String id = last.optString("buildId", "");
            String digest = last.optString("manifestSha256", "");
            if (!id.isEmpty() && !buildId.equals(id)) return null;
            if (!digest.isEmpty()) return digest.equals(manifestSha) ? last : null;
            return buildId.equals(id) ? last : null;
        } catch (Exception absentOrPartial) {
            return null;
        }
    }

    boolean disabled() {
        return Files.exists(new File(slots(), "disabled").toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    /** Configuration only. The host process can still be using an earlier trust snapshot. */
    boolean autoCutConfigured() {
        return Files.isDirectory(slots().toPath(), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(new File(slots(), AUTO_CUT).toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    /** Creates {@code hot_slots/auto_cut} (the app's explicit opt-in to cut right after staging). */
    boolean ensureAutoCut() throws Exception {
        Owner app = appOwner();
        File slots = slots();
        if (Files.isSymbolicLink(slots.toPath())) throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", "hot_slots is a symbolic link");
        if (!Files.exists(slots.toPath(), LinkOption.NOFOLLOW_LINKS)) fs.mkdir(slots, app, 0700);
        Owner owner = fs.owner(slots);
        try (Pinned dir = fs.pin(slots)) {
            File flag = dir.file(AUTO_CUT);
            if (!Files.exists(flag.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    fs.create(flag, new byte[0], owner, 0600);
                    return true;
                } catch (FileAlreadyExistsException raced) {
                    // Validate the winner as well as a pre-existing flag.
                }
            }
            if (!Files.isRegularFile(flag.toPath(), LinkOption.NOFOLLOW_LINKS))
                throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", "invalid auto_cut marker");
            return false;
        }
    }

    static String buildIdOf(byte[] manifest) throws HotPatchRejected {
        try {
            JSONObject envelope = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
            return new JSONObject(envelope.getString("payload")).getString("buildId");
        } catch (Exception e) {
            throw new HotPatchRejected("HOTPATCH_MANIFEST_INVALID", "not a signed hot-bundle manifest");
        }
    }

    // ----------------------------------------------------------------------------------------- app records

    /** A read-only view of {@code files/hot_slots} (written by the app with tmp + rename; never trusted for security). */
    static final class AppState {
        final JSONObject json;
        final String active;
        final String status;
        final long rollbackFloor;
        final Set<String> quarantined;

        private AppState(JSONObject json, Set<String> quarantined) {
            this.json = json;
            this.active = json.optString("active");
            this.status = json.optString("status");
            this.rollbackFloor = json.optLong("rollbackFloor", 0);
            this.quarantined = quarantined;
        }

        JSONObject record(String slot) {
            JSONObject slots = json.optJSONObject("slots");
            return slots == null ? null : slots.optJSONObject(slot);
        }

        JSONObject activeRecord() { return record(active); }

        boolean holds(String buildId) {
            for (String slot : new String[] {"a", "b"}) {
                JSONObject r = record(slot);
                if (r != null && buildId.equals(r.optString("buildId"))) return true;
            }
            return false;
        }

        long maxRollbackIndex() {
            long max = rollbackFloor;
            for (String slot : new String[] {"a", "b"}) {
                JSONObject r = record(slot);
                if (r != null) max = Math.max(max, r.optLong("rollbackIndex", 0));
            }
            return max;
        }

        /** Slots in the order the app looks for base layers: the active one first. */
        String[] slotOrder() {
            if ("b".equals(active)) return new String[] {"b", "a"};
            return new String[] {"a", "b"};
        }
    }

    /** The app's slot state, or null (no state yet, the app is writing it, or it is not the app's file). */
    AppState appState() {
        try { return appState(appOwner()); } catch (Exception e) { return null; }
    }

    private AppState appState(Owner app) {
        File slots = slots();
        try {
            JSONObject json = new JSONObject(new String(fs.readOwned(new File(slots, "active_slot.json"), app, MAX_STATE_BYTES), StandardCharsets.UTF_8));
            if (!"haipro.hot-slots/1".equals(json.optString("schema"))
                    || !Set.of("COMMITTED", "TRIAL").contains(json.optString("status"))) return null;
            Set<String> bans = new LinkedHashSet<>();
            File q = new File(slots, "quarantine.list");
            if (Files.exists(q.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                for (String line : new String(fs.readOwned(q, app, MAX_STATE_BYTES), StandardCharsets.UTF_8).split("\n")) {
                    if (!line.trim().isEmpty()) bans.add(line.trim());
                }
            }
            return new AppState(json, bans);
        } catch (Exception absentOrPartial) {
            return null;
        }
    }

    /** True while a build sits in the inbox unconsumed. */
    boolean inboxWaiting() { return Files.exists(new File(inbox(), MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS); }

    /** A slot holding the kit's base layers: what an overlay must name as its base, and its app.hbc. */
    static final class BaseSlot {
        final String slot;
        final String lineage;
        final File appLayer;
        final String buildId;
        final long rollbackIndex;
        final String overlaySha;

        BaseSlot(String slot, String lineage, File appLayer, String buildId, long rollbackIndex, String overlaySha) {
            this.slot = slot; this.lineage = lineage; this.appLayer = appLayer; this.buildId = buildId;
            this.rollbackIndex = rollbackIndex; this.overlaySha = overlaySha;
        }
    }

    /**
     * The first slot (active first, like the app's own {@code findBaseLayer}) whose split manifest lists the kit's
     * vendor and app layers, or null. Its lineage ({@code baseBuildId} of an overlay, else its own {@code buildId})
     * is what the next overlay must name, which keeps working after a back-to-base build changed the lineage.
     */
    BaseSlot findBase(String vendorSha, String appSha) {
        Owner app;
        try { app = appOwner(); } catch (Exception e) { return null; }
        AppState state = appState(app);
        String[] order = state == null ? new String[] {"a", "b"} : state.slotOrder();
        return readBase(app, order, vendorSha, appSha);
    }

    /** Only the exact slot named by active_slot.json may identify the committed overlay. */
    BaseSlot committedBase(AppState state, String vendorSha, String appSha) {
        if (state == null) return null;
        String slot = "TRIAL".equals(state.status) ? state.json.optString("lastGood") : state.active;
        if (!"a".equals(slot) && !"b".equals(slot)) return null;
        JSONObject record = state.record(slot);
        if (record == null || !record.optBoolean("committed")) return null;
        try {
            BaseSlot base = readBase(appOwner(), new String[]{slot}, vendorSha, appSha);
            return base != null && base.buildId.equals(record.optString("buildId")) && !state.quarantined.contains(base.buildId)
                    && base.rollbackIndex == record.optLong("rollbackIndex", -1) ? base : null;
        } catch (Exception absent) { return null; }
    }

    private BaseSlot readBase(Owner app, String[] order, String vendorSha, String appSha) {
        for (String slot : order) {
            File dir = new File(slots(), "slot_" + slot);
            try {
                byte[] raw = fs.readOwned(new File(dir, MANIFEST), app, MAX_MANIFEST_BYTES);
                JSONObject payload = new JSONObject(new JSONObject(new String(raw, StandardCharsets.UTF_8)).getString("payload"));
                String layout = payload.optString("layout");
                if (!HotPatchSigner.LAYOUT_SPLIT.equals(layout) && !HotPatchSigner.LAYOUT_OVERLAY.equals(layout)) continue;
                String vendor = null, appLayer = null, overlaySha = null;
                JSONArray layers = payload.getJSONArray("layers");
                for (int k = 0; k < layers.length(); k++) {
                    JSONObject layer = layers.getJSONObject(k);
                    if ("vendor.hbc".equals(layer.optString("file"))) vendor = layer.optString("sha256");
                    if (APP_LAYER.equals(layer.optString("file"))) appLayer = layer.optString("sha256");
                    if (OVERLAY.equals(layer.optString("file"))) overlaySha = layer.getString("sha256");
                }
                if (!vendorSha.equals(vendor) || !appSha.equals(appLayer)) continue;
                File appFile = new File(dir, APP_LAYER);
                if (!Files.isRegularFile(appFile.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                String buildId = payload.getString("buildId");
                String lineage = HotPatchSigner.LAYOUT_OVERLAY.equals(layout) ? payload.getString("baseBuildId") : buildId;
                if (HotPatchSigner.LAYOUT_OVERLAY.equals(layout) != (overlaySha != null)) continue;
                return new BaseSlot(slot, lineage, appFile, buildId, payload.getLong("rollbackIndex"), overlaySha);
            } catch (Exception unreadable) {
                // absent, half-written, foreign or not the app's: try the other slot
            }
        }
        return null;
    }

    // ----------------------------------------------------------------------------------------- platform fs

    /** android.system.Os on the phone; {@link NioFs} elsewhere. */
    static Fs platformFs() {
        boolean android = System.getProperty("java.vm.name", "").toLowerCase(java.util.Locale.ROOT).contains("dalvik")
                || System.getProperty("java.vendor", "").toLowerCase(java.util.Locale.ROOT).contains("android");
        return android ? new AndroidFs() : new NioFs();
    }

    /** JVM implementation (host tests, non-Android runs): same link and overwrite refusals, no ownership. */
    static class NioFs implements Fs {
        @Override public Owner owner(File path) throws Exception {
            if (Files.isSymbolicLink(path.toPath())) throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", path + " is a symbolic link");
            if (!Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException(path + " does not exist");
            return new Owner(-1, -1, null);
        }

        @Override public Pinned pin(File dir) throws Exception {
            owner(dir);
            return new Pinned() {
                public File file(String name) { return new File(dir, name); }
                public void close() { }
            };
        }

        @Override public void create(File file, byte[] data, Owner owner, int mode) throws Exception {
            try (FileChannel ch = FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) ch.write(buffer);
                ch.force(true);
            }
            adopted(file, owner, mode);
        }

        /** Host hook (tests record it); the phone adopts through the descriptor. */
        void adopted(File file, Owner owner, int mode) throws Exception { }

        @Override public void mkdir(File dir, Owner owner, int mode) throws Exception {
            Files.createDirectory(dir.toPath());
            adopted(dir, owner, mode);
        }

        @Override public void rename(File from, File to) throws Exception {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override public byte[] readOwned(File file, Owner owner, int max) throws Exception {
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException(file + " is not a regular file");
            try (FileChannel ch = FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = ch.size();
                if (size > max) throw new IOException(file + " is larger than " + max + " bytes");
                ByteBuffer buffer = ByteBuffer.allocate((int) size);
                while (buffer.hasRemaining() && ch.read(buffer) >= 0) { }
                return buffer.array();
            }
        }
    }

    /** The phone: descriptor-relative, link-refusing, adopting through descriptors (see the class comment). */
    static final class AndroidFs implements Fs {
        private static final String LABEL = "security.selinux";

        @Override public Owner owner(File path) throws Exception {
            android.system.StructStat st = android.system.Os.lstat(path.getPath());
            if (android.system.OsConstants.S_ISLNK(st.st_mode)) throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", path + " is a symbolic link");
            String label = null;
            try {
                byte[] raw = android.system.Os.getxattr(path.getPath(), LABEL);
                int end = raw.length;
                while (end > 0 && raw[end - 1] == 0) end--;
                label = new String(raw, 0, end, StandardCharsets.US_ASCII);
            } catch (Exception noLabel) {
                // no readable label: ownership alone
            }
            return new Owner(st.st_uid, st.st_gid, label);
        }

        @Override public Pinned pin(File dir) throws Exception {
            FileDescriptor fd = openDirectory(dir);
            android.os.ParcelFileDescriptor held;
            try {
                held = android.os.ParcelFileDescriptor.dup(fd);
            } finally {
                android.system.Os.close(fd);
            }
            String base = "/proc/self/fd/" + held.getFd();
            return new Pinned() {
                public File file(String name) { return new File(base, name); }
                public void close() { try { held.close(); } catch (IOException ignored) { } }
            };
        }

        @Override public void create(File file, byte[] data, Owner owner, int mode) throws Exception {
            FileDescriptor fd;
            try {
                fd = android.system.Os.open(file.getPath(), android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_CREAT
                        | android.system.OsConstants.O_EXCL | android.system.OsConstants.O_NOFOLLOW | android.system.OsConstants.O_CLOEXEC, mode);
            } catch (android.system.ErrnoException e) {
                if (e.errno == android.system.OsConstants.EEXIST) throw new FileAlreadyExistsException(file.getPath());
                throw e;
            }
            try {
                int off = 0;
                while (off < data.length) off += android.system.Os.write(fd, data, off, data.length - off);
                android.system.Os.fsync(fd);
                adopt(fd, owner, mode);
            } finally {
                android.system.Os.close(fd);
            }
        }

        @Override public void mkdir(File dir, Owner owner, int mode) throws Exception {
            android.system.Os.mkdir(dir.getPath(), mode);
            FileDescriptor fd = openDirectory(dir);
            try { adopt(fd, owner, mode); } finally { android.system.Os.close(fd); }
        }

        /** O_NOFOLLOW refuses a link as the last component; fstat proves it is a directory (O_DIRECTORY is not public API). */
        private static FileDescriptor openDirectory(File dir) throws Exception {
            FileDescriptor fd = android.system.Os.open(dir.getPath(), android.system.OsConstants.O_RDONLY | android.system.OsConstants.O_NOFOLLOW
                    | android.system.OsConstants.O_CLOEXEC, 0);
            try {
                if (!android.system.OsConstants.S_ISDIR(android.system.Os.fstat(fd).st_mode)) throw new IOException(dir + " is not a directory");
                return fd;
            } catch (Exception notADirectory) {
                android.system.Os.close(fd);
                throw notADirectory;
            }
        }

        /** chown, chmod and the SELinux label on the open file itself; a path swapped in meanwhile is never touched. */
        private static void adopt(FileDescriptor fd, Owner owner, int mode) throws Exception {
            if (owner.uid >= 0) android.system.Os.fchown(fd, owner.uid, owner.gid);
            android.system.Os.fchmod(fd, mode);
            if (owner.label != null && !owner.label.isEmpty()) {
                try (android.os.ParcelFileDescriptor held = android.os.ParcelFileDescriptor.dup(fd)) {
                    android.system.Os.setxattr("/proc/self/fd/" + held.getFd(), LABEL, (owner.label + "\0").getBytes(StandardCharsets.US_ASCII), 0);
                }
            }
        }

        @Override public void rename(File from, File to) throws Exception {
            android.system.Os.rename(from.getPath(), to.getPath());
        }

        @Override public byte[] readOwned(File file, Owner owner, int max) throws Exception {
            FileDescriptor fd = android.system.Os.open(file.getPath(), android.system.OsConstants.O_RDONLY | android.system.OsConstants.O_NOFOLLOW
                    | android.system.OsConstants.O_CLOEXEC, 0);
            try {
                android.system.StructStat st = android.system.Os.fstat(fd);
                if (!android.system.OsConstants.S_ISREG(st.st_mode)) throw new IOException(file + " is not a regular file");
                if (owner.uid >= 0 && st.st_uid != owner.uid) throw new IOException(file + " is not owned by the app");
                if (st.st_size > max) throw new IOException(file + " is larger than " + max + " bytes");
                byte[] data = new byte[(int) st.st_size];
                int off = 0;
                while (off < data.length) {
                    int n = android.system.Os.read(fd, data, off, data.length - off);
                    if (n <= 0) throw new IOException(file + " shrank while being read");
                    off += n;
                }
                return data;
            } finally {
                android.system.Os.close(fd);
            }
        }
    }
}
