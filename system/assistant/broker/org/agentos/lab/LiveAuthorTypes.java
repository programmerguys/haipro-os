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
    private static final Set<Integer> DIAGNOSTICS = Set.of(2304, 2339, 2551, 2552, 2448, 7022, 90001);
    private static final int LIMIT = 32768;
    record Span(String path, int start, int end) {}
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
            String message = (code == 90001 ? "LIVE_UI_HOOK_IN_HANDLER" : "TS" + code) + switch (code) {
                case 90001 -> " React hooks cannot run in event handlers. Reuse an existing outer binding instead of calling ";
                case 2304, 2552 -> " cannot resolve name ";
                case 2448, 7022 -> " local used before initialization. Avoid shadowing outer bindings. Rename the new local ";
                default -> " unknown property ";
            } + member;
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
            JSONArray callback = error.optJSONArray("callback");
            if (callback != null && callback.length() == 2 && callback.opt(0) instanceof Integer start
                    && callback.opt(1) instanceof Integer end && start >= 0 && end <= after.length() && start < end
                    && after.charAt(start) == '{' && after.charAt(end-1) == '}')
                problem.put("callback", new JSONArray().put(start).put(end));
            JSONArray locations = contextLines(before, after, error.optJSONArray("usageLines"));
            if (locations.length() != 0) {
                problem.put("contextLines", locations);
                JSONArray bindings = error.optJSONArray("readBindings");
                if (bindings != null && bindings.length() <= 2) problem.put("readBindings",bindings);
            }
            return new JSONObject().put("outcome","compile_failed").put("typeCheckedFiles",checked)
                    .put("errors",new JSONArray().put(problem));
        }
        return new JSONObject().put("outcome","no_new_local_errors").put("typeCheckedFiles",checked);
    }

    /** A worker can suggest positions, never source text. Admit only whole lines in the
     * unchanged prefix/suffix of this same before/after pair. No public receipt gets code. */
    private static JSONArray contextLines(String before, String after, JSONArray sites) {
        JSONArray out = new JSONArray();
        if (sites == null || sites.length() == 0 || sites.length() > 10) return out;
        int left = 0, right = after.length(), end = before.length();
        while (left < right && left < end && before.charAt(left) == after.charAt(left)) left++;
        while (right > left && end > left && before.charAt(end-1) == after.charAt(right-1)) {
            right--;
            end--;
        }
        java.util.Set<Integer> candidates = new java.util.TreeSet<>();
        for (int i = 0; i < sites.length(); i++) {
            if (!(sites.opt(i) instanceof Integer line) || line < 1 || line > after.length() + 1) continue;
            candidates.add(line);
        }
        if (candidates.isEmpty()) return out;
        int line = 1, start = 0;
        var breaks = java.util.regex.Pattern.compile("\\r\\n|[\\r\\n\\u2028\\u2029]").matcher(after);
        var valid = new java.util.HashSet<Integer>();
        while (start < after.length()) {
            int until = breaks.find() ? breaks.end() : after.length();
            if ((until <= left || start >= right) && candidates.contains(line)) valid.add(line);
            line++;
            start = until;
        }
        // Retain compiler relevance order. Never pull in adjacent statements from other scopes.
        for (int i = 0; i < sites.length(); i++) {
            if (sites.opt(i) instanceof Integer n && valid.remove(n)) out.put(n);
        }
        return out;
    }

    static JSONObject invoke(File worker, Guard guard, String path, String before, String after) throws Exception {
        return invoke(worker, guard, path, before, after, null);
    }

    static JSONObject invoke(File worker, Guard guard, String path, String before, String after, Span span) throws Exception {
        return request(worker,guard,path,before,after,span,null);
    }

    static JSONObject targets(File worker, Guard guard, String path, String source, java.util.List<String> ids) throws Exception {
        if (ids.isEmpty() || ids.size()>12 || !path.endsWith(".tsx")) throw invalid();
        return request(worker,guard,path,source,source,null,new JSONArray(ids));
    }

    private static JSONObject request(File worker, Guard guard, String path, String before, String after,
                                      Span span, JSONArray ids) throws Exception {
        guard.check();
        JSONObject request = new JSONObject().put("path", path).put("before", before).put("after", after);
        if (ids != null) request.put("targets",ids);
        if (span != null) {
            if (!span.path().equals(path) || span.start() < 0 || span.end() > after.length() || span.start() >= span.end())
                throw invalid();
            request.put("callbackSpan", span.start() + ":" + span.end());
        }
        byte[] data = request.toString().getBytes(StandardCharsets.UTF_8);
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
            try {
                JSONObject result = reply.get(1000, TimeUnit.MILLISECONDS);
                if (span != null && !Boolean.TRUE.equals(result.opt("callbackVerified")))
                    throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
                return result;
            }
            catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException invalidReply) { throw invalid(); }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            process.getInputStream().close();
            process.getOutputStream().close();
        }
    }

    private static IOException invalid() { return new IOException("LIVE_AUTHOR_TYPE_UNAVAILABLE"); }
}
