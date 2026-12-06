package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded, tool-free Gemini answers for System AI (memory, input method, notification actions, screen
 * decisions, generated UI). Each call is one fresh {@code agy acp} session on a runtime of its own,
 * separate from the assistant's conversations: no binding is persisted, no event reaches a chat, every
 * permission request is declined ({@code readOnly}), and no MCP tools are offered.
 */
final class AgyOneShot {
    private AgyOneShot() {}

    /** Bindings kept in memory only: every call opens a new ACP session that nothing resumes. */
    static final class MemoryBindings implements AgyAcpRuntime.Bindings {
        private final Map<String, String> sessions = new ConcurrentHashMap<>();
        public String acpSession(String thread) { return sessions.get(thread); }
        public void bindAcpSession(String thread, String session) { sessions.put(thread, session); }
        void forget(String thread) { sessions.remove(thread); }
    }

    /** Events are not shown anywhere; tool permissions are always declined. */
    static final AgyAcpRuntime.Host HOST = new AgyAcpRuntime.Host() {
        public void event(JSONObject event) {}
        public CompletableFuture<String> permission(String thread, String turn, JSONObject request) {
            return CompletableFuture.completedFuture("decline");
        }
    };

    private static AgyAcpRuntime runtime;
    private static MemoryBindings bindings;
    private static ScheduledExecutorService reaper;

    static synchronized AgyAcpRuntime runtime() {
        if (runtime == null) {
            bindings = new MemoryBindings();
            runtime = new AgyAcpRuntime(AgyAcpRuntime.PROCESS, AgyGemini.binary(), bindings, HOST, System.getenv());
            // System AI calls are short and bursty: the agent is retired sooner than the assistant's.
            runtime.idleLimitMillis = TimeUnit.MINUTES.toMillis(3);
            reaper = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "agy-oneshot-idle"); t.setDaemon(true); return t; });
            final AgyAcpRuntime watched = runtime;
            reaper.scheduleWithFixedDelay(() -> { try { watched.retireIdle(); } catch (Throwable ignored) { } }, 1, 1, TimeUnit.MINUTES);
        }
        return runtime;
    }

    /** Test seam: a runtime with a fake launcher. */
    static synchronized void use(AgyAcpRuntime replacement, MemoryBindings memory) { runtime = replacement; bindings = memory; }

    private static final Pattern DATA_URL = Pattern.compile("data:(image/(?:jpeg|png));base64,([A-Za-z0-9+/=\\r\\n]+)");

    /**
     * The ACP prompt for [instructions] and OpenAI-style [content] parts ({@code text} and
     * {@code image_url} data URLs): the framing first, then the user's parts in order.
     */
    static JSONArray prompt(String instructions, JSONArray content) throws Exception {
        JSONArray blocks = new JSONArray();
        if (instructions != null && !instructions.isEmpty())
            blocks.put(new JSONObject().put("type", "text").put("text", "Instructions for this answer (follow them exactly):\n" + instructions));
        if (content != null) for (int i = 0; i < content.length(); i++) {
            JSONObject part = content.getJSONObject(i);
            String type = part.optString("type");
            if (type.equals("text")) blocks.put(new JSONObject().put("type", "text").put("text", part.getString("text")));
            else if (type.equals("image_url")) {
                Matcher data = DATA_URL.matcher(part.getJSONObject("image_url").getString("url"));
                if (!data.matches()) throw new IOException("Only JPEG or PNG images supplied in this request are accepted");
                blocks.put(new JSONObject().put("type", "image").put("mimeType", data.group(1)).put("data", data.group(2).replaceAll("[\\r\\n]", "")));
            } else throw new IOException("Unsupported content part: " + type);
        }
        return blocks;
    }

    /** One complete text answer from [model] (empty: the agent's current model), within [timeoutMillis]. */
    static String complete(String model, String instructions, JSONArray content, long timeoutMillis) throws Exception {
        AgyAcpRuntime agy = runtime();
        MemoryBindings memory;
        synchronized (AgyOneShot.class) { memory = bindings; }
        String thread = "system-ai-" + UUID.randomUUID();
        AgyAcpRuntime.TurnRequest turn = new AgyAcpRuntime.TurnRequest(thread, UUID.randomUUID().toString(),
                prompt(instructions, content), new JSONArray(), model, "", "readOnly");
        AgyAcpRuntime.Outcome outcome;
        try {
            outcome = withLimit(agy, turn, timeoutMillis);
        } finally {
            if (memory != null) memory.forget(thread);
        }
        if (!"completed".equals(outcome.status)) {
            if (AgyAcpRuntime.STOP_TIMEOUT.equals(outcome.error)) throw new SocketTimeoutException("Gemini did not answer in time");
            throw new IOException(outcome.error.isEmpty() ? "AGY_AGENT_ERROR" : outcome.error);
        }
        String text = outcome.reply == null ? "" : outcome.reply.trim();
        if (text.isEmpty()) throw new IOException("The model did not return a complete text result");
        if (text.length() > 24000) throw new IOException("The model reply is too long");
        return text;
    }

    /** Runs [turn] with a per-call deadline (the runtime's turn budget is shared, so the call bounds itself). */
    private static AgyAcpRuntime.Outcome withLimit(AgyAcpRuntime agy, AgyAcpRuntime.TurnRequest turn, long timeoutMillis) throws Exception {
        CompletableFuture<AgyAcpRuntime.Outcome> done = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try { done.complete(agy.prompt(turn)); } catch (Throwable failure) { done.completeExceptionally(failure); }
        }, "agy-oneshot");
        worker.setDaemon(true);
        worker.start();
        try {
            return done.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException late) {
            agy.cancel(turn.thread, turn.turnId);
            throw new SocketTimeoutException("Gemini did not answer in time");
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("AGY_AGENT_ERROR", cause);
        }
    }

    /** The Gemini models the agent offers, as System AI lists them (empty when agy is not ready). */
    static JSONArray models() {
        JSONArray out = new JSONArray();
        try {
            // Starts a background handshake when the cached status is stale; never blocks on the agent.
            JSONObject status = AgyGemini.read(false);
            JSONArray options = status == null ? null : status.optJSONArray("modelOptions");
            JSONArray ids = status == null ? null : status.optJSONArray("models");
            if (options != null) for (int i = 0; i < options.length(); i++) {
                JSONObject m = options.getJSONObject(i);
                out.put(entry(m.getString("id"), m.optString("name", m.getString("id"))));
            } else if (ids != null) for (int i = 0; i < ids.length(); i++) out.put(entry(ids.getString(i), ids.getString(i)));
        } catch (Exception unavailable) { return new JSONArray(); }
        return out;
    }

    private static JSONObject entry(String id, String name) throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("kind", "generation").put("imageInput", true).put("textInput", true);
    }

    /** Whether the Gemini lane can answer now (agy installed and signed in). */
    static boolean ready() {
        JSONObject status = AgyGemini.cached();
        return status != null && "ready".equals(status.optString("state"));
    }
}
