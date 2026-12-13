// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run only from an auxiliary test dex beside the pinned broker on a disposable offline AVD. */
public final class ProbeTransportTest {
    public static void main(String[] args) throws Exception {
        if (!"ranchu".equals(android.os.Build.HARDWARE) || android.os.Process.myUid() != 0
                || !LiveAuthorProbe.configured() || !LiveAuthorModel.CHECK_TYPES)
            throw new AssertionError("requires configured development emulator");
        File dir = Files.createTempDirectory(new File("/data/local/tmp").toPath(), "live-test-").toFile();
        JSONArray rows = new JSONArray();
        var pids = new HashSet<Integer>();
        try {
            for (String expected : new String[]{"passed", "failed", "exception"}) {
                String body = switch (expected) {
                    case "passed" -> "{ apply(9); }";
                    case "failed" -> "{ apply(7); }";
                    default -> "{ throw new Error('test'); }";
                };
                String request = "LIVEOS-CALLBACK/1\n" + new JSONObject()
                        .put("setup","globalThis.state=2; globalThis.apply = n => { globalThis.state += n; };")
                        .put("body",body).put("check","globalThis.state === 11");
                byte[] data = request.getBytes(StandardCharsets.UTF_8);
                JSONObject result = LiveAuthorProbe.run(dir,data);
                if (!HotPatchSigner.sha256Hex(data).equals(result.getString("sha256"))
                        || !expected.equals(result.getString("status"))
                        || !android.os.Process.isIsolatedUid(result.getInt("isolatedUid"))
                        || !pids.add(result.getInt("pid"))) throw new AssertionError("receipt mismatch");
                rows.put(result);
            }
        } finally {
            if (!dir.delete()) throw new AssertionError("transport scratch was not empty");
        }
        System.out.println(new JSONObject().put("scope","Broker transport only, synthetic assertions")
                .put("apkSha256",LiveAuthorProbe.SHA).put("cases",rows));
    }
}
