// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.system.Os;
import android.system.StructStat;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Development image only. Fixed role, fixed files, no shell, server, token, URL or arbitrary argv. */
final class LiveAuthorModel implements Closeable {
    static final String NAME = "Qwen3-4B-Instruct-2507-Q4_K_M";
    static final String MODEL_SHA = "3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597";
    static final File ROOT = new File("/data/liveos-author");
    private static final File EXEC = new File(ROOT, "runner");
    private static final File MODEL = new File(ROOT, "model.gguf");
    private static final File CHECKER = new File(ROOT, "checker");
    static final boolean CHECK_TYPES = "1".equals(System.getProperty("haipro.liveui.checkTypes"));
    static final String CHECKER_SHA = "e9175708ef9cb5faf9bf8a1138bd13cc5b12cbf736273b0ddcd0a92b95cb1827";
    private static final String RUNNER_SHA = System.getProperty("haipro.liveui.runnerSha256", "");
    // Never execute a caller-selected binary. Built with the two pinned CPU configurations.
    private static final java.util.Set<String> APPROVED_RUNNERS = java.util.Set.of(
            "7218bb9ce3f46110f192286c08e44a6d07ee973b46d6c47e52cd99b61cb80aa7",
            "201e35b09531db38aa2bcfeb876037f7691c366433201e761d514ce4642740b3");
    private static final long TURN_LIMIT = TimeUnit.MINUTES.toNanos(10);
    private final long start = System.nanoTime();
    private final BooleanSupplier stop;
    private long nextCheck;
    private final Process process;
    private final BufferedReader output;
    private final OutputStream input;
    private static volatile boolean verified;

    static boolean available() {
        if (!"1".equals(System.getProperty("haipro.liveui.localAuthor")) || !APPROVED_RUNNERS.contains(RUNNER_SHA)) return false;
        try {
            return "1".equals(TaskBroker.command("/system/bin/getprop", "ro.kernel.qemu").trim())
                    && android.os.Process.myUid() == 0 && validDir() && valid(EXEC) && valid(MODEL)
                    && EXEC.canExecute() && MODEL.length() == 2497281120L;
        } catch (Exception unavailable) { return false; }
    }

    static JSONObject status(boolean enabled) throws Exception {
        return new JSONObject().put("enabled", enabled).put("verified", verified)
                .put("model", NAME).put("modelSha256", MODEL_SHA).put("runnerSha256", RUNNER_SHA)
                .put("callbackTestConfigured", LiveAuthorProbe.configured())
                .put("callbackProbeSha256", LiveAuthorProbe.SHA.matches("[0-9a-f]{64}") ? LiveAuthorProbe.SHA : JSONObject.NULL)
                .put("typeCheckEnabled", CHECK_TYPES).put("typeCheckSha256", CHECK_TYPES ? CHECKER_SHA : JSONObject.NULL);
    }

    private static boolean validDir() throws Exception {
        StructStat st = Os.lstat(ROOT.getAbsolutePath());
        return st.st_uid == 0 && (st.st_mode & 0077) == 0
                && Files.isDirectory(ROOT.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean valid(File f) throws Exception {
        StructStat st = Os.lstat(f.getAbsolutePath());
        return st.st_uid == 0 && (st.st_mode & 0222) == 0 && st.st_nlink == 1
                && Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private void verify(File f, String sha) throws Exception {
        verify(f,sha,this::poll);
    }

    private static void verify(File f, String sha, LiveAuthorTypes.Guard guard) throws Exception {
        if (!validDir() || !valid(f)) throw new IOException("LIVE_AUTHOR_FILE_UNSAFE");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[256 * 1024];
        try (InputStream in = Files.newInputStream(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            for (int n; (n = in.read(buf)) != -1;) {
                guard.check();
                digest.update(buf, 0, n);
            }
        }
        StringBuilder actual = new StringBuilder(64);
        for (byte b : digest.digest()) actual.append(Integer.toHexString(0x100 | (b & 255)).substring(1));
        if (!sha.contentEquals(actual)) throw new IOException("LIVE_AUTHOR_HASH_MISMATCH");
    }

    File typeChecker() throws Exception {
        if (!available()) throw new IOException("LIVE_AUTHOR_TYPE_UNAVAILABLE");
        return verifiedChecker(this::poll);
    }

    /** The native authoring tool can use the pinned checker without installing
     * any LLM or switching the user's current model or account. */
    static File verifiedChecker(LiveAuthorTypes.Guard guard) throws Exception {
        guard.check();
        if (!CHECK_TYPES || android.os.Process.myUid() != 0 || !CHECKER.canExecute()
                || !"1".equals(TaskBroker.command("/system/bin/getprop", "ro.kernel.qemu").trim()))
            throw new IOException("LIVE_AUTHOR_TYPE_UNAVAILABLE");
        verify(CHECKER, CHECKER_SHA,guard);
        return CHECKER;
    }

    LiveAuthorModel(BooleanSupplier stop) throws Exception {
        this.stop = stop;
        verified = false;
        if (!available()) throw new IOException("LIVE_AUTHOR_UNAVAILABLE");
        if (LiveAuthorProbe.configured() && (!CHECK_TYPES || !LiveAuthorProbe.SHA.matches("[a-f0-9]{64}")))
            throw new IOException("LIVE_AUTHOR_PROBE_CONFIGURATION");
        verify(EXEC, RUNNER_SHA);
        verify(MODEL, MODEL_SHA);
        verified = true;
        ProcessBuilder builder = new ProcessBuilder(EXEC.getPath(), "-m", MODEL.getPath(),
                "--ctx-size", "8192", "--threads", "5", "--jsonl").directory(ROOT);
        builder.environment().clear();
        process = builder.start();
        input = process.getOutputStream();
        output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        Thread drain = new Thread(() -> {
            try (InputStream err = process.getErrorStream()) {
                byte[] bytes = new byte[2048];
                while (err.read(bytes) >= 0) { /* never log inference or model diagnostics */ }
            } catch (IOException closed) { /* worker ended */ }
        }, "live-author-diagnostics");
        drain.setDaemon(true);
        drain.start();
    }

    void check() throws IOException {
        if (Thread.currentThread().isInterrupted() || stop.getAsBoolean()) throw new IOException("LIVE_AUTHOR_CANCELLED");
        if (System.nanoTime() - start > TURN_LIMIT) throw new IOException("LIVE_AUTHOR_TIMEOUT");
        nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    }

    private void poll() throws IOException {
        if (System.nanoTime() >= nextCheck || Thread.currentThread().isInterrupted()) check();
    }

    JSONObject predict(String prompt, String grammar, int tokens) throws Exception {
        check();
        byte[] request = new JSONObject().put("prompt", prompt).put("grammar", grammar)
                .put("max_tokens", tokens).put("temperature", 0).toString().getBytes(StandardCharsets.UTF_8);
        if (request.length > 96 * 1024) throw new IOException("LIVE_AUTHOR_CONTEXT_LIMIT");
        input.write(request);
        input.write('\n');
        input.flush();
        StringBuilder line = new StringBuilder();
        for (;;) {
            poll();
            if (!output.ready()) {
                if (!process.isAlive()) throw new IOException("LIVE_AUTHOR_PROCESS_EXIT");
                Thread.sleep(50);
                continue;
            }
            int b = output.read();
            if (b == -1) throw new IOException("LIVE_AUTHOR_PROCESS_EXIT");
            if (b == '\n') break;
            if (line.length() >= 96 * 1024) throw new IOException("LIVE_AUTHOR_BAD_RESPONSE");
            line.append((char)b);
        }
        JSONObject answer = new JSONObject(line.toString());
        if (!answer.optBoolean("ok")) {
            String code = answer.optString("error");
            throw new IOException("CONTEXT_LIMIT".equals(code) ? "LIVE_AUTHOR_CONTEXT_LIMIT" : "LIVE_AUTHOR_INFERENCE_FAILED");
        }
        return answer;
    }

    @Override public void close() {
        try { input.close(); } catch (Exception ignored) { }
        if (process.isAlive()) process.destroyForcibly();
        try { process.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { output.close(); } catch (Exception ignored) { }
    }
}
