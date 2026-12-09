package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro rule bundles ({@code <runtime>/haipro/bundles/*.json}): prompts, capability routes, triggers and policies,
 * hot-reloaded with read-copy-update.
 *
 * <p>Readers call {@link #current()}, a single volatile read of an immutable {@link Snapshot}, and keep that snapshot
 * for the whole request: a request that started before a reload finishes on the old rules, every request that starts
 * after the swap sees the new ones, and nobody ever sees half of each. The single writer (the watcher thread, or an
 * explicit {@code bundles/reload}) parses and validates <em>every</em> file into a new snapshot and publishes it with
 * one atomic reference store; if any file is invalid the whole reload is refused and the old snapshot stays (all or
 * nothing). Old snapshots are reclaimed by the garbage collector once their last reader is done, which is the grace
 * period RCU needs.
 *
 * <p>Change detection is a {@link WatchService} on the directory (inotify on Linux), plus a fingerprint poll as a
 * safety net (1 s, or 50 ms where no WatchService exists), so a saved bundle is live well under 100 ms. Writers
 * should write a temporary file and rename it; names starting with {@code .} or ending in {@code .tmp} are ignored,
 * and a torn write simply fails validation until the complete file lands. A rename into place arrives as
 * {@code ENTRY_CREATE} of a complete file and is reloaded at once; only an in-place {@code ENTRY_MODIFY} (a writer
 * that may still be writing) waits a short debounce, and events that touch only ignored names reload nothing.
 *
 * <p>Each file's parse result is cached under {@code (name, fileKey, size, mtime)}; a reload re-reads and
 * re-validates only files whose key changed or that a watch event named, and re-runs just the cheap cross-file
 * checks (route duplicates and chains) over the cached bundles. An explicit {@link #reload()} still re-reads
 * everything.
 *
 * <p>Only regular files are read, never through a symbolic link (checked without following links, then opened with
 * {@code NOFOLLOW_LINKS}), and never more than {@link #MAX_FILE_BYTES} + 1 bytes: a symlink to another file, a FIFO
 * or {@code /dev/zero} dropped into the directory is refused ({@code BUNDLE_NOT_REGULAR} / {@code BUNDLE_TOO_LARGE})
 * and the published snapshot stays. If the directory itself is replaced (renamed over), the watch is re-registered
 * on the new directory; the fingerprint includes file keys (inodes), so even an identical-looking replacement is seen.
 * Deny globs are matched by a linear wildcard matcher, never a backtracking regex.
 *
 * <p>Bundle file {@code <id>.json}:
 * <pre>{"schema":"haipro.bundle/1","id":"im-routes","kind":"route|trigger|policy|prompt","version":3,"body":{...}}</pre>
 * Bodies: {@code prompt} {text, locale?}; {@code route} {routes:[{capability, to}]} (one hop, no chains);
 * {@code trigger} {triggers:[{id, source, invoke:{capability, payload?}, match?}]}; {@code policy}
 * {deny?:[glob], maxPayloadBytes?}.
 */
final class RuleBundleRegistry {
    static final String SCHEMA = "haipro.bundle/1";
    static final Set<String> KINDS = Set.of("prompt", "route", "trigger", "policy");
    static final int MAX_FILES = 256;
    static final long MAX_FILE_BYTES = 512 * 1024;
    static final int MAX_PROMPT_CHARS = 32 * 1024;
    static final int DEFAULT_MAX_PAYLOAD = 256 * 1024;
    static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    static final Pattern CAPABILITY = Pattern.compile("[a-z][a-z0-9_]{0,31}(\\.[a-z][a-z0-9_-]{0,47}){1,4}");
    static final Pattern GLOB = Pattern.compile("[a-z0-9_.*-]{1,160}");

    /** One immutable, fully validated view of every bundle. */
    static final class Snapshot {
        final long revision;
        final long loadedAt;
        final String digest;
        final Map<String, JSONObject> bundles;      // id -> bundle (never mutated after publish)
        final Map<String, String> routes;           // capability -> capability
        final Map<String, String> prompts;          // id -> text
        final List<JSONObject> triggers;
        final List<String> deny;                    // validated globs (GLOB), matched by globMatches
        final int maxPayloadBytes;

        Snapshot(long revision, long loadedAt, String digest, Map<String, JSONObject> bundles, Map<String, String> routes,
                 Map<String, String> prompts, List<JSONObject> triggers, List<String> deny, int maxPayloadBytes) {
            this.revision = revision;
            this.loadedAt = loadedAt;
            this.digest = digest;
            this.bundles = Collections.unmodifiableMap(bundles);
            this.routes = Collections.unmodifiableMap(routes);
            this.prompts = Collections.unmodifiableMap(prompts);
            this.triggers = Collections.unmodifiableList(triggers);
            this.deny = Collections.unmodifiableList(deny);
            this.maxPayloadBytes = maxPayloadBytes;
        }

        static Snapshot empty() {
            return new Snapshot(0, 0, "", new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), new ArrayList<>(), new ArrayList<>(), DEFAULT_MAX_PAYLOAD);
        }

        /** The capability a route sends {@code capability} to (itself without a route). */
        String resolve(String capability) {
            String to = routes.get(capability);
            return to == null ? capability : to;
        }

        boolean denied(String capability) {
            for (String glob : deny) if (globMatches(glob, capability)) return true;
            return false;
        }
    }

    final File directory;
    private final LongSupplier clock;
    private final AtomicReference<Snapshot> current = new AtomicReference<>(Snapshot.empty());
    private final Object writer = new Object();
    private volatile String fingerprint = "";
    private volatile JSONObject lastError;
    private volatile long lastReloadMicros, reloads, rejected;
    private volatile boolean watching;
    private volatile Thread watcher;
    /** name -> last good parse of that file; touched only under {@link #writer}. */
    private final Map<String, Parsed> parsed = new TreeMap<>();
    private volatile long filesParsed, filesReused;

    /** One validated bundle file, valid while its {@link #key} still matches the file on disk. */
    private static final class Parsed {
        final String key;
        final JSONObject bundle;
        final byte[] sha; // SHA-256(name || raw bytes), folded into the snapshot digest

        Parsed(String key, JSONObject bundle, byte[] sha) { this.key = key; this.bundle = bundle; this.sha = sha; }
    }

    RuleBundleRegistry(File directory, LongSupplier clock) {
        this.directory = directory;
        this.clock = clock;
        if (!directory.isDirectory()) directory.mkdirs();
        HaiproStateFile.owner(directory, "rwx------");
    }

    /** The snapshot to use for one whole request (a single volatile read; never null). */
    Snapshot current() { return current.get(); }

    /** Re-reads the directory; returns {changed, revision, error?}. Refuses the whole set if any file is invalid. */
    JSONObject reload() throws Exception { return reload(true); }

    /**
     * {@code force} re-parses even when names, sizes and modification times look unchanged (a watch event, or an
     * explicit reload); the poll only re-parses on a fingerprint change. A re-parse that yields the same content
     * digest publishes nothing.
     */
    JSONObject reload(boolean force) throws Exception {
        return reload(force, force ? null : Collections.emptySet());
    }

    /**
     * {@code dirty} names files a watch event reported (their cached parse is dropped even if the attributes look the
     * same, e.g. an in-place rewrite within one mtime tick); null drops the whole cache. A forced reload with an empty
     * set re-checks the directory but trusts cached files whose {@code (name, fileKey, size, mtime)} is unchanged.
     */
    JSONObject reload(boolean force, Set<String> dirty) throws Exception {
        synchronized (writer) {
            long started = System.nanoTime();
            JSONObject result = new JSONObject();
            try {
                if (dirty == null) parsed.clear();
                else for (String name : dirty) parsed.remove(name);
                File[] files = bundleFiles();
                String print = fingerprint(files);
                if (!force && print.equals(fingerprint)) return result.put("changed", false).put("revision", current.get().revision);
                Snapshot next = parse(files, current.get().revision + 1);
                fingerprint = print;
                lastError = null;
                if (next.digest.equals(current.get().digest)) return result.put("changed", false).put("revision", current.get().revision);
                current.set(next); // the RCU publish: one atomic store
                reloads++;
                lastReloadMicros = (System.nanoTime() - started) / 1000;
                return result.put("changed", true).put("revision", next.revision).put("micros", lastReloadMicros);
            } catch (BundleException invalid) {
                rejected++;
                lastError = new JSONObject().put("code", invalid.code).put("file", invalid.file).put("at", clock.getAsLong());
                return result.put("changed", false).put("revision", current.get().revision).put("error", lastError);
            } catch (Exception failure) {
                rejected++;
                lastError = new JSONObject().put("code", "BUNDLE_READ_FAILED").put("file", "").put("at", clock.getAsLong());
                return result.put("changed", false).put("revision", current.get().revision).put("error", lastError);
            }
        }
    }

    private File[] bundleFiles() throws BundleException {
        File[] all = directory.listFiles((dir, name) -> name.endsWith(".json") && !name.startsWith("."));
        if (all == null) all = new File[0];
        if (all.length > MAX_FILES) throw new BundleException("BUNDLE_TOO_MANY", "");
        Arrays.sort(all);
        return all;
    }

    /** Attributes of the path itself (a symbolic link is reported as one, never followed); null if it is gone. */
    static BasicFileAttributes attributes(Path path) {
        try { return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException gone) { return null; }
    }

    private String fingerprint(File[] files) {
        StringBuilder b = new StringBuilder();
        BasicFileAttributes dir = attributes(directory.toPath());
        b.append("dir:").append(dir == null ? "-" : String.valueOf(dir.fileKey())).append('\n');
        for (File f : files) {
            BasicFileAttributes a = attributes(f.toPath());
            b.append(f.getName()).append(':');
            if (a == null) b.append('-');
            else b.append(cacheKey(a));
            b.append('\n');
        }
        return b.toString();
    }

    /** {@code size:mtime:fileKey:type}, mtime at the file system's full precision (not truncated to ms). */
    private static String cacheKey(BasicFileAttributes a) {
        return a.size() + ":" + a.lastModifiedTime().toInstant() + ":" + a.fileKey() + ":" + (a.isRegularFile() ? 'f' : 'x');
    }

    /**
     * Reads one bundle file: a regular file, not a symbolic link, at most {@link #MAX_FILE_BYTES}. The type is checked
     * without following links and the file is opened with {@code NOFOLLOW_LINKS} (a link swapped in between fails to
     * open); the read itself stops after {@code MAX_FILE_BYTES + 1} bytes, so a file that grows, or a device swapped
     * in, can never make the reader allocate more than that.
     */
    static byte[] readBounded(Path path, String name) throws BundleException {
        BasicFileAttributes a = attributes(path);
        if (a == null) throw new BundleException("BUNDLE_READ_FAILED", name);
        if (a.isSymbolicLink() || !a.isRegularFile()) throw new BundleException("BUNDLE_NOT_REGULAR", name);
        if (a.size() > MAX_FILE_BYTES) throw new BundleException("BUNDLE_TOO_LARGE", name);
        byte[] buf = new byte[(int) Math.min(MAX_FILE_BYTES + 1, Math.max(a.size(), 0) + 1)];
        int n = 0;
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                if (n == buf.length) {
                    if (buf.length > MAX_FILE_BYTES) throw new BundleException("BUNDLE_TOO_LARGE", name);
                    buf = Arrays.copyOf(buf, (int) Math.min(MAX_FILE_BYTES + 1, (long) buf.length * 2));
                }
                int r = in.read(buf, n, buf.length - n);
                if (r < 0) break;
                n += r;
            }
        } catch (BundleException tooLarge) {
            throw tooLarge;
        } catch (IOException unreadable) {
            throw new BundleException("BUNDLE_READ_FAILED", name);
        }
        BasicFileAttributes after = attributes(path);
        if (after == null || !Objects.equals(after.fileKey(), a.fileKey())) throw new BundleException("BUNDLE_READ_FAILED", name);
        return Arrays.copyOf(buf, n);
    }

    static final class BundleException extends Exception {
        final String code, file;
        BundleException(String code, String file) { super(code); this.code = code; this.file = file; }
    }

    private Snapshot parse(File[] files, long revision) throws Exception {
        Map<String, JSONObject> bundles = new TreeMap<>();
        Map<String, String> routes = new TreeMap<>();
        Map<String, String> routeFiles = new TreeMap<>();
        Map<String, String> prompts = new TreeMap<>();
        List<JSONObject> triggers = new ArrayList<>();
        List<String> deny = new ArrayList<>();
        int maxPayload = DEFAULT_MAX_PAYLOAD;
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        Map<String, Parsed> seen = new TreeMap<>();
        for (File f : files) {
            String name = f.getName();
            Parsed one = parseOne(f.toPath(), name);
            seen.put(name, one);
            JSONObject bundle = one.bundle;
            String id = bundle.getString("id");
            sha.update(one.sha);
            bundles.put(id, bundle);
            JSONObject body = bundle.getJSONObject("body");
            switch (bundle.getString("kind")) {
                case "prompt": prompts.put(id, body.getString("text")); break;
                case "route": {
                    JSONArray list = body.getJSONArray("routes");
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject r = list.getJSONObject(i);
                        String from = r.getString("capability");
                        if (routes.put(from, r.getString("to")) != null) throw new BundleException("BUNDLE_ROUTE_DUPLICATE", both(routeFiles.get(from), name));
                        routeFiles.put(from, name);
                    }
                    break;
                }
                case "trigger": {
                    JSONArray list = body.getJSONArray("triggers");
                    for (int i = 0; i < list.length(); i++) triggers.add(new JSONObject(list.getJSONObject(i).toString()).put("bundle", id));
                    break;
                }
                default: {
                    JSONArray globs = body.optJSONArray("deny");
                    for (int i = 0; globs != null && i < globs.length(); i++) deny.add(globs.getString(i));
                    if (body.has("maxPayloadBytes")) maxPayload = Math.min(maxPayload, body.getInt("maxPayloadBytes"));
                }
            }
        }
        for (Map.Entry<String, String> r : routes.entrySet()) {
            if (routes.containsKey(r.getValue())) throw new BundleException("BUNDLE_ROUTE_CHAIN", both(routeFiles.get(r.getKey()), routeFiles.get(r.getValue())));
        }
        StringBuilder hex = new StringBuilder();
        for (byte x : sha.digest()) hex.append(String.format("%02x", x));
        // Files that are gone leave the cache; only files of a fully valid set are kept (a refused set returns
        // above, and its valid files stay cached under their own keys for the next attempt).
        parsed.keySet().retainAll(seen.keySet());
        return new Snapshot(revision, clock.getAsLong(), hex.toString(), bundles, routes, prompts, triggers, deny, maxPayload);
    }

    /**
     * The validated bundle in {@code path}: the cached parse when the file's key is unchanged, otherwise a bounded
     * read + JSON parse + schema check. The key is taken before the read and must still match after it (readBounded
     * also re-checks the file key), so a file replaced mid-read is never cached under the old key.
     */
    private Parsed parseOne(Path path, String name) throws Exception {
        BasicFileAttributes before = attributes(path);
        String key = before == null ? null : cacheKey(before);
        Parsed cached = parsed.get(name);
        if (cached != null && key != null && cached.key.equals(key)) { filesReused++; return cached; }
        byte[] raw = readBounded(path, name);
        JSONObject bundle;
        try { bundle = new JSONObject(new String(raw, StandardCharsets.UTF_8)); }
        catch (Exception notJson) { throw new BundleException("BUNDLE_JSON_INVALID", name); }
        validate(bundle, name);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(name.getBytes(StandardCharsets.UTF_8));
        sha.update(new byte[] {0});
        sha.update(raw);
        Parsed fresh = new Parsed(key, bundle, sha.digest());
        filesParsed++;
        BasicFileAttributes after = attributes(path);
        if (key != null && after != null && key.equals(cacheKey(after))) parsed.put(name, fresh);
        else parsed.remove(name);
        return fresh;
    }

    /** A conflict between two files names both ("a.json,b.json"). */
    private static String both(String first, String second) { return first.equals(second) ? first : first + "," + second; }

    /** The characters a {@code *} may stand for (everything a capability is made of). */
    static boolean starClass(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
    }

    /**
     * Whether {@code text} matches {@code glob} ({@code *} = any run of {@link #starClass} characters, everything else
     * literal), with the classic two-pointer matcher: it only ever backtracks to the most recent star, so it runs in
     * O(|glob| x |text|) at worst, never exponentially like a backtracking regex with many stars.
     */
    static boolean globMatches(String glob, String text) {
        int g = 0, t = 0, star = -1, mark = 0;
        while (t < text.length()) {
            if (g < glob.length() && glob.charAt(g) == '*') {
                star = g++;
                mark = t;
            } else if (g < glob.length() && glob.charAt(g) == text.charAt(t)) {
                g++;
                t++;
            } else if (star >= 0 && starClass(text.charAt(mark))) {
                // Let the last star swallow one more character and retry after it. (An earlier star could not
                // do better: it would have to swallow the same character.)
                g = star + 1;
                t = ++mark;
            } else {
                return false;
            }
        }
        while (g < glob.length() && glob.charAt(g) == '*') g++;
        return g == glob.length();
    }

    private static void only(JSONObject o, Set<String> allowed, String file) throws Exception {
        for (Iterator<String> it = o.keys(); it.hasNext(); ) if (!allowed.contains(it.next())) throw new BundleException("BUNDLE_FIELD_UNKNOWN", file);
    }

    private static String capability(Object value, String file) throws Exception {
        if (!(value instanceof String) || !CAPABILITY.matcher((String) value).matches()) throw new BundleException("BUNDLE_CAPABILITY_INVALID", file);
        return (String) value;
    }

    /** Schema check for one bundle; the file name must be {@code <id>.json}. */
    static void validate(JSONObject b, String file) throws Exception {
        only(b, Set.of("schema", "id", "kind", "version", "body", "description"), file);
        if (!SCHEMA.equals(b.opt("schema"))) throw new BundleException("BUNDLE_SCHEMA_INVALID", file);
        Object id = b.opt("id");
        if (!(id instanceof String) || !ID.matcher((String) id).matches() || !file.equals(id + ".json")) throw new BundleException("BUNDLE_ID_INVALID", file);
        if (!(b.opt("kind") instanceof String) || !KINDS.contains(b.getString("kind"))) throw new BundleException("BUNDLE_KIND_INVALID", file);
        if (!(b.opt("version") instanceof Integer) || b.getInt("version") < 1) throw new BundleException("BUNDLE_VERSION_INVALID", file);
        if (b.has("description") && (!(b.opt("description") instanceof String) || b.getString("description").length() > 500)) throw new BundleException("BUNDLE_FIELD_INVALID", file);
        JSONObject body = b.optJSONObject("body");
        if (body == null) throw new BundleException("BUNDLE_BODY_INVALID", file);
        switch (b.getString("kind")) {
            case "prompt":
                only(body, Set.of("text", "locale"), file);
                if (!(body.opt("text") instanceof String) || body.getString("text").isEmpty() || body.getString("text").length() > MAX_PROMPT_CHARS)
                    throw new BundleException("BUNDLE_PROMPT_INVALID", file);
                if (body.has("locale") && !(body.opt("locale") instanceof String)) throw new BundleException("BUNDLE_PROMPT_INVALID", file);
                break;
            case "route": {
                only(body, Set.of("routes"), file);
                JSONArray routes = body.optJSONArray("routes");
                if (routes == null || routes.length() == 0 || routes.length() > 512) throw new BundleException("BUNDLE_ROUTES_INVALID", file);
                for (int i = 0; i < routes.length(); i++) {
                    JSONObject r = routes.optJSONObject(i);
                    if (r == null) throw new BundleException("BUNDLE_ROUTES_INVALID", file);
                    only(r, Set.of("capability", "to"), file);
                    String from = capability(r.opt("capability"), file), to = capability(r.opt("to"), file);
                    if (from.equals(to)) throw new BundleException("BUNDLE_ROUTE_CHAIN", file);
                }
                break;
            }
            case "trigger": {
                only(body, Set.of("triggers"), file);
                JSONArray triggers = body.optJSONArray("triggers");
                if (triggers == null || triggers.length() == 0 || triggers.length() > 512) throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                for (int i = 0; i < triggers.length(); i++) {
                    JSONObject t = triggers.optJSONObject(i);
                    if (t == null) throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                    only(t, Set.of("id", "source", "match", "invoke"), file);
                    if (!(t.opt("id") instanceof String) || !ID.matcher(t.getString("id")).matches()
                            || !(t.opt("source") instanceof String) || !ID.matcher(t.getString("source").replace('_', '-')).matches())
                        throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                    if (t.has("match") && t.optJSONObject("match") == null) throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                    JSONObject invoke = t.optJSONObject("invoke");
                    if (invoke == null) throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                    only(invoke, Set.of("capability", "payload"), file);
                    capability(invoke.opt("capability"), file);
                    if (invoke.has("payload") && invoke.optJSONObject("payload") == null) throw new BundleException("BUNDLE_TRIGGERS_INVALID", file);
                }
                break;
            }
            default: {
                only(body, Set.of("deny", "maxPayloadBytes"), file);
                JSONArray deny = body.optJSONArray("deny");
                if (body.has("deny") && (deny == null || deny.length() > 256)) throw new BundleException("BUNDLE_POLICY_INVALID", file);
                for (int i = 0; deny != null && i < deny.length(); i++) {
                    if (!(deny.opt(i) instanceof String) || !GLOB.matcher(deny.getString(i)).matches()) throw new BundleException("BUNDLE_POLICY_INVALID", file);
                }
                if (body.has("maxPayloadBytes") && (!(body.opt("maxPayloadBytes") instanceof Integer)
                        || body.getInt("maxPayloadBytes") < 1024 || body.getInt("maxPayloadBytes") > 4 * 1024 * 1024))
                    throw new BundleException("BUNDLE_POLICY_INVALID", file);
            }
        }
    }

    /** {@code bundles/status}. */
    JSONObject status() throws Exception {
        Snapshot s = current.get();
        JSONArray list = new JSONArray();
        for (JSONObject b : s.bundles.values()) {
            list.put(new JSONObject().put("id", b.getString("id")).put("kind", b.getString("kind")).put("version", b.getInt("version")));
        }
        JSONObject out = new JSONObject().put("schema", "haipro.bundles/1").put("revision", s.revision).put("digest", s.digest)
                .put("loadedAt", s.loadedAt).put("bundles", list).put("routes", new JSONObject(new LinkedHashMap<>(s.routes)))
                .put("triggers", s.triggers.size()).put("watching", watching).put("reloads", reloads).put("rejected", rejected)
                .put("lastReloadMicros", lastReloadMicros).put("filesParsed", filesParsed).put("filesReused", filesReused);
        if (lastError != null) out.put("lastError", lastError);
        return out;
    }

    /** Starts the watcher thread (idempotent); a failing watcher never touches the published snapshot. */
    synchronized void startWatching() {
        if (watcher != null) return;
        Thread t = new Thread(this::watchLoop, "haipro-bundles-watch");
        t.setDaemon(true);
        watcher = t;
        t.start();
    }

    synchronized void stopWatching() {
        Thread t = watcher;
        watcher = null;
        if (t != null) t.interrupt();
    }

    /** The directory's identity (inode); changes when the directory is replaced. Null while it is missing. */
    private Object directoryKey() {
        BasicFileAttributes a = attributes(directory.toPath());
        return a == null ? null : a.fileKey();
    }

    private static WatchKey register(Path dir, WatchService service) throws IOException {
        return dir.register(service, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
    }

    /** Bundle file names a watch drain touched, and whether it needs a full re-read or a debounce. */
    static final class WatchBatch {
        final Set<String> names = new java.util.TreeSet<>();
        boolean all, modified, other;

        void add(List<WatchEvent<?>> events) {
            for (WatchEvent<?> e : events) {
                if (e.kind() == StandardWatchEventKinds.OVERFLOW || !(e.context() instanceof Path)) { all = true; continue; }
                String name = ((Path) e.context()).getFileName().toString();
                if (!name.endsWith(".json") || name.startsWith(".")) { other = true; continue; } // temp / dot files
                names.add(name);
                if (e.kind() == StandardWatchEventKinds.ENTRY_MODIFY) modified = true;
            }
        }

        /** Whether this drain can change the published set (a temp file's own CREATE/MODIFY cannot). */
        boolean relevant() { return all || !names.isEmpty(); }
    }

    private void watchLoop() {
        Path dir = directory.toPath();
        WatchService service = null;
        WatchKey registered = null;
        Object registeredDir = null;
        try {
            service = FileSystems.getDefault().newWatchService();
            // A polling WatchService (macOS JDKs scan every few seconds) is slower than our own poll.
            if (service.getClass().getName().contains("Polling")) throw new IllegalStateException("polling watch service");
            registeredDir = directoryKey();
            registered = register(dir, service);
            watching = true;
        } catch (Exception unavailable) {
            watching = false;
            if (service != null) try { service.close(); } catch (Exception ignored) { }
            service = null;
        }
        try {
            while (watcher == Thread.currentThread()) {
                boolean event = false;
                WatchBatch batch = new WatchBatch();
                if (service != null) {
                    // While the watch is lost (directory replaced or gone) poll fast until it is back.
                    WatchKey key = service.poll(registered == null ? 50 : 1000, TimeUnit.MILLISECONDS);
                    if (key != null) {
                        batch.add(key.pollEvents());
                        // reset() is false once the key is invalid: the watched directory was deleted or renamed away.
                        if (!key.reset() && key == registered) { registered = null; batch.all = true; }
                        WatchKey more;
                        while ((more = service.poll()) != null) {
                            batch.add(more.pollEvents());
                            if (!more.reset() && more == registered) { registered = null; batch.all = true; }
                        }
                        // Only an in-place write may still be in progress: let a burst of MODIFYs land as one reload.
                        // A rename into place (CREATE of a complete file) or a delete reloads at once.
                        if (batch.modified) {
                            Thread.sleep(5);
                            while ((more = service.poll()) != null) {
                                batch.add(more.pollEvents());
                                if (!more.reset() && more == registered) { registered = null; batch.all = true; }
                            }
                        }
                        event = batch.relevant();
                    }
                    Object now = directoryKey();
                    if (registered != null && !Objects.equals(now, registeredDir)) {
                        // Same path, different directory (renamed over): the old watch sees nothing any more.
                        registered.cancel();
                        registered = null;
                    }
                    if (registered == null && now != null) {
                        try {
                            registered = register(dir, service);
                            registeredDir = now;
                            event = true; // whatever happened while unwatched is picked up by this reload
                            batch.all = true;
                        } catch (IOException notYet) {
                            registered = null;
                        }
                    }
                    watching = registered != null;
                } else {
                    Thread.sleep(50);
                }
                try { reload(event, event ? (batch.all ? null : batch.names) : Collections.emptySet()); }
                catch (Exception failure) { System.err.println("HaiPro bundles: reload failed: " + failure.getClass().getSimpleName()); }
            }
        } catch (InterruptedException | ClosedWatchServiceException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            watching = false;
            if (service != null) try { service.close(); } catch (Exception ignored) { }
        }
    }
}
