// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * An installed live-UI kit ({@code system/agent-app/scripts/build-liveui-kit.cjs}), unpacked under
 * {@code <evolveRoot>/liveui/kits/<baseBuildId>/}:
 * <pre>
 * liveui-kit.json  {schema:"haipro.liveui-kit/1", baseBuildId, roots, compile, esbuild:{version, platform, sha256, size},
 *                   files:[{path, sha256, size}], resolve:{"&lt;bare specifier&gt;": "&lt;path key&gt;"}, generatedAtMs}
 * bin/esbuild      the compiler; its SHA-256 must be one of the broker's pins ({@link LiveUiCompiler#ESBUILD_SHA256})
 * src/…            the baseline sources the base build was made from
 * </pre>
 * Install refuses anything the manifest does not list, any digest or size that differs, any entry name that is not a
 * plain path ({@link LiveUiWorkspace#checkPath} for sources), and any esbuild that is not pinned: the broker runs
 * that binary as root, so a kit can never bring a compiler of its own. {@link #open} checks the binary's digest
 * again once per broker process.
 */
final class LiveUiKit {
    static final String SCHEMA = "haipro.liveui-kit/1";
    static final String MANIFEST = "liveui-kit.json";
    static final String ESBUILD = "bin/esbuild";
    private static final long MAX_ZIP_BYTES = 64L * 1024 * 1024;
    private static final long MAX_ENTRY_BYTES = 32L * 1024 * 1024;
    private static final int MAX_ENTRIES = LiveUiWorkspace.MAX_FILES + 2;

    final File dir;
    final String baseBuildId;
    final String esbuildVersion;
    final String esbuildSha256;
    /** path key → SHA-256 of its baseline content. */
    final Map<String, String> files;
    /** bare specifier → path key. */
    final Map<String, String> resolve;

    private LiveUiKit(File dir, JSONObject manifest) throws Exception {
        this.dir = dir;
        if (!SCHEMA.equals(manifest.optString("schema"))) throw invalid(MANIFEST + " schema is not " + SCHEMA);
        baseBuildId = manifest.optString("baseBuildId");
        if (!HotPatchSigner.BUILD_ID.matcher(baseBuildId).matches()) throw invalid("baseBuildId");
        JSONObject esbuild = manifest.optJSONObject("esbuild");
        if (esbuild == null) throw invalid("no esbuild");
        esbuildVersion = esbuild.optString("version");
        esbuildSha256 = esbuild.optString("sha256");
        JSONArray roots = manifest.optJSONArray("roots");
        if (roots == null || !LiveUiWorkspace.ROOTS.equals(toList(roots))) {
            // A kit from before the whole of src/ became editable names the three live folders: build it again.
            throw invalid("the kit covers " + (roots == null ? "no roots" : toList(roots)) + " but this broker edits " + LiveUiWorkspace.ROOTS
                    + "; deploy again (haipro live liveui deploy --serial …)");
        }
        Map<String, String> fileMap = new TreeMap<>();
        JSONArray list = manifest.optJSONArray("files");
        if (list == null) throw invalid("no files");
        for (int n = 0; n < list.length(); n++) {
            JSONObject f = list.getJSONObject(n);
            String key = LiveUiWorkspace.checkPath(f.optString("path"));
            String sha = f.optString("sha256");
            if (!sha.matches("[0-9a-f]{64}")) throw invalid(key + " sha256");
            if (fileMap.put(key, sha) != null) throw invalid("duplicate file " + key);
        }
        files = Collections.unmodifiableMap(fileMap);
        Map<String, String> bare = new TreeMap<>();
        JSONObject r = manifest.optJSONObject("resolve");
        if (r != null) for (Iterator<String> it = r.keys(); it.hasNext(); ) {
            String spec = it.next();
            String key = r.getString(spec);
            MicroLinker.checkKey(key);
            bare.put(spec, key);
        }
        resolve = Collections.unmodifiableMap(bare);
    }

    File esbuild() { return new File(dir, ESBUILD); }

    LiveUiWorkspace baseline() { return new LiveUiWorkspace(dir); }

    /** An installed kit; refuses a damaged one and an esbuild that is not pinned. */
    static LiveUiKit open(File dir, Set<String> esbuildPins) throws Exception {
        EvolveKit.recoverTree(dir);
        File manifest = new File(dir, MANIFEST);
        if (!manifest.isFile()) throw invalid(manifest + " is missing");
        LiveUiKit kit;
        try {
            kit = new LiveUiKit(dir, new JSONObject(new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8)));
        } catch (HotPatchRejected rejected) {
            throw rejected;
        } catch (Exception bad) { // JSONException is checked on Android, unchecked on the desktop
            throw invalid(MANIFEST + ": " + bad.getMessage());
        }
        if (!esbuildPins.contains(kit.esbuildSha256)) throw new HotPatchRejected("LIVE_UI_ESBUILD_UNPINNED", "kit names esbuild " + kit.esbuildSha256);
        File bin = kit.esbuild();
        if (Files.isSymbolicLink(bin.toPath()) || !bin.isFile()) throw invalid(ESBUILD + " is missing");
        String actual = HotPatchSigner.sha256Hex(Files.readAllBytes(bin.toPath()));
        if (!actual.equals(kit.esbuildSha256)) throw new HotPatchRejected("LIVE_UI_ESBUILD_UNPINNED", ESBUILD + " sha256 " + actual + " is not the kit's");
        return kit;
    }

    /** Unpacks {@code zip} into {@code kitsRoot/<baseBuildId>} (replacing an older copy) after checking every byte. */
    static LiveUiKit install(File zip, File kitsRoot, Set<String> esbuildPins) throws Exception {
        return unpack(zip, kitsRoot, esbuildPins, true);
    }

    /** Verify inside a private temporary root. No directory here may become the installed kit. */
    static LiveUiKit inspect(File zip, File kitsRoot, Set<String> esbuildPins) throws Exception {
        return unpack(zip, kitsRoot, esbuildPins, false);
    }

    private static LiveUiKit unpack(File zip, File kitsRoot, Set<String> esbuildPins, boolean durable) throws Exception {
        if (Files.isSymbolicLink(zip.toPath()) || !zip.isFile()) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", zip + " is not a regular file");
        if (zip.length() > MAX_ZIP_BYTES) throw invalid("zip larger than " + MAX_ZIP_BYTES + " bytes");
        if (durable) HotPatchSigner.ensureDirectory(kitsRoot.toPath());
        else Files.createDirectories(kitsRoot.toPath());
        LiveUiWorkspace.ownerOnly(kitsRoot.toPath(), true);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip.toPath()))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                if (entries.size() >= MAX_ENTRIES) throw invalid("more than " + MAX_ENTRIES + " entries");
                if (!name.equals(MANIFEST) && !name.equals(ESBUILD)) LiveUiWorkspace.checkPath(name);
                byte[] data = readBounded(in, MAX_ENTRY_BYTES);
                total += data.length;
                if (total > MAX_ZIP_BYTES) throw invalid("uncompressed size larger than " + MAX_ZIP_BYTES + " bytes");
                if (entries.put(name, data) != null) throw invalid("duplicate entry " + name);
            }
        }
        byte[] manifestBytes = entries.get(MANIFEST);
        if (manifestBytes == null) throw invalid("no " + MANIFEST);
        LiveUiKit described;
        try {
            described = new LiveUiKit(kitsRoot, new JSONObject(new String(manifestBytes, StandardCharsets.UTF_8)));
        } catch (HotPatchRejected rejected) {
            throw rejected;
        } catch (Exception bad) {
            throw invalid(MANIFEST + ": " + bad.getMessage());
        }
        if (!esbuildPins.contains(described.esbuildSha256)) {
            throw new HotPatchRejected("LIVE_UI_ESBUILD_UNPINNED", "kit brings esbuild " + described.esbuildSha256 + "; this broker runs only " + esbuildPins);
        }
        byte[] esbuild = entries.get(ESBUILD);
        if (esbuild == null || !HotPatchSigner.sha256Hex(esbuild).equals(described.esbuildSha256)) {
            throw new HotPatchRejected("LIVE_UI_ESBUILD_UNPINNED", ESBUILD + " does not match the kit's pinned digest");
        }
        Set<String> listed = new HashSet<>(described.files.keySet());
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String name = e.getKey();
            if (name.equals(MANIFEST) || name.equals(ESBUILD)) continue;
            String sha = described.files.get(name);
            if (sha == null) throw invalid(name + " is not listed in " + MANIFEST);
            if (!sha.equals(HotPatchSigner.sha256Hex(e.getValue()))) throw invalid(name + " does not match its sha256");
            listed.remove(name);
        }
        if (!listed.isEmpty()) throw invalid("missing " + listed);
        File incoming = new File(kitsRoot, ".incoming-" + System.nanoTime());
        try {
            Files.createDirectory(incoming.toPath());
            LiveUiWorkspace.ownerOnly(incoming.toPath(), true);
            LiveUiWorkspace tree = LiveUiWorkspace.scratch(incoming);
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (e.getKey().equals(MANIFEST) || e.getKey().equals(ESBUILD)) continue;
                tree.write(e.getKey(), e.getValue());
            }
            File bin = new File(incoming, "bin");
            Files.createDirectory(bin.toPath());
            LiveUiWorkspace.ownerOnly(bin.toPath(), true);
            LiveUiWorkspace.writeFile(new File(incoming, ESBUILD).toPath(), esbuild, false, false);
            try {
                Files.setPosixFilePermissions(new File(incoming, ESBUILD).toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            } catch (Exception unsupported) {
                new File(incoming, ESBUILD).setExecutable(true, true);
            }
            LiveUiWorkspace.writeFile(new File(incoming, MANIFEST).toPath(), manifestBytes, false, false);
            File target = new File(kitsRoot, described.baseBuildId);
            return EvolveKit.publishTree(incoming, target, durable, placed -> open(placed, esbuildPins));
        } finally {
            EvolveKit.deleteTree(incoming);
        }
    }

    /** Baseline content of every file: key → bytes. */
    Map<String, byte[]> baselineFiles() throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        LiveUiWorkspace base = baseline();
        for (String key : files.keySet()) {
            byte[] data = base.read(key);
            if (data == null || !files.get(key).equals(HotPatchSigner.sha256Hex(data))) throw invalid("baseline " + key + " is damaged; install the kit again");
            out.put(key, data);
        }
        return out;
    }

    private static java.util.List<String> toList(JSONArray array) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int n = 0; n < array.length(); n++) out.add(array.getString(n));
        return out;
    }

    private static byte[] readBounded(InputStream in, long limit) throws IOException, HotPatchRejected {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > limit) throw invalid("entry larger than " + limit + " bytes");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static HotPatchRejected invalid(String why) { return new HotPatchRejected("LIVE_UI_KIT_INVALID", why); }
}
