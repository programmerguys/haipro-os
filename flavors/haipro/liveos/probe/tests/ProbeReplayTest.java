// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Build;
import android.os.Process;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Developer-only paired replay. No UI workspace, publication or task session.
 * A device model writes one test, then both versions get that identical test. */
public final class ProbeReplayTest {
    public static void main(String[] args) throws Exception {
        if (!"ranchu".equals(Build.HARDWARE) || Process.myUid() != 0 ||
                !LiveAuthorProbe.configured() || !LiveAuthorModel.CHECK_TYPES)
            throw new AssertionError("development emulator required");
        byte[] raw = System.in.readNBytes(32769);
        if (raw.length > 32768) throw new AssertionError("oversize replay");
        JSONObject replay = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        String request = replay.getString("request");
        String body = replay.getString("current");
        String prompt = LiveAuthorLanguage.next(LiveAuthorLanguage.exercise(request,body));
        JSONObject inference;
        try (LiveAuthorModel model = new LiveAuthorModel(() -> false)) {
            inference = model.predict(prompt,LiveAuthorLanguage.exerciseGrammar(),1600);
        }
        JSONObject result = new JSONObject().put("scope","paired archived bodies, on-device generated test only")
                .put("runtime",LiveAuthorModel.NAME).put("inputSha256",HotPatchSigner.sha256Hex(raw))
                .put("apkSha256",LiveAuthorProbe.SHA)
                .put("inferenceMs",inference.getLong("elapsed_ms"));
        if (!"eog".equals(inference.opt("finish_reason")))
            throw new AssertionError("unfinished generation");
        JSONObject test = new JSONObject(inference.getString("text"));
        if ("stop".equals(test.opt("tool"))) {
            System.out.println(result.put("outcome","abstained"));
            return;
        }
        if (!"exercise".equals(test.opt("tool")) || test.length()!=3) throw new AssertionError("invalid test");
        String setup = test.getString("setup"), check = test.getString("check");
        if (setup.isBlank() || check.isBlank()) throw new AssertionError("empty test");
        // No model text, including exception strings, is returned to the caller.
        result.put("testSha256",HotPatchSigner.sha256Hex(inference.getString("text").getBytes(StandardCharsets.UTF_8)));
        var rows = new JSONArray();
        File dir = Files.createTempDirectory(new File("/data/local/tmp").toPath(),"live-pair-").toFile();
        try {
            for (String label : new String[]{"current", "earlier"}) {
                String block = replay.getString(label);
                if (!block.startsWith("{") || !block.endsWith("}")) throw new AssertionError("not a block");
                String requestData = "LIVEOS-CALLBACK/1\n" + new JSONObject()
                        .put("setup",setup).put("body",block).put("check",check);
                byte[] data = requestData.getBytes(StandardCharsets.UTF_8);
                JSONObject receipt = LiveAuthorProbe.run(dir,data);
                if (!HotPatchSigner.sha256Hex(data).equals(receipt.getString("sha256"))
                        || !Process.isIsolatedUid(receipt.getInt("isolatedUid")))
                    throw new AssertionError("unconfirmed test");
                rows.put(receipt.put("version", label).put("bodySha256",
                        HotPatchSigner.sha256Hex(block.getBytes(StandardCharsets.UTF_8))));
            }
        } finally {
            if (!dir.delete()) throw new AssertionError("scratch not empty");
        }
        System.out.println(result.put("cases",rows));
    }
}
