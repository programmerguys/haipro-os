// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Build;
import android.os.Process;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Developer-only input. Test the actual Broker recorder and isolated Hermes exchange. */
public final class ProbeObserverTest {
    public static void main(String[] args) throws Exception {
        if (!"ranchu".equals(Build.HARDWARE) || Process.myUid()!=0 || !LiveAuthorProbe.configured()
                || !LiveAuthorModel.CHECK_TYPES) throw new AssertionError("offline development emulator required");
        File dir = Files.createTempDirectory(new File("/data/local/tmp").toPath(),"live-observers-").toFile();
        String setup = LiveAuthorObservers.setup(LiveAuthorObservers.paths(new JSONArray().put("sample.emit")),
                "globalThis.sample={source:6};");
        String check = "observed.emit[0] === 12";
        var results = new JSONArray();
        var pids = new HashSet<Integer>();
        try {
            for (String test : List.of("preflight","wrongResult","success","replaceGlobal","replaceSlot","replaceValue","recovery")) {
                String body = switch (test) {
                    case "replaceGlobal" -> "{globalThis.observed={emit:[12]};}";
                    case "replaceSlot" -> "{observed.emit=[12];}";
                    case "replaceValue" -> "{sample.emit(9);observed.emit[0]=12;}";
                    case "wrongResult" -> "{sample.emit(9);}";
                    default -> "{sample.emit(sample.source*2);}";
                };
                String expected = switch (test) {
                    case "replaceGlobal", "replaceSlot", "replaceValue" -> "exception";
                    case "wrongResult" -> "failed";
                    default -> "passed";
                };
                String wire = test.equals("preflight") ? ";\n"+setup+"\n;(\n"+check+"\n) === false"
                        : "LIVEOS-CALLBACK/1\n"+new JSONObject().put("setup",setup).put("body",body).put("check",check);
                byte[] input = wire.getBytes(StandardCharsets.UTF_8);
                JSONObject result = LiveAuthorProbe.run(dir,input);
                if (!HotPatchSigner.sha256Hex(input).equals(result.opt("sha256"))
                        || !Process.isIsolatedUid(result.getInt("isolatedUid")) || !pids.add(result.getInt("pid"))
                        || !expected.equals(result.opt("status"))) throw new AssertionError(test);
                results.put(result.put("case",test));
            }
        } finally {
            if (!dir.delete()) throw new AssertionError("scratch not empty");
        }
        System.out.println(new JSONObject().put("scope","synthetic isolated recorder regression")
                .put("apkSha256",LiveAuthorProbe.SHA).put("cases",results));
    }
}
