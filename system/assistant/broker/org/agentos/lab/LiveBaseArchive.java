// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/**
 * Preflight the factory bundle inside an already authenticated installed TakuAgent APK. The caller
 * verifies the package identity and signature. Kit extraction is private to this preflight, never
 * to the active workspace. Only the four fixed file names may leave the outer ZIP.
 */
final class LiveBaseArchive implements AutoCloseable {
    private static final String PREFIX = "assets/liveos-base/";
    private static final String DESCRIPTOR = "base.json";
    private static final String VENDOR = "vendor.hbc", APP = "app.hbc", EVOLVE = "evolve.zip", LIVEUI = "liveui.zip";
    private static final Set<String> PAYLOAD = Set.of(VENDOR, APP, EVOLVE, LIVEUI);
    private static final int MIB = 1 << 20;
    private static final int MAX_DESCRIPTOR = 4096;
    private static final int MAX_METADATA = 2 * MIB;
    private static final int MAX_ARCHIVE = 96 * MIB;
    private static final int MAX_KIT = 32 * MIB;

    final String baseBuildId, vendorSha, appSha, archiveDigest;
    final String sourceManifestSha, linkDigest;
    final File vendor, app, evolve, liveui;
    private final File scratch;

    private LiveBaseArchive(File scratch, Descriptor descriptor) throws Exception {
        this.scratch = scratch;
        baseBuildId = descriptor.id;
        archiveDigest = descriptor.digest;
        vendor = new File(scratch, VENDOR);
        app = new File(scratch, APP);
        evolve = new File(scratch, EVOLVE);
        liveui = new File(scratch, LIVEUI);
        vendorSha = descriptor.sha(VENDOR);
        appSha = descriptor.sha(APP);
        EvolveKit links = checkedLinks();
        linkDigest = links.linkDigest();
        LiveUiKit source = checkedSources(links);
        sourceManifestSha = HotPatchSigner.sha256Hex(Files.readAllBytes(new File(source.dir, LiveUiKit.MANIFEST).toPath()));
    }

    /** Only validate the descriptor and outer directory. Not proof of a deployable base. */
    static String readBaseId(File apk) throws Exception {
        try (ZipFile zip = apkZip(apk)) {
            return new Descriptor(zip).id;
        } catch (Exception error) {
            throw rejection(error);
        }
    }

    static LiveBaseArchive open(File apk, File workParent) throws Exception {
        File scratch = null;
        boolean success = false;
        try {
            LiveBaseArchive result;
            try (ZipFile zip = apkZip(apk)) {
                Descriptor info = new Descriptor(zip);
                Path parent = workParent.toPath();
                Files.createDirectories(parent);
                require(Files.isDirectory(parent, NOFOLLOW_LINKS), "unsafe work directory");
                scratch = Files.createTempDirectory(parent, "live-base-").toFile();
                LiveUiWorkspace.ownerOnly(scratch.toPath(), true);
                byte[] buffer = new byte[64 * 1024];
                for (String name : PAYLOAD) {
                    ZipEntry entry = info.entries.get(name);
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    try (InputStream in = zip.getInputStream(entry);
                         OutputStream out = Files.newOutputStream(scratch.toPath().resolve(name), CREATE_NEW, NOFOLLOW_LINKS)) {
                        long total = 0;
                        for (int n; (n = in.read(buffer)) != -1;) {
                            total += n;
                            match(total <= entry.getSize(), "asset larger than declared");
                            digest.update(buffer, 0, n);
                            out.write(buffer, 0, n);
                        }
                        match(total == entry.getSize() && HotPatchSigner.hex(digest.digest()).equals(info.sha(name)),
                                "asset digest or size");
                    }
                }
                result = new LiveBaseArchive(scratch, info);
            }
            success = true;
            return result;
        } catch (Exception error) {
            throw rejection(error);
        } finally {
            if (!success) EvolveKit.deleteTree(scratch);
        }
    }

    @Override public void close() { EvolveKit.deleteTree(scratch); }

    private static ZipFile apkZip(File apk) throws Exception {
        require(Files.isRegularFile(apk.toPath(), NOFOLLOW_LINKS), "invalid package file");
        return new ZipFile(apk);
    }

    private static final class Descriptor {
        final String id, digest;
        final JSONObject files;
        final Map<String, ZipEntry> entries = new HashMap<>();

        Descriptor(ZipFile apk) throws Exception {
            for (var all = apk.entries(); all.hasMoreElements();) {
                ZipEntry entry = all.nextElement();
                if (!entry.getName().startsWith(PREFIX)) continue;
                String name = entry.getName().substring(PREFIX.length());
                require((name.equals(DESCRIPTOR) || PAYLOAD.contains(name)) && entries.put(name, entry) == null,
                        "unexpected or repeated base asset");
            }
            if (entries.isEmpty()) throw new HotPatchRejected("LIVE_BASE_MISSING", "no factory assets");
            require(entries.size() == PAYLOAD.size() + 1, "incomplete factory assets");
            ZipEntry manifest = entries.get(DESCRIPTOR);
            require(manifest.getSize() > 0 && manifest.getSize() <= MAX_DESCRIPTOR, "descriptor size");
            byte[] raw;
            try (InputStream in = apk.getInputStream(manifest)) {
                raw = read(in, MAX_DESCRIPTOR);
            }
            match(raw.length == manifest.getSize(), "descriptor length");
            digest = HotPatchSigner.sha256Hex(raw);
            JSONObject doc = DescriptorJson.parse(raw);
            require(doc.length() == 4 && "haipro.liveos-base/1".equals(doc.get("schema")), "base schema");
            id = doc.getString("baseBuildId");
            require(id.matches("factory-[0-9a-f]{48}"), "base build id");
            match(integer(doc, "hostAbi") == 1, "host ABI");
            files = doc.getJSONObject("files");
            require(files.length() == PAYLOAD.size(), "asset set");
            long total = 0;
            for (String name : PAYLOAD) {
                JSONObject item = files.getJSONObject(name);
                long size = integer(item, "size");
                long limit = name.endsWith(".zip") ? MAX_KIT : HotPatchSigner.MAX_LAYER_BYTES;
                require(item.length() == 2 && size > 0 && size <= limit && sha(name).matches("[0-9a-f]{64}"),
                        "asset metadata");
                match(size == entries.get(name).getSize(), "asset length");
                total += size;
            }
            require(total <= MAX_ARCHIVE && entries.get(VENDOR).getSize() + entries.get(APP).getSize()
                    <= HotPatchSigner.MAX_LAYER_BYTES, "base too large");
        }

        String sha(String name) throws Exception { return files.getJSONObject(name).getString("sha256"); }
    }

    /** Android's JSONTokener accepts duplicate names, comments and unquoted strings. This tiny
     * descriptor has only objects, positive decimal integers and plain ASCII strings in v1. */
    private static final class DescriptorJson {
        private static final Pattern TOKEN = Pattern.compile("\"[A-Za-z0-9_./-]{1,96}\"|[1-9][0-9]{0,9}|[{}:,]");
        private final Matcher matcher;
        private final String input;
        private int at;

        DescriptorJson(byte[] raw) {
            input = new String(raw, StandardCharsets.US_ASCII);
            matcher = TOKEN.matcher(input);
        }

        static JSONObject parse(byte[] raw) throws Exception {
            DescriptorJson parser = new DescriptorJson(raw);
            require(parser.next().equals("{"), "descriptor type");
            JSONObject value = parser.object(1);
            require(parser.next().isEmpty(), "trailing descriptor data");
            return value;
        }

        private String next() throws HotPatchRejected {
            while (at < input.length() && " \r\n\t".indexOf(input.charAt(at)) >= 0) at++;
            if (at == input.length()) return "";
            require(matcher.region(at, input.length()).lookingAt(), "descriptor token");
            at = matcher.end();
            return matcher.group();
        }

        private JSONObject object(int depth) throws Exception {
            require(depth <= 3, "descriptor nesting");
            JSONObject value = new JSONObject();
            while (true) {
                String token = next();
                require(token.startsWith("\"") && next().equals(":"), "descriptor member");
                String key = token.substring(1, token.length() - 1);
                require(!value.has(key), "duplicate descriptor key");
                String item = next();
                if (item.equals("{")) value.put(key, object(depth + 1));
                else if (item.startsWith("\"")) value.put(key, item.substring(1, item.length() - 1));
                else value.put(key, Long.parseLong(item));
                String sep = next();
                if (sep.equals("}")) return value;
                require(sep.equals(","), "descriptor separator");
            }
        }
    }

    /** The installers consume local ZIP records. Require a complete central directory as well
     * and reject repeated names, unexpected directories and oversize metadata before parsing. */
    private static void checkDirectory(File file, int maxEntries) throws Exception {
        try (ZipFile zip = new ZipFile(file)) {
            Set<String> names = new HashSet<>();
            long total = 0;
            require(zip.size() > 0 && zip.size() <= maxEntries, "kit entry count");
            for (var all = zip.entries(); all.hasMoreElements();) {
                ZipEntry entry = all.nextElement();
                String name = entry.getName();
                require(!entry.isDirectory() && names.add(name), "duplicate or directory in kit");
                long size = entry.getSize();
                require(size >= 0 && size <= MAX_KIT && (total += size) <= 64L * MIB, "kit expansion limit");
                if (name.equals("kit.json") || name.equals("linktable.json") || name.equals(LiveUiKit.MANIFEST))
                    require(size <= MAX_METADATA, "kit metadata limit");
            }
        }
    }

    /** Use the production kit checkers in an isolated directory. No separate validation rules for
     * module names, path traversal, compiler pinning, kit schemas or source digests. */
    private EvolveKit checkedLinks() throws Exception {
        checkDirectory(evolve, 20_000);
        checkDirectory(liveui, LiveUiWorkspace.MAX_FILES + 2);
        EvolveKit kit = EvolveKit.inspect(evolve, new File(scratch, "links"), staged -> {
            match(baseBuildId.equals(staged.baseBuildId) && staged.hostAbi == 1, "evolve kit base");
            match(staged.vendor.sha256.equals(vendorSha) && staged.vendor.size == vendor.length()
                    && staged.app.sha256.equals(appSha) && staged.app.size == app.length(), "evolve kit layers");
        });
        JSONObject metadata = metadata(kit.dir, "kit.json");
        match(integer(metadata.getJSONObject("base"), "hostAbi") == 1, "evolve kit ABI");
        JSONObject ids = metadata(kit.dir, "linktable.json").getJSONObject("ids");
        Set<String> expected = new HashSet<>();
        for (var item : kit.table.ids.entrySet()) {
            String key = item.getKey();
            // Expo assigns vendor-only virtual module names a leading NUL.
            MicroLinker.checkKey(item.getValue() < MicroLinker.APP_BASE && key.startsWith("\0") ? key.substring(1) : key);
            match(integer(ids, key) == item.getValue(), "link id");
            if (item.getValue() >= MicroLinker.APP_BASE)
                expected.add(EvolveKit.escapeKey(key) + EvolveKit.MODULE_SUFFIX);
        }
        String[] modules = new File(kit.dir, "modules").list();
        match(kit.modules > 0 && kit.modules == expected.size() && modules != null
                && modules.length == expected.size() && expected.containsAll(java.util.Arrays.asList(modules)),
                "module table coverage");
        return kit;
    }

    private LiveUiKit checkedSources(EvolveKit kit) throws Exception {
        LiveUiKit ui = LiveUiKit.inspect(liveui, new File(scratch, "sources"), LiveUiCompiler.defaultPins());
        match(baseBuildId.equals(ui.baseBuildId) && !ui.files.isEmpty(), "live UI base");
        for (String key : ui.files.keySet()) {
            Long id = kit.table.id(key);
            match(id != null && id >= MicroLinker.APP_BASE, "missing editable module");
        }
        for (String key : ui.resolve.values()) match(kit.table.has(key), "unresolved import");
        JSONObject source = metadata(ui.dir, LiveUiKit.MANIFEST);
        match(integer(source.getJSONObject("esbuild"), "size") == ui.esbuild().length(), "compiler size");
        JSONArray files = source.getJSONArray("files");
        for (int n = 0; n < files.length(); n++) {
            JSONObject row = files.getJSONObject(n);
            match(integer(row, "size") == new File(ui.dir, row.getString("path")).length(), "source size");
        }
        return ui;
    }

    private static JSONObject metadata(File dir, String name) throws Exception {
        File file = new File(dir, name);
        require(file.length() <= MAX_METADATA, "kit manifest too large");
        JSONTokener parser = new JSONTokener(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        Object value = parser.nextValue();
        require(value instanceof JSONObject && parser.nextClean() == 0, "invalid kit manifest");
        return (JSONObject) value;
    }

    private static long integer(JSONObject item, String key) throws Exception {
        Object value = item.get(key);
        require(value instanceof Integer || value instanceof Long, "expected integer");
        return ((Number) value).longValue();
    }

    private static byte[] read(InputStream in, int limit) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) != -1;) {
            require(bytes.size() + n <= limit, "oversize descriptor");
            bytes.write(buffer, 0, n);
        }
        return bytes.toByteArray();
    }

    private static void require(boolean ok, String detail) throws HotPatchRejected {
        if (!ok) throw new HotPatchRejected("LIVE_BASE_INVALID", detail);
    }

    private static void match(boolean ok, String detail) throws HotPatchRejected {
        if (!ok) throw new HotPatchRejected("LIVE_BASE_MISMATCH", detail);
    }

    private static HotPatchRejected rejection(Exception error) {
        if (error instanceof HotPatchRejected r && r.code.startsWith("LIVE_BASE_")) return r;
        if (error instanceof IOException && !(error instanceof java.util.zip.ZipException))
            return new HotPatchRejected("LIVE_BASE_IO", "cannot read or stage factory bundle");
        return new HotPatchRejected("LIVE_BASE_INVALID", "invalid factory bundle or tool kit");
    }
}
