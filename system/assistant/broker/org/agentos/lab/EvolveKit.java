// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

/**
 * An installed evolve kit (Live-OS spec §4.2): the base build's link table plus one editable source per
 * first-party module, written by {@code system/agent-app/scripts/build-evolve-kit.cjs} after a split build and
 * unpacked under {@code /data/haipro/evolve/kits/<baseBuildId>/}:
 * <pre>
 * kit.json        {schema:"haipro.evolve-kit/1", base:{buildId, hostAbi, vendor:{sha256,size}, app:{sha256,size}}, modules, generatedAtMs}
 * linktable.json  {schema:"haipro.linktable/1", ids:{"&lt;path key&gt;": &lt;module id&gt;, …}, collisions:[…]}
 * modules/&lt;escaped path key&gt;.module.js
 * </pre>
 * A path key is escaped by percent-encoding every UTF-8 byte outside {@code [A-Za-z0-9._-]} ({@code /} → {@code %2F}),
 * which is reversible and collision-free.
 */
final class EvolveKit {
    static final String KIT_SCHEMA = "haipro.evolve-kit/1";
    static final String LINKTABLE_SCHEMA = "haipro.linktable/1";
    static final String MODULE_SUFFIX = ".module.js";
    private static final long MAX_ZIP_BYTES = 64L * 1024 * 1024;
    private static final long MAX_ENTRY_BYTES = 8L * 1024 * 1024;
    private static final int MAX_ENTRIES = 20_000;
    private static final Pattern MODULE_FILE = Pattern.compile("modules/[A-Za-z0-9._%-]{1,240}\\.module\\.js");

    final File dir;
    final String baseBuildId;
    final int hostAbi;
    final HotPatchSigner.LayerRef vendor;
    final HotPatchSigner.LayerRef app;
    final int modules;
    final MicroLinker.LinkTable table;

    private EvolveKit(File dir, JSONObject kit, MicroLinker.LinkTable table) throws HotPatchRejected {
        this.dir = dir;
        if (!KIT_SCHEMA.equals(kit.optString("schema"))) throw invalid("kit.json schema");
        JSONObject base = kit.optJSONObject("base");
        if (base == null) throw invalid("kit.json has no base");
        this.baseBuildId = base.optString("buildId");
        if (!HotPatchSigner.BUILD_ID.matcher(baseBuildId).matches()) throw invalid("base.buildId");
        this.hostAbi = base.optInt("hostAbi", 1);
        try {
            this.vendor = layer(base.getJSONObject("vendor"));
            this.app = layer(base.getJSONObject("app"));
        } catch (Exception bad) { // JSONException is checked on Android, unchecked on the desktop
            throw invalid("base layers: " + bad.getMessage());
        }
        this.modules = kit.optInt("modules", 0);
        this.table = table;
    }

    /** Link identity includes the actual resolver map. buildId can be reused on kit installation. */
    String linkDigest() throws Exception {
        String input = HotPatchSigner.PyJson.compact(java.util.List.of(
                "haipro.link-input/1", baseBuildId, hostAbi, vendor.sha256, vendor.size, app.sha256, app.size, table.ids));
        return HotPatchSigner.sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    private static HotPatchSigner.LayerRef layer(JSONObject json) throws org.json.JSONException {
        return new HotPatchSigner.LayerRef(json.getString("sha256"), json.getLong("size"));
    }

    /** Loads an unpacked kit directory. */
    static EvolveKit open(File dir) throws HotPatchRejected {
        try {
            recoverTree(dir);
            JSONObject kit = new JSONObject(read(new File(dir, "kit.json")));
            JSONObject links = new JSONObject(read(new File(dir, "linktable.json")));
            if (!LINKTABLE_SCHEMA.equals(links.optString("schema"))) throw invalid("linktable.json schema");
            JSONObject ids = links.getJSONObject("ids");
            Map<String, Long> table = new LinkedHashMap<>();
            java.util.Set<Long> seen = new java.util.HashSet<>();
            for (java.util.Iterator<String> it = ids.keys(); it.hasNext(); ) {
                String key = it.next();
                long id = ids.getLong(key);
                if (id < 0 || id >= (1L << 31)) throw invalid("module id out of range: " + key);
                if (!seen.add(id)) throw invalid("module id " + id + " appears twice");
                table.put(key, id);
            }
            return new EvolveKit(dir, kit, new MicroLinker.LinkTable(table));
        } catch (HotPatchRejected rejected) {
            throw rejected;
        } catch (Exception e) {
            throw invalid(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** The kit's source for {@code key}, or null when the kit has no such first-party module. */
    String moduleSource(String key) throws IOException {
        File file = new File(new File(dir, "modules"), escapeKey(key) + MODULE_SUFFIX);
        if (!file.isFile() || Files.isSymbolicLink(file.toPath())) return null;
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    JSONObject describe() throws org.json.JSONException {
        return new JSONObject().put("baseBuildId", baseBuildId).put("modules", modules).put("hostAbi", hostAbi)
                .put("linkTable", table.size()).put("dir", dir.getPath());
    }

    /**
     * Unpacks {@code zip} into {@code kitsRoot/<baseBuildId>/} (replacing an older copy in one rename) after
     * {@code baseCheck} accepted its {@code base}. Entry names are allow-listed (no traversal, no links).
     */
    static EvolveKit install(File zip, File kitsRoot, BaseCheck baseCheck) throws Exception {
        return unpack(zip, kitsRoot, baseCheck, true);
    }

    /** Private, short-lived inspection by LiveBaseArchive. Never used for a published kit. */
    static EvolveKit inspect(File zip, File kitsRoot, BaseCheck baseCheck) throws Exception {
        return unpack(zip, kitsRoot, baseCheck, false);
    }

    private static EvolveKit unpack(File zip, File kitsRoot, BaseCheck baseCheck, boolean durable) throws Exception {
        if (zip == null || !zip.isFile() || Files.isSymbolicLink(zip.toPath())) throw new HotPatchRejected("HOTPATCH_ARG_INVALID", "path must be an evolve-kit.zip file");
        if (zip.length() > MAX_ZIP_BYTES) throw invalid("zip larger than " + MAX_ZIP_BYTES + " bytes");
        if (durable) HotPatchSigner.ensureDirectory(kitsRoot.toPath());
        else Files.createDirectories(kitsRoot.toPath());
        File incoming = new File(kitsRoot, ".incoming-" + System.nanoTime());
        try {
            if (!incoming.mkdirs() || !new File(incoming, "modules").mkdirs()) throw new IOException("cannot create " + incoming);
            int entries = 0;
            long total = 0;
            try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip.toPath()))) {
                for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                    if (++entries > MAX_ENTRIES) throw invalid("too many entries");
                    String name = entry.getName();
                    if (name.startsWith("evolve-kit/")) name = name.substring("evolve-kit/".length());
                    if (entry.isDirectory() || name.isEmpty()) {
                        if (name.isEmpty() || name.equals("modules/")) continue;
                        throw invalid("unexpected directory " + entry.getName());
                    }
                    if (!name.equals("kit.json") && !name.equals("linktable.json") && !MODULE_FILE.matcher(name).matches()) {
                        throw invalid("unexpected entry " + entry.getName());
                    }
                    byte[] data = readBounded(in, MAX_ENTRY_BYTES);
                    total += data.length;
                    if (total > MAX_ZIP_BYTES) throw invalid("uncompressed size larger than " + MAX_ZIP_BYTES + " bytes");
                    File out = new File(incoming, name);
                    if (out.exists()) throw invalid("duplicate entry " + name);
                    Files.write(out.toPath(), data, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
                }
            }
            EvolveKit staged = open(incoming);
            baseCheck.accept(staged);
            File target = new File(kitsRoot, staged.baseBuildId);
            return publishTree(incoming, target, durable, EvolveKit::open);
        } finally {
            deleteTree(incoming);
        }
    }

    /** Seal only a complete verified tree, content first and each directory once, bottom up.
     * All callers write into a new, private staging directory owned by the Broker. */
    private static void seal(Path dir) throws IOException {
        try (var children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    seal(child);
                } else {
                    if (!Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) throw new IOException("unsafe staged entry");
                    try (FileChannel file = FileChannel.open(child, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        file.force(true);
                    }
                }
            }
        }
        HotPatchSigner.syncDirectory(dir);
    }

    private static Path backup(Path target) {
        return target.resolveSibling("." + target.getFileName() + ".previous");
    }

    /** An interrupted two-rename swap can leave the old directory parked. Restore it before
     * opening the kit or workspace. Never replace an existing tree or follow a parked symlink. */
    static synchronized boolean recoverTree(File directory) throws IOException {
        Path target = directory.toPath();
        Path old = backup(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) || !Files.exists(old, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isDirectory(old, LinkOption.NOFOLLOW_LINKS)) throw new IOException("unsafe previous tree");
        Files.move(old, target, StandardCopyOption.ATOMIC_MOVE);
        HotPatchSigner.syncDirectory(target.toAbsolutePath().getParent());
        return true;
    }

    interface Verify<T> { T read(File target) throws Exception; }

    /** Caller holds its lane lock. Keep the previous tree intact until the replacement and its
     * directory entry are durable and it can be reopened. Never delete a failed rollback. */
    static <T> T publishTree(File incoming, File directory, boolean durable, Verify<T> verify) throws Exception {
        Path target = directory.toPath(), old = backup(target), stage = incoming.toPath();
        Path parent = target.toAbsolutePath().getParent();
        if (!Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS)) throw new IOException("unsafe staged tree");
        if (durable) seal(stage);
        synchronized (EvolveKit.class) {
            if (durable) recoverTree(directory);
            boolean hadPrevious = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            if (hadPrevious && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("unsafe destination tree");
            if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) {
                if (!hadPrevious || !Files.isDirectory(old, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("unsafe previous tree");
                // Interrupted after publishing a complete, durable tree. Validate before cleanup.
                verify.read(directory);
                deleteTree(old.toFile());
            }
            if (hadPrevious) Files.move(target, old, StandardCopyOption.ATOMIC_MOVE);
            boolean swapped = false;
            T result;
            try {
                if (durable && hadPrevious) HotPatchSigner.syncDirectory(parent);
                Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
                swapped = true;
                if (durable) HotPatchSigner.syncDirectory(parent);
                result = verify.read(directory);
            } catch (Exception failure) {
                try {
                    if (swapped) Files.move(target, stage, StandardCopyOption.ATOMIC_MOVE);
                    if (hadPrevious) Files.move(old, target, StandardCopyOption.ATOMIC_MOVE);
                    if (durable) HotPatchSigner.syncDirectory(parent);
                } catch (Exception restore) { failure.addSuppressed(restore); }
                throw failure;
            }
            if (hadPrevious) deleteTree(old.toFile());
            return result;
        }
    }

    interface BaseCheck { void accept(EvolveKit kit) throws HotPatchRejected; }

    static String escapeKey(String key) {
        StringBuilder out = new StringBuilder();
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') out.append((char) c);
            else out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16))).append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
        }
        return out.toString();
    }

    static String unescapeKey(String escaped) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int k = 0; k < escaped.length(); k++) {
            char c = escaped.charAt(k);
            if (c == '%' && k + 2 < escaped.length()) {
                out.write(Integer.parseInt(escaped.substring(k + 1, k + 3), 16));
                k += 2;
            } else {
                out.write(c);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readBounded(InputStream in, long limit) throws IOException, HotPatchRejected {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        for (int n; (n = in.read(buffer)) > 0; ) {
            out.write(buffer, 0, n);
            if (out.size() > limit) throw invalid("entry larger than " + limit + " bytes");
        }
        return out.toByteArray();
    }

    private static String read(File file) throws IOException {
        if (Files.isSymbolicLink(file.toPath())) throw new IOException(file.getName() + " is a symbolic link");
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    private static HotPatchRejected invalid(String why) { return new HotPatchRejected("HOTPATCH_KIT_INVALID", why); }
}
