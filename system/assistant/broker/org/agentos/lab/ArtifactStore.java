package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Durable Artifact deliverables and controlled read-only file access ({@code artifacts/*} and {@code files/read}).
 *
 * <p>Long reports, plans, inventories and tables are written to {@code .md} (or other text) files under
 * {@code /data/local/agentos/artifacts/files/} and indexed in {@code /data/local/agentos/artifacts/index.json}
 * by {@code conversationId} and optional {@code projectId}, keeping the chat bubble short while the full
 * deliverable opens in a full-screen document viewer. Existing local or remote (Mac bridge) files can also
 * be marked as artifacts or previewed read-only through {@code files/read}.
 *
 * <p>Limits: single text file &le; 2 MiB ({@link #MAX_TEXT_BYTES}), single binary file &le; 10 MiB
 * ({@link #MAX_BINARY_BYTES}). Sensitive credential paths ({@code .env}, {@code *.pem}, {@code *.key},
 * {@code .claude*}, SSH/GPG keys, keychains, node secrets, etc.) are always refused on both raw and
 * canonicalized paths.
 */
final class ArtifactStore {
    static final int VERSION = 1;
    static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;
    static final int MAX_BINARY_BYTES = 10 * 1024 * 1024;
    static final int MAX_ARTIFACTS = 2000;
    static final int MAX_TITLE = 200;
    static final int MAX_SUMMARY = 1000;
    static final int MAX_PATH = 2048;
    static final int MAX_LIST_LIMIT = 200;
    static final int DEFAULT_LIST_LIMIT = 50;
    static final String REMOTE_FILE_READ_TASK = "files.read";

    static final Set<String> ACTIONS = Set.of(
            "artifacts/publish", "artifacts/mark", "artifacts/list", "artifacts/read", "files/read");

    private static final Pattern CONVERSATION_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern PROJECT_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern ARTIFACT_ID = Pattern.compile("art_[0-9a-f]{16,32}");
    private static final Pattern NODE_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    private static final Pattern MIME_TYPE = Pattern.compile("[a-z0-9][a-z0-9!#$&^_.+-]{0,63}/[a-z0-9][a-z0-9!#$&^_.+-]{0,63}");

    private static final Set<String> SENSITIVE_EXTENSIONS = Set.of(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx",
            ".keychain", ".keychain-db", ".mobileprovision", ".ppk", ".ovpn", ".secret");

    private static final Set<String> SENSITIVE_BASENAMES = Set.of(
            ".env", ".netrc", ".pgpass", ".npmrc", ".pypirc", ".htpasswd", ".git-credentials",
            ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zsh_history",
            ".bashrc", ".bash_profile", ".bash_login", ".bash_history", ".profile",
            "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys", "known_hosts",
            "credentials.json", "secrets.json", "secret.json", "token.json",
            "owner.token", "node.key", "tls.key", "bridge.secret", "node.secret", "haipro.secret",
            "remote-nodes.json", "shadow", "sudoers", "master.passwd");

    private static final Map<String, String> EXTENSION_MIME = Map.ofEntries(
            Map.entry(".md", "text/markdown"),
            Map.entry(".markdown", "text/markdown"),
            Map.entry(".txt", "text/plain"),
            Map.entry(".log", "text/plain"),
            Map.entry(".csv", "text/csv"),
            Map.entry(".tsv", "text/tab-separated-values"),
            Map.entry(".json", "application/json"),
            Map.entry(".jsonl", "application/x-ndjson"),
            Map.entry(".yaml", "text/yaml"),
            Map.entry(".yml", "text/yaml"),
            Map.entry(".toml", "text/plain"),
            Map.entry(".xml", "application/xml"),
            Map.entry(".html", "text/html"),
            Map.entry(".htm", "text/html"),
            Map.entry(".css", "text/css"),
            Map.entry(".js", "text/javascript"),
            Map.entry(".mjs", "text/javascript"),
            Map.entry(".ts", "text/typescript"),
            Map.entry(".tsx", "text/typescript"),
            Map.entry(".jsx", "text/javascript"),
            Map.entry(".py", "text/x-python"),
            Map.entry(".java", "text/x-java"),
            Map.entry(".kt", "text/x-kotlin"),
            Map.entry(".kts", "text/x-kotlin"),
            Map.entry(".swift", "text/x-swift"),
            Map.entry(".go", "text/x-go"),
            Map.entry(".rs", "text/x-rust"),
            Map.entry(".c", "text/x-c"),
            Map.entry(".h", "text/x-c"),
            Map.entry(".cpp", "text/x-c++"),
            Map.entry(".sh", "text/x-shellscript"),
            Map.entry(".zsh", "text/x-shellscript"),
            Map.entry(".sql", "text/x-sql"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".gif", "image/gif"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".pdf", "application/pdf"),
            Map.entry(".zip", "application/zip"),
            Map.entry(".gz", "application/gzip"));

    private static final Map<String, String> MIME_EXTENSION = Map.of(
            "text/markdown", ".md",
            "text/plain", ".txt",
            "application/json", ".json",
            "text/csv", ".csv",
            "text/html", ".html",
            "text/yaml", ".yaml",
            "application/xml", ".xml");

    private final File rootDir;
    private final File filesDir;
    private final HaiproStateFile stateFile;
    private final RemoteNodeBridge remote;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private JSONObject state;

    ArtifactStore(File rootDir, RemoteNodeBridge remote, LongSupplier clock) throws Exception {
        this.rootDir = rootDir;
        this.filesDir = new File(rootDir, "files");
        this.remote = remote;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.stateFile = new HaiproStateFile(rootDir, "index", VERSION);
        if (!filesDir.isDirectory() && !filesDir.mkdirs()) throw new IOException("ARTIFACTS_UNAVAILABLE");
        HaiproStateFile.owner(filesDir, "rwx------");
        JSONObject loaded = stateFile.load();
        if (loaded == null) {
            state = new JSONObject().put("version", VERSION).put("artifacts", new JSONObject());
        } else {
            if (loaded.optInt("version") != VERSION) throw new IllegalStateException("ARTIFACT_STORE_UNSUPPORTED_VERSION");
            if (loaded.optJSONObject("artifacts") == null) loaded.put("artifacts", new JSONObject());
            state = loaded;
        }
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "artifacts/publish":
            case "artifacts/mark":
                return publish(spec);
            case "artifacts/list":
                return list(spec);
            case "artifacts/read":
                return readArtifact(spec);
            case "files/read":
                return readFile(spec);
            default:
                throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    /**
     * {@code artifacts/publish} (alias {@code artifacts/mark}): writes {@code content} into a managed file
     * under {@code <rootDir>/files/} or references an existing local/remote {@code path}, then records it in
     * the durable index.
     */
    synchronized JSONObject publish(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of(
                "conversationId", "projectId", "title", "summary", "path", "content", "mimeType", "nodeId"));
        String conversationId = requirePattern(spec.opt("conversationId"), CONVERSATION_ID, "ARTIFACT_CONVERSATION_INVALID");
        String projectId = null;
        if (spec.has("projectId") && !spec.isNull("projectId")) {
            String rawProject = spec.opt("projectId") instanceof String s ? s.trim() : null;
            if (rawProject == null) throw new IllegalArgumentException("ARTIFACT_PROJECT_INVALID");
            if (!rawProject.isEmpty()) {
                if (!PROJECT_ID.matcher(rawProject).matches()) throw new IllegalArgumentException("ARTIFACT_PROJECT_INVALID");
                projectId = rawProject;
            }
        }
        String title = requireText(spec.opt("title"), MAX_TITLE, true, "ARTIFACT_TITLE_INVALID");
        String summary = "";
        if (spec.has("summary") && !spec.isNull("summary")) {
            if (!(spec.opt("summary") instanceof String rawSummary)) throw new IllegalArgumentException("ARTIFACT_SUMMARY_INVALID");
            summary = rawSummary.trim();
            if (summary.length() > MAX_SUMMARY) throw new IllegalArgumentException("ARTIFACT_SUMMARY_INVALID");
        }
        String nodeId = "";
        if (spec.has("nodeId") && !spec.isNull("nodeId")) {
            String rawNode = spec.opt("nodeId") instanceof String s ? s.trim() : null;
            if (rawNode == null) throw new IllegalArgumentException("ARTIFACT_NODE_INVALID");
            if (!rawNode.isEmpty()) {
                if (!NODE_ID.matcher(rawNode).matches()) throw new IllegalArgumentException("ARTIFACT_NODE_INVALID");
                nodeId = rawNode;
            }
        }
        boolean hasContent = spec.has("content") && !spec.isNull("content");
        boolean hasPath = spec.has("path") && !spec.isNull("path") && !String.valueOf(spec.opt("path")).trim().isEmpty();
        if (!hasContent && !hasPath) throw new IllegalArgumentException("ARTIFACT_CONTENT_OR_PATH_REQUIRED");

        String explicitMime = "";
        if (spec.has("mimeType") && !spec.isNull("mimeType")) {
            if (!(spec.opt("mimeType") instanceof String m)) throw new IllegalArgumentException("ARTIFACT_MIME_INVALID");
            explicitMime = m.trim().toLowerCase(Locale.ROOT);
            if (!explicitMime.isEmpty() && !MIME_TYPE.matcher(explicitMime).matches())
                throw new IllegalArgumentException("ARTIFACT_MIME_INVALID");
        }

        if (state.getJSONObject("artifacts").length() >= MAX_ARTIFACTS)
            throw new IllegalStateException("ARTIFACT_STORE_FULL");

        String artifactId = nextId();
        long now = clock.getAsLong();
        String storedPath;
        String mimeType;
        long sizeBytes;

        if (hasContent) {
            if (!nodeId.isEmpty()) throw new IllegalArgumentException("ARTIFACT_NODE_NOT_ALLOWED_WITH_CONTENT");
            if (!(spec.opt("content") instanceof String content)) throw new IllegalArgumentException("ARTIFACT_CONTENT_INVALID");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_TEXT_BYTES) throw new IllegalArgumentException("ARTIFACT_TOO_LARGE");
            String pathHint = hasPath && spec.opt("path") instanceof String p ? p.trim() : "";
            mimeType = !explicitMime.isEmpty() ? explicitMime : inferMimeType(pathHint, bytes, true);
            String ext = extensionFor(pathHint, mimeType);
            File target = new File(filesDir, artifactId + ext);
            writeOwnerFile(target, bytes);
            storedPath = target.getAbsolutePath();
            sizeBytes = bytes.length;
        } else {
            if (!(spec.opt("path") instanceof String rawPath)) throw new IllegalArgumentException("ARTIFACT_PATH_INVALID");
            String trimmedPath = rawPath.trim();
            validatePathSyntax(trimmedPath);
            if (isSensitivePath(trimmedPath)) throw new SecurityException("FILE_PATH_FORBIDDEN");
            if (nodeId.isEmpty()) {
                try (OpenedSafeFile opened = openSafeLocalFile(trimmedPath)) {
                    long length = opened.sizeBytes;
                    byte[] sample = readFromChannel(opened.channel, (int) Math.min(length, 8192L));
                    String name = opened.canonicalPath.getFileName() == null ? "" : opened.canonicalPath.getFileName().toString();
                    mimeType = !explicitMime.isEmpty() ? explicitMime : inferMimeType(name, sample, false);
                    boolean binary = isBinaryMime(mimeType, sample);
                    long limit = binary ? MAX_BINARY_BYTES : MAX_TEXT_BYTES;
                    if (length > limit) throw new IllegalArgumentException("ARTIFACT_TOO_LARGE");
                    storedPath = opened.canonicalPath.toString();
                    sizeBytes = length;
                }
            } else {
                storedPath = trimmedPath;
                mimeType = !explicitMime.isEmpty() ? explicitMime : inferMimeType(trimmedPath, null, false);
                sizeBytes = 0L;
            }
        }

        JSONObject record = new JSONObject()
                .put("artifactId", artifactId)
                .put("conversationId", conversationId)
                .put("projectId", projectId == null ? JSONObject.NULL : projectId)
                .put("title", title)
                .put("summary", summary)
                .put("path", storedPath)
                .put("mimeType", mimeType)
                .put("sizeBytes", sizeBytes)
                .put("createdAt", now);
        if (!nodeId.isEmpty()) record.put("nodeId", nodeId);

        JSONObject next = new JSONObject(state.toString());
        next.getJSONObject("artifacts").put(artifactId, record);
        stateFile.save(next);
        state = next;
        return new JSONObject(record.toString());
    }

    /**
     * {@code artifacts/list}: returns artifacts filtered by {@code conversationId} and/or {@code projectId}
     * (or all artifacts when neither is provided), ordered newest first.
     */
    synchronized JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("conversationId", "projectId", "limit"));
        String conversationFilter = "";
        if (spec.has("conversationId") && !spec.isNull("conversationId")) {
            conversationFilter = requirePattern(spec.opt("conversationId"), CONVERSATION_ID, "ARTIFACT_CONVERSATION_INVALID");
        }
        String projectFilter = "";
        if (spec.has("projectId") && !spec.isNull("projectId")) {
            projectFilter = requirePattern(spec.opt("projectId"), PROJECT_ID, "ARTIFACT_PROJECT_INVALID");
        }
        int limit = DEFAULT_LIST_LIMIT;
        if (spec.has("limit")) {
            Object raw = spec.opt("limit");
            if (!(raw instanceof Number n) || n.doubleValue() != n.intValue()
                    || n.intValue() < 1 || n.intValue() > MAX_LIST_LIMIT)
                throw new IllegalArgumentException("ARTIFACT_LIMIT_INVALID");
            limit = n.intValue();
        }
        JSONObject artifacts = state.getJSONObject("artifacts");
        List<JSONObject> rows = new ArrayList<>();
        for (Iterator<String> it = artifacts.keys(); it.hasNext(); ) {
            JSONObject row = artifacts.getJSONObject(it.next());
            if (!conversationFilter.isEmpty() && !conversationFilter.equals(row.optString("conversationId"))) continue;
            if (!projectFilter.isEmpty() && !projectFilter.equals(row.optString("projectId"))) continue;
            rows.add(new JSONObject(row.toString()));
        }
        rows.sort(Comparator.<JSONObject>comparingLong(r -> r.optLong("createdAt"))
                .thenComparing(r -> r.optString("artifactId"))
                .reversed());
        int total = rows.size();
        boolean truncated = total > limit;
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(limit, total); i++) out.put(rows.get(i));
        return new JSONObject().put("artifacts", out).put("total", total).put("truncated", truncated);
    }

    /**
     * {@code artifacts/read}: reads an artifact by {@code artifactId} or a safe file directly by {@code path}
     * (optionally from a remote {@code nodeId}).
     */
    JSONObject readArtifact(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("artifactId", "path", "nodeId", "maxBytes"));
        boolean hasId = spec.has("artifactId") && !spec.isNull("artifactId") && !String.valueOf(spec.opt("artifactId")).trim().isEmpty();
        boolean hasPath = spec.has("path") && !spec.isNull("path") && !String.valueOf(spec.opt("path")).trim().isEmpty();
        if (!hasId && !hasPath) throw new IllegalArgumentException("ARTIFACT_ID_OR_PATH_REQUIRED");

        Integer maxBytes = parseOptionalMaxBytes(spec);
        if (hasId) {
            String id = requirePattern(spec.opt("artifactId"), ARTIFACT_ID, "ARTIFACT_ID_INVALID");
            JSONObject record;
            synchronized (this) {
                JSONObject found = state.getJSONObject("artifacts").optJSONObject(id);
                if (found == null) throw new IllegalArgumentException("ARTIFACT_NOT_FOUND");
                record = new JSONObject(found.toString());
            }
            String path = record.getString("path");
            String nodeId = record.optString("nodeId");
            JSONObject filePayload = nodeId.isEmpty()
                    ? readLocalFile(path, record.optString("mimeType"), maxBytes)
                    : readRemoteFile(nodeId, path, maxBytes);
            filePayload.put("artifactId", record.getString("artifactId"))
                    .put("conversationId", record.getString("conversationId"))
                    .put("projectId", record.isNull("projectId") ? JSONObject.NULL : record.optString("projectId"))
                    .put("title", record.getString("title"))
                    .put("summary", record.optString("summary"))
                    .put("createdAt", record.optLong("createdAt"));
            return filePayload;
        }
        JSONObject fileSpec = new JSONObject().put("path", spec.get("path"));
        if (spec.has("nodeId") && !spec.isNull("nodeId")) fileSpec.put("nodeId", spec.get("nodeId"));
        if (maxBytes != null) fileSpec.put("maxBytes", maxBytes);
        return readFile(fileSpec);
    }

    /**
     * {@code files/read}: controlled read-only file preview on this phone or forwarded to a remote Mac bridge
     * when {@code nodeId} is provided.
     */
    JSONObject readFile(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("path", "nodeId", "maxBytes"));
        if (!(spec.opt("path") instanceof String rawPath)) throw new IllegalArgumentException("FILE_PATH_INVALID");
        String path = rawPath.trim();
        validatePathSyntax(path);
        if (isSensitivePath(path)) throw new SecurityException("FILE_PATH_FORBIDDEN");
        Integer maxBytes = parseOptionalMaxBytes(spec);
        String nodeId = "";
        if (spec.has("nodeId") && !spec.isNull("nodeId")) {
            if (!(spec.opt("nodeId") instanceof String rawNode)) throw new IllegalArgumentException("FILE_NODE_INVALID");
            nodeId = rawNode.trim();
            if (!nodeId.isEmpty() && !NODE_ID.matcher(nodeId).matches()) throw new IllegalArgumentException("FILE_NODE_INVALID");
        }
        if (nodeId.isEmpty()) return readLocalFile(path, "", maxBytes);
        return readRemoteFile(nodeId, path, maxBytes);
    }

    private JSONObject readRemoteFile(String nodeId, String path, Integer maxBytes) throws Exception {
        if (remote == null) throw new IllegalStateException("REMOTE_UNAVAILABLE");
        JSONObject request = new JSONObject().put("path", path);
        if (maxBytes != null) request.put("maxBytes", maxBytes);
        JSONObject result = remote.call(nodeId, REMOTE_FILE_READ_TASK, request);
        String encoding = result.optString("encoding");
        if (!encoding.equals("utf-8") && !encoding.equals("base64"))
            throw new IllegalStateException("REMOTE_FILE_RESPONSE_INVALID");
        if (!(result.opt("content") instanceof String))
            throw new IllegalStateException("REMOTE_FILE_RESPONSE_INVALID");
        String returnedPath = result.optString("path", path);
        if (isSensitivePath(returnedPath)) throw new SecurityException("FILE_PATH_FORBIDDEN");
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("nodeId", nodeId)
                .put("path", returnedPath)
                .put("name", result.optString("name", new File(returnedPath).getName()))
                .put("mimeType", result.optString("mimeType", inferMimeType(returnedPath, null, false)))
                .put("sizeBytes", result.optLong("sizeBytes", 0L))
                .put("encoding", encoding)
                .put("content", result.getString("content"))
                .put("truncated", result.optBoolean("truncated", false));
        return out;
    }

    private JSONObject readLocalFile(String rawPath, String mimeHint, Integer maxBytes) throws Exception {
        try (OpenedSafeFile opened = openSafeLocalFile(rawPath)) {
            long sizeBytes = opened.sizeBytes;
            byte[] sample = readFromChannel(opened.channel, (int) Math.min(sizeBytes, 8192L));
            String name = opened.canonicalPath.getFileName() == null ? "" : opened.canonicalPath.getFileName().toString();
            String mimeType = (mimeHint != null && !mimeHint.isEmpty()) ? mimeHint : inferMimeType(name, sample, false);
            boolean binary = isBinaryMime(mimeType, sample);
            int hardLimit = binary ? MAX_BINARY_BYTES : MAX_TEXT_BYTES;
            if (maxBytes != null && maxBytes > hardLimit) throw new IllegalArgumentException("FILE_MAX_BYTES_INVALID");
            if (maxBytes == null && sizeBytes > hardLimit) throw new IllegalArgumentException("FILE_TOO_LARGE");

            int readLimit = maxBytes != null ? Math.min(maxBytes, hardLimit) : hardLimit;
            boolean truncated = sizeBytes > readLimit;
            int toRead = (int) Math.min(sizeBytes, readLimit);
            byte[] bytes = toRead <= sample.length
                    ? Arrays.copyOf(sample, toRead)
                    : readRemainingFromChannel(opened.channel, sample, toRead);
            String encoding;
            String content;
            if (binary) {
                encoding = "base64";
                content = Base64.getEncoder().encodeToString(bytes);
            } else {
                encoding = "utf-8";
                content = decodeUtf8TrimmingIncompleteTail(bytes, truncated);
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("path", opened.canonicalPath.toString())
                    .put("name", name)
                    .put("mimeType", mimeType)
                    .put("sizeBytes", sizeBytes)
                    .put("encoding", encoding)
                    .put("content", content)
                    .put("truncated", truncated);
        }
    }

    /**
     * Rejects obvious credential, private-key, token and keychain paths. Checked on both raw and canonical
     * paths so symlinks or {@code ..} segments cannot bypass the fence.
     */
    static boolean isSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.indexOf('\0') >= 0) return true;
        String normalized = rawPath.replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.contains("//")) normalized = normalized.replace("//", "/");
        if (normalized.equals("/dev") || normalized.startsWith("/dev/")
                || normalized.equals("/proc") || normalized.startsWith("/proc/")
                || normalized.equals("/sys") || normalized.startsWith("/sys/")) return true;
        if (normalized.contains("/library/keychains/")
                || normalized.contains("/data/misc/keystore")
                || normalized.contains("/data/misc/keychain")
                || normalized.contains("/.config/haipro-connect")
                || normalized.contains("/.haipro-bridge")
                || normalized.contains("/.config/gh")
                || normalized.contains("/.docker/config.json")
                || normalized.contains("/.codex/auth.json")
                || normalized.contains("/haipro/connect/")
                || normalized.contains("/haipro/remote-nodes.json")) return true;

        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty()) continue;
            if (seg.equals(".ssh") || seg.equals(".gnupg") || seg.equals(".aws") || seg.equals(".kube")
                    || seg.equals(".t3") || seg.equals(".haipro-bridge") || seg.equals(".haipro-connect")) return true;
            if (seg.equals(".claude") || seg.startsWith(".claude")) return true;
            if (seg.equals(".env") || seg.startsWith(".env.") || seg.endsWith(".env")) return true;
            if (SENSITIVE_BASENAMES.contains(seg)) return true;
            if (seg.startsWith("id_rsa") || seg.startsWith("id_ed25519") || seg.startsWith("id_ecdsa") || seg.startsWith("id_dsa"))
                return true;
            for (String ext : SENSITIVE_EXTENSIONS) {
                if (seg.endsWith(ext)) return true;
            }
        }
        return false;
    }

    private static final class OpenedSafeFile implements AutoCloseable {
        final Path canonicalPath;
        final SeekableByteChannel channel;
        final long sizeBytes;

        OpenedSafeFile(Path canonicalPath, SeekableByteChannel channel, long sizeBytes) {
            this.canonicalPath = canonicalPath;
            this.channel = channel;
            this.sizeBytes = sizeBytes;
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    private static OpenedSafeFile openSafeLocalFile(String rawPath) throws Exception {
        if (!rawPath.startsWith("/")) throw new IllegalArgumentException("FILE_PATH_INVALID");
        Path raw = Path.of(rawPath);
        Path canonical;
        try {
            canonical = raw.toRealPath();
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("FILE_NOT_FOUND");
        } catch (AccessDeniedException e) {
            throw new SecurityException("FILE_NOT_READABLE");
        }
        if (isSensitivePath(canonical.toString())) throw new SecurityException("FILE_PATH_FORBIDDEN");
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(canonical, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("FILE_NOT_FOUND");
        } catch (AccessDeniedException e) {
            throw new SecurityException("FILE_NOT_READABLE");
        }
        if (attrs.isSymbolicLink()) throw new SecurityException("FILE_PATH_FORBIDDEN");
        if (!attrs.isRegularFile()) throw new IllegalArgumentException("FILE_NOT_REGULAR");
        SeekableByteChannel channel;
        try {
            channel = Files.newByteChannel(canonical, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("FILE_NOT_FOUND");
        } catch (AccessDeniedException e) {
            throw new SecurityException("FILE_NOT_READABLE");
        } catch (IOException e) {
            throw new SecurityException("FILE_PATH_FORBIDDEN");
        }
        try {
            BasicFileAttributes postAttrs = Files.readAttributes(canonical, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (postAttrs.isSymbolicLink() || !postAttrs.isRegularFile()) {
                throw new SecurityException("FILE_PATH_FORBIDDEN");
            }
            if (attrs.fileKey() != null && postAttrs.fileKey() != null && !attrs.fileKey().equals(postAttrs.fileKey())) {
                throw new SecurityException("FILE_PATH_FORBIDDEN");
            }
            Path recheck = canonical.toRealPath();
            if (isSensitivePath(recheck.toString())) {
                throw new SecurityException("FILE_PATH_FORBIDDEN");
            }
            return new OpenedSafeFile(recheck, channel, channel.size());
        } catch (Exception e) {
            try {
                channel.close();
            } catch (IOException ignored) { }
            if (e instanceof NoSuchFileException) {
                throw new IllegalArgumentException("FILE_NOT_FOUND");
            }
            if (e instanceof AccessDeniedException) {
                throw new SecurityException("FILE_NOT_READABLE");
            }
            if (e instanceof IOException) {
                throw new SecurityException("FILE_PATH_FORBIDDEN");
            }
            throw e;
        }
    }

    private static void validatePathSyntax(String path) {
        if (path == null || path.isEmpty() || path.length() > MAX_PATH || path.indexOf('\0') >= 0)
            throw new IllegalArgumentException("FILE_PATH_INVALID");
    }

    private static Integer parseOptionalMaxBytes(JSONObject spec) {
        if (!spec.has("maxBytes") || spec.isNull("maxBytes")) return null;
        Object raw = spec.opt("maxBytes");
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < 1 || n.longValue() > MAX_BINARY_BYTES)
            throw new IllegalArgumentException("FILE_MAX_BYTES_INVALID");
        return (int) n.longValue();
    }

    private static String requirePattern(Object raw, Pattern pattern, String code) {
        if (!(raw instanceof String text)) throw new IllegalArgumentException(code);
        String trimmed = text.trim();
        if (!pattern.matcher(trimmed).matches()) throw new IllegalArgumentException(code);
        return trimmed;
    }

    private static String requireText(Object raw, int maxChars, boolean singleLine, String code) {
        if (!(raw instanceof String text)) throw new IllegalArgumentException(code);
        String trimmed = text.trim();
        if (singleLine) trimmed = trimmed.replaceAll("[\\r\\n]+", " ").trim();
        if (trimmed.isEmpty() || trimmed.length() > maxChars) throw new IllegalArgumentException(code);
        return trimmed;
    }

    private String nextId() {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        StringBuilder out = new StringBuilder("art_");
        for (byte b : nonce) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }

    private static String inferMimeType(String pathOrName, byte[] sample, boolean defaultMarkdown) {
        if (pathOrName != null && !pathOrName.isEmpty()) {
            String lower = new File(pathOrName).getName().toLowerCase(Locale.ROOT);
            int dot = lower.lastIndexOf('.');
            if (dot >= 0 && dot < lower.length() - 1) {
                String ext = lower.substring(dot);
                String mapped = EXTENSION_MIME.get(ext);
                if (mapped != null) return mapped;
            }
        }
        if (defaultMarkdown) return "text/markdown";
        if (sample != null && looksBinary(sample)) return "application/octet-stream";
        return "text/plain";
    }

    private static boolean isBinaryMime(String mimeType, byte[] sample) {
        if (mimeType == null || mimeType.isEmpty()) return sample != null && looksBinary(sample);
        if (mimeType.startsWith("text/")) return false;
        if (mimeType.equals("application/json") || mimeType.equals("application/x-ndjson")
                || mimeType.equals("application/xml") || mimeType.equals("image/svg+xml")) return false;
        return true;
    }

    private static boolean looksBinary(byte[] sample) {
        for (byte b : sample) {
            if (b == 0) return true;
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(sample));
            return false;
        } catch (CharacterCodingException invalid) {
            // Only flag as binary if invalid UTF-8 isn't just a cut multibyte char at the end of the 8 KiB probe.
            if (sample.length >= 8192) {
                for (int trim = 1; trim <= 3; trim++) {
                    try {
                        StandardCharsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(sample, 0, sample.length - trim));
                        return false;
                    } catch (CharacterCodingException ignored) { }
                }
            }
            return true;
        }
    }

    private static String extensionFor(String pathHint, String mimeType) {
        if (pathHint != null && !pathHint.isEmpty()) {
            String name = new File(pathHint).getName().toLowerCase(Locale.ROOT);
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1) {
                String ext = name.substring(dot);
                if (ext.matches("\\.[a-z0-9]{1,10}") && !SENSITIVE_EXTENSIONS.contains(ext) && !ext.equals(".env"))
                    return ext;
            }
        }
        return MIME_EXTENSION.getOrDefault(mimeType, ".md");
    }

    private static void writeOwnerFile(File target, byte[] bytes) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            HaiproStateFile.owner(tmp, "rw-------");
            out.write(bytes);
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("ARTIFACT_WRITE_FAILED");
        }
        HaiproStateFile.owner(target, "rw-------");
    }

    private static byte[] readFromChannel(SeekableByteChannel channel, int limit) throws IOException {
        if (limit <= 0) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 65_536));
        ByteBuffer buf = ByteBuffer.allocate(Math.min(limit, 8192));
        int remaining = limit;
        while (remaining > 0) {
            ((java.nio.Buffer) buf).clear();
            if (remaining < buf.capacity()) ((java.nio.Buffer) buf).limit(remaining);
            int n = channel.read(buf);
            if (n < 0) break;
            out.write(buf.array(), 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    private static byte[] readRemainingFromChannel(SeekableByteChannel channel, byte[] prefix, int totalLimit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(totalLimit, 65_536));
        out.write(prefix);
        int remaining = totalLimit - prefix.length;
        if (remaining > 0) {
            out.write(readFromChannel(channel, remaining));
        }
        return out.toByteArray();
    }

    private static String decodeUtf8TrimmingIncompleteTail(byte[] bytes, boolean truncated) {
        if (!truncated) return new String(bytes, StandardCharsets.UTF_8);
        int end = bytes.length;
        for (int trim = 0; trim <= Math.min(3, bytes.length); trim++) {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, 0, end - trim))
                        .toString();
            } catch (CharacterCodingException ignored) { }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
