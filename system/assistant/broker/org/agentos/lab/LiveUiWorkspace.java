// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A tree of editable live-UI sources ({@code liveui/*}, {@link LiveUiActions}): the phone's working copy, or a
 * kit's read-only baseline. Path keys are project-relative ({@code src/livehome/LiveHomeRoot.tsx},
 * {@code src/components/AgentChatScreen.tsx}) and confined to {@link #ROOTS}, the whole React Native source tree of
 * TakuAgent; this class is the only place that turns one into a file.
 *
 * <p>A path key is refused unless every segment is a plain name ({@link #SEGMENT}: no {@code .}/{@code ..}, no
 * hidden file, no separator or control character), it starts with one of {@link #ROOTS}, ends in one of
 * {@link #EDITABLE_EXTENSIONS}, has no {@link #EXCLUDED_SEGMENTS} directory ({@code node_modules}, native
 * {@code android}/{@code ios} folders, tests, screenshot harnesses) and is not a test file ({@link #TEST_FILE}). On
 * disk nothing is followed: every directory from the tree root down to the file must be a real directory and the
 * file a regular file (a symbolic link anywhere is {@code LIVE_UI_SYMLINK}), and a write lands through a fresh
 * {@code CREATE_NEW|NOFOLLOW_LINKS} temporary file renamed over the target. Only the broker (root) writes under
 * {@code /data/haipro/evolve}; the checks keep a confused or hostile caller of the {@code haipro} op from reaching
 * any other file, and keep a link planted by anything else from being followed.
 *
 * <p>{@code build-liveui-kit.cjs} ({@code ROOTS}, {@code isEditable}) applies the same rules when it builds a kit.
 */
final class LiveUiWorkspace {
    /** The whole first-party source tree (until 2026-12 only src/livehome/, src/liveapps/, src/liveshell/). */
    static final List<String> ROOTS = List.of("src/");
    static final List<String> EDITABLE_EXTENSIONS = List.of(".ts", ".tsx", ".js", ".jsx", ".json");
    static final int MAX_FILE_BYTES = 512 * 1024;
    static final int MAX_FILES = 2_000;
    static final int MAX_PATH_CHARS = 240;
    /** Directories never edited from the phone: dependencies, native projects, tests and screenshot harnesses. */
    static final Set<String> EXCLUDED_SEGMENTS = Set.of("node_modules", "android", "ios", "__tests__", "__mocks__", "__fixtures__", "shots");
    /** Test files ({@code x.test.ts}, {@code x.spec.tsx}) are not part of the app. */
    static final Pattern TEST_FILE = Pattern.compile(".*\\.(test|spec)\\.[cm]?[jt]sx?$");
    static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_@+-][A-Za-z0-9._@+-]{0,119}");

    final File dir;

    private final boolean durable;

    LiveUiWorkspace(File dir) { this(dir, true); }
    private LiveUiWorkspace(File dir, boolean durable) { this.dir = dir; this.durable = durable; }

    /** Never a published root. Its owner either deletes the scratch tree or seals it as one unit. */
    static LiveUiWorkspace scratch(File dir) { return new LiveUiWorkspace(dir, false); }

    // ------------------------------------------------------------------------------------------------ path keys

    /**
     * The path key, unchanged, when it is an editable file under {@link #ROOTS}; else {@code LIVE_UI_PATH_INVALID},
     * {@code LIVE_UI_PATH_OUTSIDE} (not under {@code src/}) or {@code LIVE_UI_PATH_EXCLUDED} (a test, a native folder…).
     */
    static String checkPath(String key) throws HotPatchRejected {
        if (key == null || key.isEmpty()) throw invalid("path is required");
        if (key.length() > MAX_PATH_CHARS) throw invalid("path is longer than " + MAX_PATH_CHARS + " characters");
        if (key.startsWith("/")) throw invalid("path must be project-relative (src/…), not absolute: " + key);
        String[] segments = key.split("/", -1);
        for (String segment : segments) {
            if (segment.equals("..") || segment.equals(".")) throw invalid("'.' and '..' are not allowed: " + key);
            if (!SEGMENT.matcher(segment).matches()) throw invalid("'" + printable(segment) + "' is not a plain file or directory name in " + printable(key));
        }
        if (!underRoots(key)) throw new HotPatchRejected("LIVE_UI_PATH_OUTSIDE", key + " is outside " + String.join(", ", ROOTS));
        if (!editable(key)) throw invalid(key + " is not one of " + String.join(" ", EDITABLE_EXTENSIONS));
        for (String segment : segments) {
            if (EXCLUDED_SEGMENTS.contains(segment)) throw new HotPatchRejected("LIVE_UI_PATH_EXCLUDED", key + ": '" + segment + "/' is not app source (" + String.join(", ", new java.util.TreeSet<>(EXCLUDED_SEGMENTS)) + ")");
        }
        if (TEST_FILE.matcher(key).matches()) throw new HotPatchRejected("LIVE_UI_PATH_EXCLUDED", key + " is a test file, not app source");
        return key;
    }

    /** True when {@link #checkPath} accepts the key (no exception: for filtering overlay keys and imports). */
    static boolean isSourceKey(String key) {
        try {
            checkPath(key);
            return true;
        } catch (HotPatchRejected notSource) {
            return false;
        }
    }

    /** A directory prefix for {@code liveui/list}: empty, or a root or a directory under one. */
    static String checkPrefix(String prefix) throws HotPatchRejected {
        if (prefix == null || prefix.isEmpty()) return "";
        String trimmed = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        if (trimmed.isEmpty() || trimmed.startsWith("/")) throw invalid("prefix must be project-relative: " + prefix);
        for (String segment : trimmed.split("/", -1)) {
            if (segment.equals("..") || segment.equals(".") || !SEGMENT.matcher(segment).matches()) throw invalid("bad prefix " + printable(prefix));
            if (EXCLUDED_SEGMENTS.contains(segment)) throw new HotPatchRejected("LIVE_UI_PATH_EXCLUDED", prefix + " is not app source");
        }
        String dirPrefix = trimmed + "/";
        boolean ok = false;
        for (String root : ROOTS) ok |= dirPrefix.startsWith(root) || root.startsWith(dirPrefix);
        if (!ok) throw new HotPatchRejected("LIVE_UI_PATH_OUTSIDE", prefix + " is outside " + String.join(", ", ROOTS));
        return dirPrefix;
    }

    static boolean underRoots(String key) {
        for (String root : ROOTS) if (key.startsWith(root) && key.length() > root.length()) return true;
        return false;
    }

    static boolean editable(String key) {
        for (String ext : EDITABLE_EXTENSIONS) if (key.endsWith(ext) && key.length() > ext.length()) return true;
        return false;
    }

    private static String printable(String text) {
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) out.append(c < 0x20 || c == 0x7f ? String.format("\\u%04x", (int) c) : String.valueOf(c));
        return out.toString();
    }

    private static HotPatchRejected invalid(String why) { return new HotPatchRejected("LIVE_UI_PATH_INVALID", why); }

    // ------------------------------------------------------------------------------------------------ files

    /** The file for a checked key; every component from {@link #dir} down must be a real directory (not a link). */
    File file(String key) throws Exception {
        checkPath(key);
        Path root = dir.toPath();
        refuseLink(root, "workspace root");
        Path at = root;
        String[] segments = key.split("/");
        for (int n = 0; n < segments.length; n++) {
            at = at.resolve(segments[n]);
            if (Files.isSymbolicLink(at)) throw new HotPatchRejected("LIVE_UI_SYMLINK", key + ": " + root.relativize(at) + " is a symbolic link; refused");
            if (n < segments.length - 1 && Files.exists(at, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) {
                throw new HotPatchRejected("LIVE_UI_PATH_INVALID", key + ": " + root.relativize(at) + " is not a directory");
            }
        }
        return at.toFile();
    }

    private static void refuseLink(Path path, String what) throws HotPatchRejected {
        if (Files.isSymbolicLink(path)) throw new HotPatchRejected("LIVE_UI_SYMLINK", what + " " + path + " is a symbolic link; refused");
    }

    /** The file's bytes, or null when there is no such file. */
    byte[] read(String key) throws Exception {
        File file = file(key);
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new HotPatchRejected("LIVE_UI_PATH_INVALID", key + " is not a regular file");
        if (Files.size(file.toPath()) > MAX_FILE_BYTES) throw new HotPatchRejected("LIVE_UI_FILE_TOO_LARGE", key);
        return Files.readAllBytes(file.toPath());
    }

    void write(String key, byte[] data) throws Exception {
        if (data.length > MAX_FILE_BYTES) throw new HotPatchRejected("LIVE_UI_FILE_TOO_LARGE", key + " is " + data.length + " bytes (max " + MAX_FILE_BYTES + ")");
        File file = file(key);
        Path target = file.toPath();
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new HotPatchRejected("LIVE_UI_PATH_INVALID", key + " is not a regular file");
        }
        mkdirs(target.getParent());
        writeFile(target, data, durable, durable);
    }

    /** True when the file was there. */
    boolean delete(String key) throws Exception {
        Path target = file(key).toPath();
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new HotPatchRejected("LIVE_UI_PATH_INVALID", key + " is not a regular file");
        Files.delete(target);
        if (durable) HotPatchSigner.syncDirectory(target.getParent());
        return true;
    }

    /** Each directory below {@link #dir} up to {@code parent}, created 0700 when missing; links refused. */
    private void mkdirs(Path parent) throws Exception {
        Path root = dir.toPath();
        Path at = root;
        for (Path part : root.relativize(parent)) {
            at = at.resolve(part.toString());
            if (Files.isSymbolicLink(at)) throw new HotPatchRejected("LIVE_UI_SYMLINK", root.relativize(at) + " is a symbolic link; refused");
            if (!Files.exists(at, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(at);
                ownerOnly(at, true);
                if (durable) HotPatchSigner.syncDirectory(at.getParent());
            } else if (!Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) {
                throw new HotPatchRejected("LIVE_UI_PATH_INVALID", root.relativize(at) + " is not a directory");
            }
        }
    }

    /** A fresh temporary file (never through a link), then an atomic rename over the target. */
    static void writeFile(Path target, byte[] data) throws IOException {
        writeFile(target, data, true, true);
    }

    static void writeFile(Path target, byte[] data, boolean sealFile, boolean sealParent) throws IOException {
        Path temp = target.resolveSibling("." + target.getFileName() + ".tmp-" + System.nanoTime());
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ownerOnly(temp, false);
                ByteBuffer bytes = ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) out.write(bytes);
                if (sealFile) out.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (sealParent) HotPatchSigner.syncDirectory(target.getParent());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void ownerOnly(Path path, boolean directory) {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
        } catch (Exception unsupported) {
            File f = path.toFile();
            f.setReadable(false, false); f.setWritable(false, false); f.setExecutable(false, false);
            f.setReadable(true, true); f.setWritable(true, true);
            if (directory) f.setExecutable(true, true);
        }
    }

    /**
     * Every editable file under {@link #ROOTS}: key → bytes, sorted. A symbolic link anywhere in the tree is
     * {@code LIVE_UI_SYMLINK} (nothing is followed); files that are not editable (an editor's backup, a test) and
     * {@link #EXCLUDED_SEGMENTS} directories are skipped.
     */
    Map<String, byte[]> snapshot() throws Exception {
        return collect("", true);
    }

    /** Ordered editable keys only. A search reads one matched directory's files one at a time. */
    Set<String> paths(String prefix) throws Exception {
        return collect(checkPrefix(prefix), false).keySet();
    }

    private Map<String, byte[]> collect(String prefix, boolean contents) throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        Path root = dir.toPath();
        refuseLink(root, "workspace root");
        for (String r : ROOTS) {
            if (!prefix.startsWith(r) && !r.startsWith(prefix)) continue;
            if (prefix.startsWith(r)) r = prefix;
            Path top = root;
            for (String part : r.substring(0, r.length() - 1).split("/")) {
                top = top.resolve(part);
                refuseLink(top, "directory");
            }
            if (Files.isDirectory(top, LinkOption.NOFOLLOW_LINKS)) walk(root, top, out, contents);
        }
        return out;
    }

    private void walk(Path root, Path directory, Map<String, byte[]> out, boolean contents) throws Exception {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                BasicFileAttributes attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                String key = root.relativize(entry).toString().replace(File.separatorChar, '/');
                if (attrs.isSymbolicLink()) throw new HotPatchRejected("LIVE_UI_SYMLINK", key + " is a symbolic link; refused");
                if (attrs.isDirectory()) {
                    if (!EXCLUDED_SEGMENTS.contains(entry.getFileName().toString())) walk(root, entry, out, contents);
                    continue;
                }
                if (!attrs.isRegularFile()) continue;
                try { checkPath(key); } catch (HotPatchRejected notEditable) { continue; }
                if (attrs.size() > MAX_FILE_BYTES) throw new HotPatchRejected("LIVE_UI_FILE_TOO_LARGE", key);
                if (out.size() >= MAX_FILES) throw new HotPatchRejected("LIVE_UI_TOO_MANY_FILES", "more than " + MAX_FILES + " files");
                out.put(key, contents ? Files.readAllBytes(entry) : null);
            }
        }
    }

    /** Replaces the whole tree with {@code files}: built beside it, then swapped in by rename. */
    static void replaceTree(File dir, Map<String, byte[]> files) throws Exception {
        File parent = dir.getParentFile();
        HotPatchSigner.ensureDirectory(parent.toPath());
        File incoming = new File(parent, "." + dir.getName() + ".incoming-" + System.nanoTime());
        try {
            Files.createDirectory(incoming.toPath());
            ownerOnly(incoming.toPath(), true);
            LiveUiWorkspace fresh = scratch(incoming);
            for (Map.Entry<String, byte[]> e : files.entrySet()) fresh.write(e.getKey(), e.getValue());
            EvolveKit.publishTree(incoming, dir, true, target -> {
                // An interrupted swap can leave a verified new tree beside a parked old one.
                // Validate its readability before discarding that backup.
                new LiveUiWorkspace(target).snapshot();
                return null;
            });
        } finally {
            EvolveKit.deleteTree(incoming);
        }
    }
}
