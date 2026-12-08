package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host tests for HaiPro Artifacts & controlled read-only file access (`artifacts/*`, `files/read`). */
public final class HaiproArtifactsTest {
    private static final String HEX_DIGITS = "0123456789abcdef";
    private static final String SECRET = HEX_DIGITS + HEX_DIGITS;

    public static void main(String[] args) throws Exception {
        testPublishListReadAndPersistence();
        testLocalAndBinaryFileRead();
        testSensitivePathBlocking();
        testSizeLimitsAndTruncation();
        testRemoteFilesReadAndHaiproControlWiring();
        testT3PromptArtifactGuidance();
        System.out.println("HaiproArtifactsTest OK");
    }

    private static File safeTempDir(String prefix) throws Exception {
        String sysTmp = System.getProperty("java.io.tmpdir", "/tmp");
        if (ArtifactStore.isSensitivePath(sysTmp)) {
            return Files.createTempDirectory(Path.of("/tmp"), prefix).toFile();
        }
        return Files.createTempDirectory(prefix).toFile();
    }

    private static void testPublishListReadAndPersistence() throws Exception {
        File dir = safeTempDir("haipro-artifacts-test");
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        ArtifactStore store = new ArtifactStore(dir, null, now::get);

        // Publish Markdown content directly
        JSONObject first = store.control("artifacts/publish", new JSONObject()
                .put("conversationId", "conv-1")
                .put("projectId", "proj_0123456789abcdef")
                .put("title", "Q4 Architecture Review")
                .put("summary", "Three key recommendations for broker scaling.")
                .put("content", "# Q4 Architecture Review\n\n- Recommendation 1\n- Recommendation 2\n"));
        String firstId = first.getString("artifactId");
        check(firstId.startsWith("art_"), "artifactId prefix");
        check("conv-1".equals(first.getString("conversationId")), "conversationId");
        check("proj_0123456789abcdef".equals(first.getString("projectId")), "projectId");
        check("text/markdown".equals(first.getString("mimeType")), "default markdown mimeType");
        check(first.getString("path").endsWith(".md"), "stored as .md file");
        check(new File(first.getString("path")).isFile(), "managed file exists on disk");
        check(first.getLong("sizeBytes") > 0, "sizeBytes > 0");
        check(first.getLong("createdAt") == 1_700_000_000_000L, "createdAt");

        // Publish via alias `artifacts/mark` in a different conversation (no projectId)
        now.addAndGet(5000L);
        JSONObject second = store.control("artifacts/mark", new JSONObject()
                .put("conversationId", "conv-2")
                .put("title", "Daily Checklist")
                .put("content", "Item A\nItem B")
                .put("mimeType", "text/plain"));
        String secondId = second.getString("artifactId");
        check(second.isNull("projectId"), "projectId is null when omitted");
        check("text/plain".equals(second.getString("mimeType")), "explicit mimeType");
        check(second.getString("path").endsWith(".txt"), "stored as .txt file");

        // List global (newest first)
        JSONObject all = store.control("artifacts/list", new JSONObject());
        check(all.getInt("total") == 2 && !all.getBoolean("truncated"), "global total=2");
        JSONArray arr = all.getJSONArray("artifacts");
        check(arr.getJSONObject(0).getString("artifactId").equals(secondId), "newest first");
        check(arr.getJSONObject(1).getString("artifactId").equals(firstId), "older second");

        // Filter by conversationId
        JSONObject byConv = store.control("artifacts/list", new JSONObject().put("conversationId", "conv-1"));
        check(byConv.getInt("total") == 1 && byConv.getJSONArray("artifacts").getJSONObject(0).getString("artifactId").equals(firstId),
                "filter by conversationId");

        // Filter by projectId
        JSONObject byProj = store.control("artifacts/list", new JSONObject().put("projectId", "proj_0123456789abcdef"));
        check(byProj.getInt("total") == 1 && byProj.getJSONArray("artifacts").getJSONObject(0).getString("artifactId").equals(firstId),
                "filter by projectId");

        // Limit & truncated
        JSONObject limited = store.control("artifacts/list", new JSONObject().put("limit", 1));
        check(limited.getInt("total") == 2 && limited.getBoolean("truncated") && limited.getJSONArray("artifacts").length() == 1,
                "limit + truncated");

        // Read by artifactId
        JSONObject readFirst = store.control("artifacts/read", new JSONObject().put("artifactId", firstId));
        check(readFirst.getBoolean("ok"), "read ok");
        check("utf-8".equals(readFirst.getString("encoding")), "utf-8 encoding");
        check(readFirst.getString("content").contains("Recommendation 1"), "content matches");
        check("Q4 Architecture Review".equals(readFirst.getString("title")), "metadata returned on read");
        check(!readFirst.getBoolean("truncated"), "not truncated");

        // Reload from disk to verify persistence
        ArtifactStore reloaded = new ArtifactStore(dir, null, now::get);
        JSONObject reloadedList = reloaded.control("artifacts/list", new JSONObject());
        check(reloadedList.getInt("total") == 2, "persisted across reload");
    }

    private static void testLocalAndBinaryFileRead() throws Exception {
        File dir = safeTempDir("haipro-artifacts-bin");
        File workDir = safeTempDir("haipro-files-safe");
        ArtifactStore store = new ArtifactStore(dir, null, System::currentTimeMillis);

        // Local Markdown file referenced by path
        File mdFile = new File(workDir, "report.md");
        Files.writeString(mdFile.toPath(), "# Report\n\n你好世界\n", StandardCharsets.UTF_8);

        JSONObject marked = store.control("artifacts/publish", new JSONObject()
                .put("conversationId", "conv-local")
                .put("title", "External Report")
                .put("path", mdFile.getAbsolutePath()));
        check("text/markdown".equals(marked.getString("mimeType")), "inferred text/markdown");
        JSONObject readByPath = store.control("artifacts/read", new JSONObject().put("path", mdFile.getAbsolutePath()));
        check("utf-8".equals(readByPath.getString("encoding")) && readByPath.getString("content").contains("你好世界"),
                "read local markdown by path");

        // Local PNG binary file
        File pngFile = new File(workDir, "chart.png");
        byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01, 0x02};
        Files.write(pngFile.toPath(), pngBytes);

        JSONObject readBin = store.control("files/read", new JSONObject().put("path", pngFile.getAbsolutePath()));
        check(readBin.getBoolean("ok"), "binary ok");
        check("image/png".equals(readBin.getString("mimeType")), "image/png mimeType");
        check("base64".equals(readBin.getString("encoding")), "base64 encoding");
        check(Base64.getEncoder().encodeToString(pngBytes).equals(readBin.getString("content")), "base64 matches");
        check(readBin.getLong("sizeBytes") == pngBytes.length, "binary sizeBytes");
    }

    private static void testSensitivePathBlocking() throws Exception {
        File dir = safeTempDir("haipro-artifacts-sec");
        File workDir = safeTempDir("haipro-files-sec");
        ArtifactStore store = new ArtifactStore(dir, null, System::currentTimeMillis);

        String[] forbidden = new String[]{
                "/tmp/project/.env",
                "/tmp/project/.env.production",
                "/tmp/project/prod.env",
                "/tmp/certs/server.pem",
                "/tmp/certs/private.key",
                "/Users/haipro/.ssh/id_rsa",
                "/Users/haipro/.ssh/id_ed25519",
                "/Users/haipro/.claude/settings.json",
                "/Users/haipro/.claude.json",
                "/Users/haipro/.t3/userdata/statev2.sqlite",
                "/Users/haipro/.t3/config.json",
                "/Users/haipro/.zshrc",
                "/Users/haipro/.zprofile",
                "/Users/haipro/.zshenv",
                "/Users/haipro/.bashrc",
                "/Users/haipro/.bash_profile",
                "/Users/haipro/.bash_history",
                "/Users/haipro/.profile",
                "/Users/haipro/.haipro-bridge/secret",
                "/Users/haipro/.haipro-bridge/mac-mini.key",
                "/tmp/bridge.secret",
                "/tmp/custom.secret",
                "/Users/haipro/Library/Keychains/login.keychain-db",
                "/Users/haipro/.config/haipro-connect/node.key",
                "/Users/haipro/.config/haipro-connect/owner.token",
                "/data/local/agentos/runtime/haipro/remote-nodes.json",
                "/etc/shadow"
        };
        for (String path : forbidden) {
            check(ArtifactStore.isSensitivePath(path), "sensitive path detected: " + path);
            rejects("FILE_PATH_FORBIDDEN", () -> store.control("files/read", new JSONObject().put("path", path)));
            rejects("FILE_PATH_FORBIDDEN", () -> store.control("artifacts/read", new JSONObject().put("path", path)));
            rejects("FILE_PATH_FORBIDDEN", () -> store.control("artifacts/publish",
                    new JSONObject().put("conversationId", "conv-1").put("title", "bad").put("path", path)));
        }

        // Symlink pointing to a .env / .zshrc / .t3 file must also be blocked after canonicalization
        File secretEnv = new File(workDir, ".env");
        Files.writeString(secretEnv.toPath(), "API_KEY=secret\n", StandardCharsets.UTF_8);
        Path symlink = workDir.toPath().resolve("innocent.md");
        Files.createSymbolicLink(symlink, secretEnv.toPath());
        rejects("FILE_PATH_FORBIDDEN", () -> store.control("files/read", new JSONObject().put("path", symlink.toString())));

        File zshrc = new File(workDir, ".zshrc");
        Files.writeString(zshrc.toPath(), "export SECRET=1\n", StandardCharsets.UTF_8);
        Path rcLink = workDir.toPath().resolve("notes.txt");
        Files.createSymbolicLink(rcLink, zshrc.toPath());
        rejects("FILE_PATH_FORBIDDEN", () -> store.control("files/read", new JSONObject().put("path", rcLink.toString())));

        File t3Dir = new File(workDir, ".t3");
        check(t3Dir.mkdirs(), "create .t3 dir");
        File t3State = new File(t3Dir, "state.txt");
        Files.writeString(t3State.toPath(), "token=xyz\n", StandardCharsets.UTF_8);
        Path dirLink = workDir.toPath().resolve("proj-link");
        Files.createSymbolicLink(dirLink, t3Dir.toPath());
        rejects("FILE_PATH_FORBIDDEN", () -> store.control("files/read",
                new JSONObject().put("path", dirLink.resolve("state.txt").toString())));

        // Concurrent TOCTOU symlink race must never leak .env content
        Path raced = workDir.toPath().resolve("raced.txt");
        Files.writeString(raced, "PUBLIC_OK\n", StandardCharsets.UTF_8);
        AtomicBoolean stop = new AtomicBoolean(false);
        Thread flipper = new Thread(() -> {
            Path tmp = workDir.toPath().resolve(".flip.tmp");
            int i = 0;
            while (!stop.get()) {
                try {
                    Files.deleteIfExists(tmp);
                    if ((i++ & 1) == 0) {
                        Files.createSymbolicLink(tmp, secretEnv.toPath());
                    } else {
                        Files.writeString(tmp, "PUBLIC_OK\n", StandardCharsets.UTF_8);
                    }
                    Files.move(tmp, raced, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception ignored) { }
            }
        });
        flipper.setDaemon(true);
        flipper.start();
        try {
            for (int i = 0; i < 100; i++) {
                try {
                    JSONObject res = store.control("files/read", new JSONObject().put("path", raced.toString()));
                    String content = res.getString("content");
                    check(!content.contains("API_KEY=secret"), "TOCTOU leaked secret content");
                    check("PUBLIC_OK\n".equals(content), "unexpected raced content: " + content);
                } catch (Exception expected) {
                    String msg = expected.getMessage();
                    check("FILE_PATH_FORBIDDEN".equals(msg) || "FILE_NOT_FOUND".equals(msg),
                            "unexpected error during TOCTOU race: " + msg);
                }
            }
        } finally {
            stop.set(true);
            flipper.join(5000);
        }
    }

    private static void testSizeLimitsAndTruncation() throws Exception {
        File dir = safeTempDir("haipro-artifacts-size");
        File workDir = safeTempDir("haipro-files-size");
        ArtifactStore store = new ArtifactStore(dir, null, System::currentTimeMillis);

        // Text > 2 MiB rejected on publish
        String hugeText = "a".repeat(ArtifactStore.MAX_TEXT_BYTES + 1);
        rejects("ARTIFACT_TOO_LARGE", () -> store.control("artifacts/publish", new JSONObject()
                .put("conversationId", "conv-1").put("title", "Too Big").put("content", hugeText)));

        // Text file > 2 MiB rejected on files/read without maxBytes
        File bigTxt = new File(workDir, "big.txt");
        try (FileOutputStream out = new FileOutputStream(bigTxt)) {
            byte[] block = new byte[65_536];
            java.util.Arrays.fill(block, (byte) 'x');
            for (int written = 0; written <= ArtifactStore.MAX_TEXT_BYTES; written += block.length) {
                out.write(block);
            }
        }
        rejects("FILE_TOO_LARGE", () -> store.control("files/read", new JSONObject().put("path", bigTxt.getAbsolutePath())));

        // Explicit maxBytes truncates cleanly (including multibyte UTF-8)
        File utf8File = new File(workDir, "cn.md");
        Files.writeString(utf8File.toPath(), "你好世界测试", StandardCharsets.UTF_8); // 6 chars * 3 bytes = 18 bytes
        JSONObject truncated = store.control("files/read", new JSONObject()
                .put("path", utf8File.getAbsolutePath()).put("maxBytes", 7));
        check(truncated.getBoolean("truncated"), "truncated flag true");
        check("你好".equals(truncated.getString("content")), "clean UTF-8 boundary trim: " + truncated.getString("content"));
        check(truncated.getLong("sizeBytes") == 18L, "reports full sizeBytes");

        // Binary file > 10 MiB rejected
        File bigBin = new File(workDir, "big.bin");
        try (FileOutputStream out = new FileOutputStream(bigBin)) {
            byte[] block = new byte[1024 * 1024];
            block[0] = 0;
            for (int i = 0; i < 11; i++) out.write(block);
        }
        rejects("FILE_TOO_LARGE", () -> store.control("files/read", new JSONObject().put("path", bigBin.getAbsolutePath())));
    }

    private static void testRemoteFilesReadAndHaiproControlWiring() throws Exception {
        File dir = safeTempDir("haipro-artifacts-remote");
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        JSONObject nodeCfg = new JSONObject()
                .put("schema", RemoteNodeBridge.CONFIG_SCHEMA)
                .put("trustedHosts", new JSONArray().put("127.0.0.1"))
                .put("nodes", new JSONArray().put(new JSONObject()
                        .put("id", "mac-mini")
                        .put("url", "http://127.0.0.1:8787")
                        .put("secretEnv", "TEST_MAC_SECRET")
                        .put("tasks", new JSONArray().put("files.read"))));

        RemoteNodeBridge.Transport transport = (method, uri, headers, body) -> {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            check("files.read".equals(req.getString("task")), "forwarded task is files.read");
            String path = req.getJSONObject("input").getString("path");
            JSONObject payload = new JSONObject()
                    .put("node", "mac-mini")
                    .put("requestId", req.getString("taskId"))
                    .put("task", "files.read")
                    .put("result", new JSONObject()
                            .put("ok", true)
                            .put("path", path)
                            .put("name", "design.md")
                            .put("mimeType", "text/markdown")
                            .put("sizeBytes", 14)
                            .put("encoding", "utf-8")
                            .put("content", "# Remote Hello")
                            .put("truncated", false));
            String payloadText = payload.toString();
            String ts = Long.toString(now.get() / 1000L);
            String sig;
            try {
                sig = RemoteNodeBridge.signature(SECRET.getBytes(StandardCharsets.UTF_8), ts,
                        RemoteNodeBridge.RESPONSE_METHOD, RemoteNodeBridge.DISPATCH_PATH, payloadText.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new java.io.IOException(e);
            }
            JSONObject env = new JSONObject().put("accepted", true).put("taskId", req.getString("taskId"))
                    .put("result", new JSONObject().put("payload", payloadText).put("timestamp", ts).put("signature", sig));
            return new RemoteNodeBridge.Response(200, env.toString());
        };

        RemoteNodeBridge remote = new RemoteNodeBridge(() -> nodeCfg, Map.of("TEST_MAC_SECRET", SECRET)::get,
                new HaiproStateFile(dir, "remote", RemoteNodeBridge.VERSION), transport, now::get, null);
        WorkItemStore items = new WorkItemStore(new HaiproStateFile(dir, "workitems", WorkItemStore.VERSION), now::get);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote,
                (source, fields) -> new JSONObject());

        for (String action : new String[]{"artifacts/publish", "artifacts/mark", "artifacts/list", "artifacts/read", "files/read"}) {
            check(HaiproControl.ACTIONS.contains(action), "HaiproControl.ACTIONS contains " + action);
        }
        rejects("ARTIFACTS_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "artifacts/list")));

        control.attachArtifacts(new ArtifactStore(new File(dir, "artifacts"), remote, now::get));
        JSONObject remoteRead = control.control(new JSONObject()
                .put("action", "files/read")
                .put("nodeId", "mac-mini")
                .put("path", "/Users/haipro/docs/design.md"));
        check(remoteRead.getBoolean("ok"), "remote files/read ok");
        check("mac-mini".equals(remoteRead.getString("nodeId")), "remote nodeId");
        check("# Remote Hello".equals(remoteRead.getString("content")), "remote content");

        // Mark a remote path as an artifact, then read it by artifactId
        JSONObject markedRemote = control.control(new JSONObject()
                .put("action", "artifacts/publish")
                .put("conversationId", "conv-remote")
                .put("title", "Remote Design Doc")
                .put("nodeId", "mac-mini")
                .put("path", "/Users/haipro/docs/design.md"));
        JSONObject readMarkedRemote = control.control(new JSONObject()
                .put("action", "artifacts/read")
                .put("artifactId", markedRemote.getString("artifactId")));
        check("# Remote Hello".equals(readMarkedRemote.getString("content")), "remote artifact read content");
        check("Remote Design Doc".equals(readMarkedRemote.getString("title")), "remote artifact title");
    }

    private static void testT3PromptArtifactGuidance() {
        JSONObject personal = new JSONObject().put("note", "note").put("text", "Soul text");
        String composedPersonal = T3EngineManager.compose(personal, null, "", "帮我盘点所有项目");
        check(composedPersonal.contains("artifacts/publish"), "T3 personal context includes artifact delivery guidance");

        JSONObject project = new JSONObject().put("note", "proj").put("name", "Renma").put("projectId", "proj_0123456789abcdef");
        String composedProject = T3EngineManager.compose(null, project, "", "帮我做架构分析");
        check(composedProject.contains("artifacts/publish"), "T3 project context includes artifact delivery guidance");
        check("plain".equals(T3EngineManager.compose(null, null, "", "plain")), "plain prompt unchanged when no context");
    }

    interface Throwing { void run() throws Exception; }

    private static void rejects(String code, Throwing body) {
        try {
            body.run();
        } catch (Exception expected) {
            if (code.equals(expected.getMessage())) return;
            throw new AssertionError("Expected " + code + ", got " + expected.getClass().getSimpleName() + ": " + expected.getMessage());
        }
        throw new AssertionError("Expected " + code + ", but call succeeded");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
