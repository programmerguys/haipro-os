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
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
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

    /** Created by the broker for a single local author operation. Never serialized. A successful
     * manifest publication is the point beyond which cancellation cannot undo or repeat it. */
    static final class AuthorFence {
        private final BooleanSupplier cancelled;
        final String attempt = UUID.randomUUID().toString();
        private boolean published;
        AuthorFence(BooleanSupplier cancelled) { this.cancelled = java.util.Objects.requireNonNull(cancelled); }
        void check() throws IOException {
            if (published || Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
                throw new IOException("LIVE_AUTHOR_CANCELLED");
        }
        boolean published() { return published; }
    }

    interface Seal { void beforeEnvelope() throws Exception; }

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
        return deliver(overlayOrNull, appLayer, manifest, waitMs, null, null);
    }

    Result deliver(byte[] overlayOrNull, File appLayer, byte[] manifest, long waitMs, AuthorFence fence, Seal seal) throws Exception {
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
            String layer = overlayOrNull != null ? OVERLAY : APP_LAYER;
            byte[] data = overlayOrNull != null ? overlayOrNull : trigger;
            byte[] marker = manifestSha.getBytes(StandardCharsets.US_ASCII);
            if (fence == null) {
                clearPrevious(dir, owner);
                place(dir, layer, data, owner);
                place(dir, MARKER, marker, owner);
                place(dir, MANIFEST, manifest, owner);
            } else {
                // An author may not displace even an earlier atomic delivery. Stage privately
                // until the turn has been rechecked following all potentially slow fsyncs.
                placeAuthor(dir, owner, layer, data, marker, manifest, fence, seal);
            }
        }
        long deliverMicros = (System.nanoTime() - t0) / 1000;
        if (waitMs <= 0) return new Result(buildId, deliverMicros, "pending", "delivered", 0, null);
        return observe(buildId, app, manifestSha, t0 + waitMs * 1_000_000L, deliverMicros);
    }

    private void placeAuthor(Pinned dir, Owner owner, String layer, byte[] data, byte[] marker,
                             byte[] manifest, AuthorFence fence, Seal seal) throws Exception {
        String prefix = ".author-" + fence.attempt + "-";
        File part = dir.file(prefix + MANIFEST);
        File body = dir.file(prefix + layer);
        File mark = dir.file(prefix + MARKER);
        try {
            fs.create(body, data, owner, 0600);
            fs.create(mark, marker, owner, 0600);
            if (present(dir.file(MANIFEST))) throw factoryBusy();
            for (String name : LAYER_NAMES) if (present(dir.file(name))) throw factoryBusy();
            try (var parts = Files.newDirectoryStream(dir.file(".").toPath(), "*.part")) {
                if (parts.iterator().hasNext()) throw factoryBusy();
            }
            // App state can commit just before it unlinks the old manifest. Only retire
            // a leftover marker whose digest the app already acknowledged as consumed.
            File stale = dir.file(MARKER);
            if (present(stale)) {
                if (!Files.isRegularFile(stale.toPath(), LinkOption.NOFOLLOW_LINKS)) throw factoryBusy();
                String old = new String(fs.readOwned(stale, owner, 64), StandardCharsets.US_ASCII);
                JSONObject last = new JSONObject(new String(fs.readOwned(dir.file("last_result.json"), owner, MAX_STATE_BYTES),
                        StandardCharsets.UTF_8));
                if (!old.matches("[a-f0-9]{64}") || !old.equals(last.opt("manifestSha256")) || present(dir.file(MANIFEST)))
                    throw factoryBusy();
                Files.delete(stale.toPath());
            }
            Files.createLink(dir.file(layer).toPath(), body.toPath());
            Files.createLink(dir.file(MARKER).toPath(), mark.toPath());
            checkTwin(dir, prefix, layer);
            checkTwin(dir, prefix, MARKER);
            if (disabled()) throw new HotPatchRejected("HOTPATCH_DISABLED", "host recovery switch is active");
            if (!autoCutConfigured()) throw new HotPatchRejected("HOTPATCH_AUTO_CUT_MISSING", "auto-cut no longer available");
            fence.check();
            // Even the private name is in an app-owned directory. Revoke the durable proof
            // of non-publication before placing ANY signed envelope there.
            seal.beforeEnvelope();
            fs.create(part, manifest, owner, 0600);
            checkTwin(dir, prefix, layer);
            checkTwin(dir, prefix, MARKER);
            if (disabled()) throw new HotPatchRejected("HOTPATCH_DISABLED", "host recovery switch is active");
            if (!autoCutConfigured()) throw new HotPatchRejected("HOTPATCH_AUTO_CUT_MISSING", "auto-cut no longer available");
            fence.check();
            Files.createLink(dir.file(MANIFEST).toPath(), part.toPath());
            fence.published = true;
            // The watcher listens for CLOSE_WRITE, not CREATE from link(2).
            File wake = dir.file(prefix + "wake");
            try { fs.create(wake, new byte[0], owner, 0600); Files.deleteIfExists(wake.toPath()); }
            catch (Exception ignored) { /* the receipt, not this notification, decides */ }
        } catch (FileAlreadyExistsException occupied) {
            throw factoryBusy();
        } finally {
            if (!fence.published()) {
                for (String name : new String[]{layer, MARKER}) {
                    try {
                        checkTwin(dir, prefix, name);
                        Files.deleteIfExists(dir.file(name).toPath());
                    } catch (Exception untouched) { /* absent or a different writer */ }
                }
            }
            for (File tmp : new File[]{part, mark, body}) {
                try { Files.deleteIfExists(tmp.toPath()); } catch (IOException ignored) { /* never a trigger */ }
            }
        }
    }

    /** Called only with an unsealed attempt read from the broker's private state at restart.
     * Validate both names and both digests before touching anything. Never replay a delivery. */
    boolean withdrawUnpublished(String attempt, String manifestSha, String layer, String layerSha) {
        try {
            if (!UUID.fromString(attempt).toString().equals(attempt) || !manifestSha.matches("[a-f0-9]{64}")) return false;
            String prefix = ".author-" + attempt + "-";
            Owner app = appOwner();
            File inbox = inbox();
            if (Files.notExists(inbox.toPath(), LinkOption.NOFOLLOW_LINKS)) return true;
            if (fs.owner(inbox).uid != app.uid) return false;
            try (Pinned dir = fs.pin(inbox)) {
                if (!Files.notExists(dir.file(MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS)
                        || !Files.notExists(dir.file(prefix + MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
                for (String name : LAYER_NAMES) {
                    if (!name.equals(layer) && !Files.notExists(dir.file(name).toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
                }
                try (var parts = Files.newDirectoryStream(dir.file(".").toPath(), "*.part")) {
                    if (parts.iterator().hasNext()) return false;
                }
                var verified = new LinkedHashMap<String, Object>();
                for (String name : new String[]{MARKER, layer}) {
                    File twin = dir.file(prefix + name);
                    if (!Files.notExists(dir.file(name).toPath(), LinkOption.NOFOLLOW_LINKS)) checkTwin(dir, prefix, name);
                    if (Files.notExists(twin.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                    BasicFileAttributes identity = Files.readAttributes(twin.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!identity.isRegularFile() || identity.fileKey() == null) return false;
                    boolean marker = MARKER.equals(name);
                    byte[] data = fs.readOwned(twin, app, marker ? 64 : MAX_LAYER_BYTES);
                    if (marker ? !Arrays.equals(data, manifestSha.getBytes(StandardCharsets.US_ASCII))
                            : !HotPatchSigner.sha256Hex(data).equals(layerSha)) return false;
                    verified.put(name, identity.fileKey());
                }
                for (String name : verified.keySet()) {
                    File twin = dir.file(prefix + name);
                    if (!Files.notExists(dir.file(MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
                    if (!verified.get(name).equals(Files.readAttributes(twin.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey()))
                        return false;
                    if (!Files.notExists(dir.file(name).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        checkTwin(dir, prefix, name);
                        Files.delete(dir.file(name).toPath());
                    }
                    Files.delete(twin.toPath());
                }
                HotPatchSigner.syncDirectory(dir.file(".").toPath());
                return Files.notExists(dir.file(MANIFEST).toPath(), LinkOption.NOFOLLOW_LINKS)
                        && Files.notExists(dir.file(MARKER).toPath(), LinkOption.NOFOLLOW_LINKS)
                        && Files.notExists(dir.file(layer).toPath(), LinkOption.NOFOLLOW_LINKS);
            }
        } catch (Exception uncertain) { return false; }
    }

    Result awaitAuthor(String id, String digest, long deadline) throws Exception {
        return observe(id, appOwner(), digest, deadline, 0);
    }

    /** Factory writes have no right to supersede another delivery. A private hard link proves
     * that an interrupted publication left this exact inode. The digest additionally checks its
     * contents. Never trust a path or replay an old manifest supplied by the inbox. */
    Result deliverFactory(File vendor, File appLayer, byte[] manifest, long waitMs) throws Exception {
        long t0 = System.nanoTime();
        String buildId = buildIdOf(manifest), digest = HotPatchSigner.sha256Hex(manifest);
        JSONObject envelope = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
        JSONObject payload = new JSONObject(envelope.getString("payload"));
        long index = payload.getLong("rollbackIndex");
        JSONArray layers = payload.getJSONArray("layers");
        String vendorHash = layers.getJSONObject(0).getString("sha256"), appHash = layers.getJSONObject(1).getString("sha256");
        // A retry may sign again at another createdAt. Bind the stable intent to the device
        // key, build, rollback index and actual packaged layers, never just the build name.
        String transaction = String.join("\n", buildId, Long.toString(index), envelope.getJSONObject("signature").getString("keyId"),
                vendorHash, appHash);
        String prefix = ".factory-" + HotPatchSigner.sha256Hex(transaction.getBytes(StandardCharsets.UTF_8)) + "-";
        Owner app = appOwner();
        File inbox = inbox();
        if (!Files.exists(inbox.toPath(), LinkOption.NOFOLLOW_LINKS)) fs.mkdir(inbox, app, 0700);
        Owner owner = fs.owner(inbox);
        if (owner.uid != app.uid) throw new HotPatchRejected("HOTPATCH_INBOX_INVALID", "unexpected inbox owner");
        try (Pinned dir = fs.pin(inbox)) {
            checkFactoryState(app, buildId, index);
            checkFactoryInbox(dir, prefix);
            File marker = dir.file(MARKER);
            if (present(marker)) {
                // Only an exact staging refusal permits another attempt after consumption.
                boolean hasVendor = present(dir.file("vendor.hbc")), hasApp = present(dir.file(APP_LAYER));
                if (!hasVendor || !hasApp) {
                    String prior = new String(fs.readOwned(marker, owner, 64), StandardCharsets.US_ASCII);
                    JSONObject last = resultFor(app, buildId, prior);
                    if (hasApp || hasVendor || last == null || !prior.equals(last.opt("manifestSha256"))
                            || !"rejected".equals(last.opt("result"))) throw factoryBusy();
                }
            }
            factoryFile(dir, owner, prefix, "vendor.hbc", factoryLayer(vendor, vendorHash), payload);
            factoryFile(dir, owner, prefix, APP_LAYER, factoryLayer(appLayer, appHash), payload);
            factoryFile(dir, owner, prefix, MARKER, digest.getBytes(StandardCharsets.US_ASCII), payload);
            factoryFile(dir, owner, prefix, MANIFEST, manifest, payload);
            // link(2) emits CREATE, which the existing Android watcher does not subscribe to.
            // A private CLOSE_WRITE wakes it even if all earlier events have already drained.
            File wake = dir.file(".factory-wake-" + UUID.randomUUID());
            try {
                fs.create(wake, new byte[0], owner, 0600);
                Files.deleteIfExists(wake.toPath());
            } catch (Exception ignored) { /* committed to inbox; the receipt decides */ }
            for (String name : new String[]{"vendor.hbc", APP_LAYER}) {
                try { Files.deleteIfExists(dir.file(prefix + name).toPath()); }
                catch (IOException ignored) { /* cleanup cannot reverse publication */ }
            }
        }
        Result result = observe(buildId, app, digest, t0 + waitMs * 1_000_000L, (System.nanoTime() - t0) / 1000);
        // Keep the marker twin for a late rejection after a timeout.
        if (!"pending".equals(result.outcome)) {
            try (Pinned dir = fs.pin(inbox)) {
                Files.deleteIfExists(dir.file(prefix + MARKER).toPath());
            } catch (Exception ignored) { /* best-effort housekeeping */ }
        }
        return result;
    }

    private static byte[] factoryLayer(File path, String sha) throws Exception {
        byte[] data = Files.readAllBytes(path.toPath());
        if (!sha.equals(HotPatchSigner.sha256Hex(data))) throw new HotPatchRejected("LIVE_BASE_CONFLICT", "factory layer changed");
        return data;
    }

    private static boolean present(File file) { return Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS); }

    private static HotPatchRejected factoryBusy() {
        return new HotPatchRejected("HOTPATCH_INBOX_BUSY", "inbox has a different or incomplete publication");
    }

    private void checkFactoryState(Owner app, String id, long index) throws Exception {
        AppState state = appState(app);
        if (state == null || disabled()) throw new HotPatchRejected("LIVE_BASE_STATE_UNKNOWN", "no confirmed host state");
        if (state.quarantined.contains(id)) throw new HotPatchRejected("HOTPATCH_QUARANTINED", "factory build failed its trial");
        if (!"builtin".equals(state.active) || !"COMMITTED".equals(state.status) || !state.json.isNull("pending")
                || !state.json.isNull("goldenLock") || state.record("a") != null || state.record("b") != null
                || state.maxRollbackIndex() >= index)
            throw new HotPatchRejected("LIVE_BASE_CONFLICT", "factory base cannot replace existing work");
    }

    private static void checkFactoryInbox(Pinned dir, String prefix) throws Exception {
        if (present(dir.file(MANIFEST))) throw factoryBusy();
        try (var parts = Files.newDirectoryStream(dir.file(".").toPath(), "*.part")) {
            if (parts.iterator().hasNext()) throw factoryBusy();
        }
        if (present(dir.file(MARKER))) checkTwin(dir, prefix, MARKER);
        for (String name : LAYER_NAMES) {
            if (!present(dir.file(name))) continue;
            if (!"vendor.hbc".equals(name) && !APP_LAYER.equals(name)) throw factoryBusy();
            checkTwin(dir, prefix, name);
        }
    }

    private static void checkTwin(Pinned dir, String prefix, String name) throws Exception {
        File dst = dir.file(name), twin = dir.file(prefix + name);
        if (!Files.isRegularFile(dst.toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(twin.toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isSameFile(dst.toPath(), twin.toPath())) throw factoryBusy();
    }

    private void factoryFile(Pinned dir, Owner owner, String prefix, String name, byte[] data, JSONObject payload) throws Exception {
        File dst = dir.file(name), twin = dir.file(prefix + name);
        boolean publish = MANIFEST.equals(name);
        boolean linked = present(dst);
        if (linked) {
            if (publish) throw factoryBusy();
            checkTwin(dir, prefix, name);
        }
        try {
            if (!publish && present(twin)) {
                if (!Files.isRegularFile(twin.toPath(), LinkOption.NOFOLLOW_LINKS)) throw factoryBusy();
                byte[] prior;
                try { prior = fs.readOwned(twin, owner, data.length); }
                catch (Exception unowned) { throw factoryBusy(); }
                if (Arrays.equals(prior, data)) {
                    if (!linked) Files.createLink(dst.toPath(), twin.toPath());
                    return;
                }
                if (!MARKER.equals(name) || !new String(prior, StandardCharsets.US_ASCII).matches("[a-f0-9]{64}"))
                    throw factoryBusy();
                // A freshly signed retry has a new digest. Only retire our own old marker.
                checkFactoryInbox(dir, prefix);
                if (linked) { checkTwin(dir, prefix, name); Files.delete(dst.toPath()); }
                Files.delete(twin.toPath());
            }
            File tmp = dir.file(".factory-" + UUID.randomUUID() + "-" + name + ".tmp");
            boolean collision = false;
            try {
                try { fs.create(tmp, data, owner, 0600); }
                catch (FileAlreadyExistsException other) { collision = true; throw other; }
                if (!publish) Files.createLink(twin.toPath(), tmp.toPath());
                checkFactoryInbox(dir, prefix);
                if (publish) {
                    for (String entry : new String[]{"vendor.hbc", APP_LAYER, MARKER}) checkTwin(dir, prefix, entry);
                    checkFactoryState(owner, payload.getString("buildId"), payload.getLong("rollbackIndex"));
                }
                Files.createLink(dst.toPath(), tmp.toPath()); // atomic refusal on EEXIST, never replace
            } finally {
                if (!collision) {
                    try { Files.deleteIfExists(tmp.toPath()); }
                    catch (IOException ignored) { /* an orphaned private temp cannot trigger the app */ }
                }
            }
        } catch (FileAlreadyExistsException otherWriter) {
            throw factoryBusy();
        }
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
                if (state.quarantined.contains(buildId)) return finish(buildId, manifestSha, app, deliverMicros, "rolled_back", "quarantined", 0, null);
                JSONObject active = state.activeRecord();
                if (active != null && buildId.equals(active.optString("buildId"))) {
                    if ("COMMITTED".equals(state.status) && active.optBoolean("committed")) return finish(buildId, manifestSha, app, deliverMicros, "committed", "committed", System.nanoTime(), null);
                    phase = "trial";
                } else if ("delivered".equals(phase) && state.holds(buildId)) {
                    phase = "staged";
                }
            }
            if ("delivered".equals(phase) && !Files.exists(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                JSONObject last = resultFor(app, buildId, manifestSha);
                if (last != null && "rejected".equals(last.optString("result"))) {
                    return finish(buildId, manifestSha, app, deliverMicros, "rejected", "staging", 0, last.optString("code", "REJECTED"));
                }
                if (last != null && "staged".equals(last.optString("result"))) phase = "staged";
            }
            if (System.nanoTime() >= deadline) return new Result(buildId, deliverMicros, "pending", phase, 0, null);
            try { Thread.sleep(POLL_MS); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); return new Result(buildId, deliverMicros, "pending", phase, 0, null); }
        }
    }

    private Result finish(String buildId, String digest, Owner app, long deliverMicros, String outcome, String phase, long at, String code) {
        try (Pinned dir = fs.pin(inbox())) {
            File marker = dir.file(MARKER);
            if (!present(dir.file(MANIFEST)) && present(marker)
                    && Arrays.equals(fs.readOwned(marker, app, 64), digest.getBytes(StandardCharsets.US_ASCII)))
                Files.deleteIfExists(marker.toPath());
        } catch (Exception ignored) { /* another publisher or no marker */ }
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
