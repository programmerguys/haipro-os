// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Additional local-only checking. The worker parses source as data in a memory-only
 * file system. No candidate content or caller-controlled path is ever put on argv. */
final class LiveAuthorTypes {
    private LiveAuthorTypes() {}
    private static final Set<Integer> DIAGNOSTICS = Set.of(2304, 2339, 2551);
    private static final int LIMIT = 32768;
    interface Original { String read(String path) throws Exception; }
    interface Exchange { JSONObject compare(String path, String before, String after) throws Exception; }
    interface Guard { void check() throws Exception; }

    static JSONObject inspect(Map<String,String> proposal, Original original, Exchange worker) throws Exception {
        int checked = 0;
        for (var row : proposal.entrySet()) {
            String path = LiveUiWorkspace.checkPath(row.getKey());
            if (!path.endsWith(".tsx") && !path.endsWith(".ts")) continue;
            String before = original.read(path);
            String after = row.getValue();
            if (before.equals(after)) continue;
            JSONObject result = worker.compare(path, before, after);
            JSONArray errors = result.optJSONArray("errors");
            if (!Boolean.TRUE.equals(result.opt("ok")) || errors == null) throw invalid();
            checked++;
            if (errors.length() == 0) continue;
            JSONObject error = errors.optJSONObject(0);
            if (error == null || !(error.opt("code") instanceof Integer code) || !DIAGNOSTICS.contains(code)
                    || !(error.opt("line") instanceof Integer line) || line <= 0 || line > after.length()+1
                    || !(error.opt("column") instanceof Integer column) || column <= 0 || column > after.length()+1)
                throw invalid();
            String member = error.optString("member", "");
            if (!member.matches("[A-Za-z_$][A-Za-z_0-9$]{0,95}")) member = "";
            String message = "TS" + code + (code == 2304 ? " cannot resolve name " : " unknown property ") + member;
            JSONArray hints = error.optJSONArray("available");
            if (hints != null) {
                var safe = new java.util.LinkedHashSet<String>();
                for (int i = 0; i < Math.min(hints.length(), 12); i++) {
                    if (hints.opt(i) instanceof String name && name.matches("[A-Za-z_$][A-Za-z0-9_$]{0,47}")
                            && !name.startsWith("__") && !name.equals(member)) safe.add(name);
                }
                boolean first = true;
                for (String candidate : safe) {
                    String separator = first ? ". Accessible members declared here include " : ", ";
                    if (message.length() + separator.length() + candidate.length() > 280) continue;
                    message += separator + candidate;
                    first = false;
                }
            }
            JSONObject problem = new JSONObject().put("code","LIVE_UI_TYPE_ERROR").put("file",path)
                    .put("line",line).put("column",column).put("message",message).put("diagnostic",code);
            return new JSONObject().put("outcome","compile_failed").put("typeCheckedFiles",checked)
                    .put("errors",new JSONArray().put(problem));
        }
        return new JSONObject().put("outcome","no_new_local_errors").put("typeCheckedFiles",checked);
    }

    static JSONObject invoke(File worker, Guard guard, String path, String before, String after) throws Exception {
        guard.check();
        byte[] data = new JSONObject().put("path", path).put("before", before).put("after", after)
                .toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > 7 * 1024 * 1024) throw invalid();
        ProcessBuilder builder = new ProcessBuilder(worker.getAbsolutePath())
                .directory(worker.getParentFile()).redirectError(new File("/dev/null"));
        builder.environment().clear();
        builder.environment().put("GOMAXPROCS", "2");
        builder.environment().put("GOMEMLIMIT", "192MiB");
        Process process = builder.start();
        try {
            FutureTask<JSONObject> reply = new FutureTask<>(() -> {
                try (var input = process.getOutputStream()) { input.write(data); }
                try (var output = process.getInputStream()) {
                    byte[] bytes = output.readNBytes(LIMIT + 1);
                    if (bytes.length == 0 || bytes.length > LIMIT) throw invalid();
                    return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                }
            });
            Thread thread = new Thread(reply, "live-author-typecheck");
            thread.setDaemon(true);
            thread.start();
            long start = System.nanoTime();
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) {
                guard.check();
                if (System.nanoTime()-start > TimeUnit.SECONDS.toNanos(25))
                    throw new IOException("LIVE_AUTHOR_TYPE_TIMEOUT");
            }
            guard.check();
            if (process.exitValue() != 0) throw invalid();
            try { return reply.get(1000, TimeUnit.MILLISECONDS); }
            catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException invalidReply) { throw invalid(); }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            process.getInputStream().close();
            process.getOutputStream().close();
        }
    }

    private static IOException invalid() { return new IOException("LIVE_AUTHOR_TYPE_UNAVAILABLE"); }
}
