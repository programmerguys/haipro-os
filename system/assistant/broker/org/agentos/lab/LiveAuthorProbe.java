// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Offline development AVD only. Code goes over stdin to a separate app,
 * never to a JS interpreter in the privileged author process. */
final class LiveAuthorProbe {
    private LiveAuthorProbe() {}
    static final String SHA = System.getProperty("haipro.liveui.probeSha256", "");
    private static final String URI = "content://org.agentos.liveprobe/";

    static boolean configured() { return !SHA.isEmpty(); }

    private static String verify(File dir) throws Exception {
        if (!SHA.matches("[a-f0-9]{64}")) throw unavailable();
        String pkg = BoundedCommand.run(dir, 5000, "/system/bin/cmd", "package", "path",
                "--user", "0", "org.agentos.liveprobe").trim();
        if (!pkg.matches("package:/data/app/(?:~~[a-zA-Z0-9_=+-]+/)?org[.]agentos[.]liveprobe-[a-zA-Z0-9_=+-]+/base\\.apk")) throw unavailable();
        File apk = new File(pkg.substring(8));
        if (!apk.isFile() || apk.length() > 16 * 1024 * 1024
                || !SHA.equals(HotPatchSigner.sha256Hex(Files.readAllBytes(apk.toPath())))) throw unavailable();
        return pkg;
    }

    static JSONObject run(File dir, byte[] input) throws Exception {
        if (input.length == 0 || input.length > 65536 || !LiveAuthorModel.CHECK_TYPES) throw unavailable();
        String original = verify(dir);
        String nonce = UUID.randomUUID().toString().replace("-", "");
        Process writer = new ProcessBuilder("/system/bin/content", "write", "--user", "0",
                "--uri", URI + "run/" + nonce).directory(dir)
                .redirectError(new File("/dev/null")).redirectOutput(new File("/dev/null")).start();
        try {
            FutureTask<Void> write = new FutureTask<>(() -> {
                try (var stream = writer.getOutputStream()) { stream.write(input); }
                return null;
            });
            Thread thread = new Thread(write, "author-probe-input");
            thread.setDaemon(true);
            thread.start();
            if (!writer.waitFor(5000, TimeUnit.MILLISECONDS) || writer.exitValue() != 0) throw unavailable();
            write.get(1000, TimeUnit.MILLISECONDS);
        } finally {
            if (writer.isAlive()) writer.destroyForcibly();
            writer.getOutputStream().close();
        }
        String result = BoundedCommand.run(dir, 10000, "/system/bin/content", "read", "--user", "0",
                "--uri", URI + "result/" + nonce).trim();
        if (result.length() > 512 || !result.startsWith("{") || !original.equals(verify(dir))) throw unavailable();
        return new JSONObject(result);
    }

    private static IOException unavailable() {
        return new IOException("LIVE_AUTHOR_PROBE_UNAVAILABLE");
    }
}
