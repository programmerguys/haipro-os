package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Emulator QA only. One agy child, fresh ACP session per request, no tools or file access. */
final class AndroidAgy implements AutoCloseable {
    private static final Pattern IMAGE = Pattern.compile("data:(image/(?:jpeg|png));base64,([A-Za-z0-9+/=\\r\\n]+)");
    private final Process process;
    private final BufferedReader input;
    private final OutputStream output;
    private final String cwd;
    private int sequence;
    private boolean initialized;

    AndroidAgy(File executable, File home, File work) throws IOException {
        cwd = work.getAbsolutePath();
        ProcessBuilder child = new ProcessBuilder(executable.getAbsolutePath(), "acp").directory(work);
        child.redirectError(new File("/dev/null"));
        Map<String, String> env = child.environment();
        env.clear();
        for (String name : new String[]{"ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT",
                "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT"}) {
            String value = System.getenv(name);
            if (value != null && value.startsWith("/")) env.put(name, value);
        }
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", new File(home, ".tmp").getAbsolutePath());
        env.put("PATH", "/system/bin:/system_ext/bin");
        env.put("AGY_CLI_DISABLE_AUTO_UPDATE", "1");
        try {
            process = child.start();
        } catch (Exception e) {
            throw new IOException("AGY_START_FAILED");
        }
        input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        output = process.getOutputStream();
    }

    private static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        Failure(String code) { super(code); }
    }

    synchronized String complete(String instructions, JSONArray content) throws Exception {
        FutureTask<String> task = new FutureTask<>(() -> runTurn(instructions, content));
        Thread worker = new Thread(task, "agy-qa-turn");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(120, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            close();
            throw new IOException("AGY_TIMEOUT");
        } catch (InterruptedException e) {
            task.cancel(true);
            close();
            Thread.currentThread().interrupt();
            throw new IOException("AGY_INTERRUPTED");
        } catch (ExecutionException e) {
            close();
            throw new IOException(e.getCause() instanceof Failure ? e.getCause().getMessage() : "AGY_PROTOCOL_ERROR");
        }
    }

    private String runTurn(String instructions, JSONArray content) throws Exception {
        if (!initialized) {
            JSONObject fs = new JSONObject().put("readTextFile", false).put("writeTextFile", false);
            JSONObject init = rpc("initialize", new JSONObject().put("protocolVersion", 1)
                    .put("clientCapabilities", new JSONObject().put("fs", fs).put("terminal", false))
                    .put("clientInfo", new JSONObject().put("name", "taku-os").put("version", "1")), null);
            if (init.optInt("protocolVersion", -1) != 1) throw new Failure("AGY_VERSION");
            initialized = true;
        }
        JSONObject session = rpc("session/new", new JSONObject().put("cwd", cwd).put("mcpServers", new JSONArray()), null);
        String id = session.getString("sessionId");
        if (id.isEmpty() || id.length() > 256) throw new Failure("AGY_SESSION");
        lowIfOffered(session, id);
        JSONArray prompt = new JSONArray().put(new JSONObject().put("type", "text").put("text",
                "Answer only from the supplied input. Never use tools, access files, or run commands.\n"
                + (instructions == null ? "" : instructions)));
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject part = content.getJSONObject(i);
            if ("text".equals(part.optString("type"))) {
                prompt.put(new JSONObject().put("type", "text").put("text", part.getString("text")));
            } else if ("image_url".equals(part.optString("type"))) {
                Matcher data = IMAGE.matcher(part.getJSONObject("image_url").getString("url"));
                if (!data.matches()) throw new Failure("AGY_INVALID_IMAGE");
                prompt.put(new JSONObject().put("type", "image").put("mimeType", data.group(1))
                        .put("data", data.group(2).replace("\r", "").replace("\n", "")));
            } else throw new Failure("AGY_INVALID_INPUT");
        }
        StringBuilder reply = new StringBuilder();
        JSONObject result = rpc("session/prompt", new JSONObject().put("sessionId", id).put("prompt", prompt), reply);
        if (!"end_turn".equals(result.optString("stopReason"))) throw new Failure("AGY_STOPPED_EARLY");
        String text = reply.toString().trim();
        if (text.isEmpty()) throw new Failure("AGY_EMPTY_REPLY");
        return text;
    }

    private void lowIfOffered(JSONObject session, String id) throws Exception {
        JSONArray options = session.optJSONArray("configOptions");
        for (int i = 0; options != null && i < options.length(); i++) {
            JSONObject item = options.optJSONObject(i);
            if (item == null || !"thought_level".equals(item.optString("category"))
                    || item.optString("id").isEmpty() || "low".equals(item.optString("currentValue"))) continue;
            JSONArray levels = item.optJSONArray("options");
            for (int j = 0; levels != null && j < levels.length(); j++) {
                JSONObject level = levels.optJSONObject(j);
                if (level != null && "low".equals(level.optString("value"))) {
                    rpc("session/set_config_option", new JSONObject().put("sessionId", id)
                            .put("configId", item.getString("id")).put("value", "low"), null);
                    return;
                }
            }
        }
    }

    private void send(JSONObject message) throws Exception {
        output.write((message.put("jsonrpc", "2.0").toString() + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private static String rpcError(String method, JSONObject frame) {
        String issue = frame.optString("error", "").toLowerCase(java.util.Locale.ROOT);
        JSONObject err = frame.optJSONObject("error");
        if (err != null && err.optInt("code") == -32000) return "AGY_SIGN_IN_REQUIRED";
        String code = "AGY_" + method.replace('/', '_').toUpperCase(java.util.Locale.ROOT);
        if (issue.matches("(?s).*(quota|resource.exhausted|rate.limit|429).*")) return code + "_LIMIT";
        if (issue.matches("(?s).*(unauthenticated|sign.in|login|invalid.grant|401|auth.required).*")) return code + "_AUTH";
        if (issue.matches("(?s).*(permission.denied|forbidden|403|region|country).*")) return code + "_DENIED";
        if (issue.matches("(?s).*(connection|certificate|tls|dns|network|timed.out|timeout|unreachable|dial tcp|eof).*")) return code + "_NETWORK";
        if (issue.matches("(?s).*(unavailable|capacity|internal.error|503|500).*")) return code + "_UNAVAILABLE";
        if (issue.contains("failed to start")) return code + "_START_FAILED";
        return code + "_FAILED";
    }

    private JSONObject rpc(String method, JSONObject params, StringBuilder reply) throws Exception {
        int id = ++sequence;
        send(new JSONObject().put("id", id).put("method", method).put("params", params));
        for (;;) {
            String line = input.readLine();
            if (line == null) throw new Failure("AGY_EXITED");
            if (line.length() > 8 * 1024 * 1024) throw new Failure("AGY_FRAME_SIZE");
            JSONObject frame;
            try { frame = new JSONObject(line); } catch (Exception ignored) { continue; }
            if (!frame.has("method")) {
                if (frame.optInt("id", -1) != id) continue;
                if (frame.has("error")) {
                    if ("session/set_config_option".equals(method)) return new JSONObject();
                    throw new Failure(rpcError(method, frame));
                }
                return frame.getJSONObject("result");
            }
            String name = frame.optString("method");
            if (frame.has("id")) {
                JSONObject response = new JSONObject().put("id", frame.get("id"));
                if ("session/request_permission".equals(name)) {
                    response.put("result", new JSONObject().put("outcome", new JSONObject().put("outcome", "cancelled")));
                } else {
                    response.put("error", new JSONObject().put("code", -32601).put("message", "Method not found"));
                }
                send(response);
            } else if (reply != null && "session/update".equals(name)) {
                JSONObject event = frame.getJSONObject("params");
                if (!params.getString("sessionId").equals(event.optString("sessionId"))) continue;
                JSONObject update = event.getJSONObject("update");
                if (!"agent_message_chunk".equals(update.optString("sessionUpdate"))) continue;
                JSONObject block = update.optJSONObject("content");
                if (block != null && "text".equals(block.optString("type"))) {
                    reply.append(block.getString("text"));
                    if (reply.length() > 24_000) throw new Failure("AGY_REPLY_SIZE");
                }
            }
        }
    }

    @Override public void close() {
        process.destroyForcibly();
        try { process.waitFor(2, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
