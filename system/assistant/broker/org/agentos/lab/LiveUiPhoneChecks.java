// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Optional development checks. Never route the ordinary agent through another
 * inference engine. No handset, account, or user files are attached to the VM. */
final class LiveUiPhoneChecks implements LiveUiPhoneTool.Checks {
    @Override public boolean types() { return LiveAuthorModel.CHECK_TYPES; }
    @Override public boolean isolated() { return types() && LiveAuthorProbe.configured(); }

    @Override public JSONObject verify(Map<String,String> files, Map<String,String> originals,
            Map<String,LiveUiPhoneTool.Test> tests, BooleanSupplier cancelled) throws Exception {
        if (!types()) {
            if (LiveAuthorProbe.configured() || !tests.isEmpty()) throw new IOException("LIVE_UI_TEST_UNAVAILABLE");
            return new JSONObject().put("outcome","compile_only");
        }
        LiveAuthorTypes.Guard guard = () -> {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new IOException("LIVE_AUTHOR_CANCELLED");
        };
        File worker = LiveAuthorModel.verifiedChecker(guard);
        Map<String,List<String>> observers = new HashMap<>();
        JSONObject checked = LiveAuthorTypes.inspect(files, originals::get, (path, before, after) -> {
            var test = tests.get(path);
            JSONObject response = LiveAuthorTypes.invoke(worker,guard,path,before,after,
                    test == null ? null : test.span());
            if (test != null && response.getJSONArray("errors").length() == 0) {
                if (!Boolean.TRUE.equals(response.opt("probeReady")))
                    throw new IOException("LIVE_AUTHOR_PROBE_UNSUPPORTED");
                observers.put(path,LiveAuthorObservers.paths(response.optJSONArray("effectCalls")));
            }
            return response;
        });
        if (!"no_new_local_errors".equals(checked.opt("outcome"))) return checked;
        JSONArray reports = new JSONArray();
        for (var entry : tests.entrySet()) {
            String path = entry.getKey();
            var test = entry.getValue();
            List<String> calls = observers.get(path);
            if (calls == null || !isolated()) throw new IOException("LIVE_UI_TEST_UNAVAILABLE");
            var span = test.span();
            String body = files.get(path).substring(span.start(),span.end());
            String setup = LiveAuthorObservers.setup(calls,test.setup());
            String check = test.check();
            JSONObject report = new JSONObject().put("path",path).put("observedCalls",calls.size())
                    .put("bodySha256",digest(body)).put("fixtureSha256",digest(new JSONArray().put(setup).put(check).toString()));
            if (test.expectedFixture() != null && !test.expectedFixture().equals(report.getString("fixtureSha256")))
                throw new HotPatchRejected("LIVE_UI_TEST_CHANGED","the verified receiver paths changed");
            reports.put(report);
            // No user-supplied code runs in the privileged tool. Test a false
            // initial assertion in another disposable process before invocation.
            String initial = ";\n"+setup+"\n;(\n"+check+"\n) === false";
            String start = run(initial,guard).getString("status");
            report.put("fixtureState",start).put("fixtureProbeSha256",digest(initial));
            if (!"passed".equals(start)) return failed(reports);
            String wire = "LIVEOS-CALLBACK/1\n"+new JSONObject()
                    .put("setup",setup).put("body",body).put("check",check);
            JSONObject response = run(wire,guard);
            String status = response.getString("status");
            report.put("status",status).put("probeSha256",digest(wire))
                    .put("pid",response.getInt("pid")).put("isolatedUid",response.getInt("isolatedUid"));
            if (!"passed".equals(status)) return failed(reports);
        }
        int count = checked.getInt("typeCheckedFiles");
        return new JSONObject().put("outcome",count == 0 ? "compile_only" : "verified")
                .put("typeCheckedFiles",count).put("tests",reports);
    }

    private static JSONObject failed(JSONArray reports) throws Exception {
        return new JSONObject().put("outcome","test_failed").put("tests",reports);
    }

    private static String digest(String text) throws Exception {
        return HotPatchSigner.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject run(String wire, LiveAuthorTypes.Guard guard) throws Exception {
        guard.check();
        byte[] input = wire.getBytes(StandardCharsets.UTF_8);
        if (input.length > 65536) throw new IOException("LIVE_AUTHOR_LIMIT");
        // BoundedCommand redirects package-service output to a transient file.
        // Use the same runtime storage domain as ordinary task diagnostics, never
        // the protected, root-only model directory.
        JSONObject result = LiveAuthorProbe.run(TaskBroker.ROOT,input);
        guard.check();
        return LiveAuthorSession.verifyProbeReceipt(digest(wire),result);
    }
}
