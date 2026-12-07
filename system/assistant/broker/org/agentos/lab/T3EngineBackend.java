package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The broker's adapter to the phone's own T3 Engine (the upstream T3 server running in the Ubuntu
 * chroot, see {@code flavors/haipro/t3-engine}). Every call goes through the device controller
 * {@code t3-engine-ctl.sh}: {@code status} and {@code start} for the server itself, {@code cli thread …
 * --json} for conversations, which runs the {@code t3} CLI inside the server's own mount namespace
 * against its own home. Nothing here opens the server's port or reads its database.
 *
 * <p>Safety. Commands are argv lists handed to a {@link Runner} (never a shell); ids and titles are
 * checked against strict patterns before they become arguments; message text only ever travels on the
 * child's stdin ({@code -}). Every call has a deadline; a child that outlives it is destroyed.
 *
 * <p>Errors are stable codes ({@code T3_ENGINE_*}) in {@link IOException} messages: {@code
 * T3_ENGINE_NOT_INSTALLED} (no controller), {@code T3_ENGINE_UNAVAILABLE} (server not running),
 * {@code T3_ENGINE_UNSUPPORTED} (the installed CLI has no such verb), {@code T3_ENGINE_TIMEOUT},
 * {@code T3_ENGINE_BAD_OUTPUT} (not the JSON the CLI documents) and {@code T3_ENGINE_FAILED}.
 *
 * <p>Streaming. The CLI's {@code send} queues a turn and returns; {@link #run} then polls {@code
 * thread show} and reports each change of the new run's reply to a {@link Listener} as an append-only
 * delta (or a replacement when the text was rewritten), until the run settles, is cancelled or times out.
 */
final class T3EngineBackend {
    static final String RUNTIME = "t3_engine";
    static final String DEFAULT_CTL = "/data/local/agentos/t3-engine/t3-engine-ctl.sh";
    static final int DEFAULT_PORT = 13774;
    /**
     * The provider instance and model new threads start with. T3 refuses {@code thread start} without a model
     * when the project has no default ("该项目缺少默认模型"), and a fresh phone install has none, so the Broker
     * always names one. {@code antigravity} is the provider instance id T3 gives Antigravity; both can be
     * changed (or cleared to use the project's default) with {@code engine/set {provider, model}}.
     */
    static final String DEFAULT_PROVIDER = "antigravity", DEFAULT_MODEL = "gemini-4-neon";
    static final Pattern THREAD = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    static final Pattern SLUG = Pattern.compile("[A-Za-z0-9/][A-Za-z0-9_.:/@+-]{0,255}");
    static final int MAX_TITLE = 120, MAX_TEXT = 200_000, MAX_OUTPUT = 4 * 1024 * 1024;
    private static final Pattern PID = Pattern.compile("(?m)^PID=(\\d+) HTTP=(\\d{3})");

    /** One finished child process. */
    static final class Result {
        final int exit;
        final String stdout, stderr;
        Result(int exit, String stdout, String stderr) { this.exit = exit; this.stdout = stdout; this.stderr = stderr; }
    }

    /** Runs one argv to completion; tests replace it with a scripted fake. */
    interface Runner {
        /** Throws {@code T3_ENGINE_TIMEOUT} past [timeoutMs] and {@code T3_ENGINE_NOT_INSTALLED} when argv[0] cannot start. */
        Result run(List<String> argv, String stdin, long timeoutMs) throws IOException;
    }

    /** Incremental state of one turn, for the conversation's event stream. */
    interface Listener {
        /** The T3 thread this turn runs on (once known, before any other call). */
        default void bound(String t3Thread) throws Exception {}
        /**
         * T3 accepted the message ({@code thread start} or {@code thread send} returned). A failure before this
         * point delivered nothing, so the turn may be retried without sending the message twice.
         */
        default void sent() throws Exception {}
        /** The run's status changed (T3's own words: running, waiting, completed, failed, …). */
        default void status(String status) throws Exception {}
        /** [delta] was appended to the reply; [replace] means the reply was rewritten and [full] replaces it. */
        void reply(String delta, String full, boolean replace) throws Exception;
    }

    /** How the turn ended. */
    static final class Outcome {
        final String status, t3Thread, reply, error;
        Outcome(String status, String t3Thread, String reply, String error) {
            this.status = status; this.t3Thread = t3Thread; this.reply = reply; this.error = error;
        }
    }

    /** Where the controller lives and how long things may take. All defaults suit the Pixel install. */
    static final class Config {
        String ctl = DEFAULT_CTL;
        /** The T3 project new threads start in (an id or a path inside the chroot); empty = the controller's /workspace project. */
        String project = "";
        /** Read by turn workers, changed by {@code engine/set}. Empty = the project's default. */
        volatile String provider = DEFAULT_PROVIDER, model = DEFAULT_MODEL;
        int port = DEFAULT_PORT;
        long callTimeoutMs = 20_000, startTimeoutMs = 60_000, pollMs = 1_000, turnTimeoutMs = 30 * 60_000L;
        int messages = 20;

        static Config from(JSONObject spec) {
            Config c = new Config();
            if (spec == null) return c;
            c.ctl = spec.optString("ctl", c.ctl);
            c.project = spec.optString("project", c.project);
            c.provider = spec.optString("provider", c.provider);
            c.model = spec.optString("model", c.model);
            c.port = spec.optInt("port", c.port);
            c.pollMs = Math.max(50, spec.optLong("pollMs", c.pollMs));
            c.turnTimeoutMs = Math.max(1_000, spec.optLong("turnTimeoutMs", c.turnTimeoutMs));
            return c;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("ctl", ctl).put("project", project).put("provider", provider).put("model", model)
                    .put("port", port).put("pollMs", pollMs).put("turnTimeoutMs", turnTimeoutMs);
        }
    }

    final Config config;
    private final Runner runner;
    private final LongSupplier clock;
    private final Sleeper sleeper;

    interface Sleeper { void sleep(long millis) throws InterruptedException; }

    T3EngineBackend(Config config, Runner runner, LongSupplier clock, Sleeper sleeper) {
        this.config = config == null ? new Config() : config;
        this.runner = runner == null ? PROCESS : runner;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.sleeper = sleeper == null ? Thread::sleep : sleeper;
    }

    T3EngineBackend(Config config) { this(config, PROCESS, System::currentTimeMillis, Thread::sleep); }

    // ---- the server -----------------------------------------------------------------------------

    /**
     * {@code {installed, running, port, pid?, http?, checkedAt, error?}} from {@code ctl status}. Never throws:
     * a missing controller is {@code installed:false}, anything else {@code running:false} with its code.
     */
    JSONObject health() throws JSONException {
        JSONObject out = new JSONObject().put("installed", true).put("running", false).put("port", config.port).put("checkedAt", clock.getAsLong());
        try {
            Result r = runner.run(List.of(config.ctl, "status"), "", config.callTimeoutMs);
            Matcher m = PID.matcher(r.stdout);
            if (m.find()) {
                out.put("pid", Long.parseLong(m.group(1))).put("http", Integer.parseInt(m.group(2)));
                out.put("running", "200".equals(m.group(2)));
                if (!"200".equals(m.group(2))) out.put("error", "T3_ENGINE_HTTP_UNAVAILABLE");
            } else if (r.exit != 0) out.put("error", "T3_ENGINE_FAILED");
        } catch (IOException failure) {
            String code = code(failure);
            if ("T3_ENGINE_NOT_INSTALLED".equals(code)) out.put("installed", false);
            out.put("error", code);
        }
        return out;
    }

    /** {@code ctl start}: idempotent (a running, healthy server is left alone). */
    void start() throws IOException {
        Result r = runner.run(List.of(config.ctl, "start"), "", config.startTimeoutMs);
        if (r.exit != 0) throw new IOException(failureCode(r));
    }

    // ---- conversations --------------------------------------------------------------------------

    /** The project's threads, newest first ({@code t3 thread list --json}). */
    JSONArray listThreads() throws IOException {
        List<String> argv = cli("thread", "list", "--json");
        if (!config.project.isEmpty()) { argv.add("--project"); argv.add(slug(config.project)); }
        Object parsed = json(call(argv, "", config.callTimeoutMs));
        if (parsed instanceof JSONArray) return (JSONArray) parsed;
        if (parsed instanceof JSONObject && ((JSONObject) parsed).optJSONArray("threads") != null) return ((JSONObject) parsed).optJSONArray("threads");
        throw new IOException("T3_ENGINE_BAD_OUTPUT");
    }

    /** A new thread whose first turn is [text]; returns its T3 thread id. */
    String createThread(String title, String text) throws IOException {
        List<String> argv = cli("thread", "start", "--json");
        String name = title == null ? "" : title.trim();
        if (!name.isEmpty()) { argv.add("--title"); argv.add(title(name)); }
        // One read of each: engine/set may change them while a turn starts.
        String provider = config.provider, model = config.model;
        // T3 takes --provider only together with --model; a model alone uses the project's provider.
        if (!model.isEmpty()) {
            if (!provider.isEmpty()) { argv.add("--provider"); argv.add(slug(provider)); }
            argv.add("--model"); argv.add(slug(model));
        }
        argv.add(config.project.isEmpty() ? "/workspace" : slug(config.project));
        argv.add("-");
        Object parsed = json(call(argv, text(text), config.callTimeoutMs));
        String id = parsed instanceof JSONObject ? threadId((JSONObject) parsed) : "";
        if (!THREAD.matcher(id).matches()) throw new IOException("T3_ENGINE_BAD_OUTPUT");
        return id;
    }

    /** {@code {thread, messages}} with at most [messages] latest messages ({@code t3 thread show --json}). */
    JSONObject readThread(String thread, int messages) throws IOException {
        int count = Math.max(1, Math.min(200, messages));
        Object parsed = json(call(cli("thread", "show", "--json", "--messages", Integer.toString(count), thread(thread)), "", config.callTimeoutMs));
        if (!(parsed instanceof JSONObject) || ((JSONObject) parsed).optJSONObject("thread") == null) throw new IOException("T3_ENGINE_BAD_OUTPUT");
        JSONObject out = (JSONObject) parsed;
        if (out.optJSONArray("messages") == null) {
            try { out.put("messages", new JSONArray()); } catch (JSONException impossible) { throw new IOException("T3_ENGINE_BAD_OUTPUT"); }
        }
        return out;
    }

    /** Queues [text] as the thread's next turn; a busy thread gets it next, nothing is interrupted. */
    void send(String thread, String text) throws IOException {
        call(cli("thread", "send", "--json", thread(thread), "-"), text(text), config.callTimeoutMs);
    }

    /** Stops the thread's active run. */
    void interrupt(String thread) throws IOException { call(cli("thread", "stop", thread(thread)), "", config.callTimeoutMs); }

    void rename(String thread, String title) throws IOException { call(cli("thread", "rename", thread(thread), title(title)), "", config.callTimeoutMs); }

    void archive(String thread) throws IOException { call(cli("thread", "archive", thread(thread)), "", config.callTimeoutMs); }

    // ---- one turn, streamed ---------------------------------------------------------------------

    /**
     * Sends [text] on [t3Thread] (or starts a new thread titled [title] when it is empty), then follows the
     * new run until it settles. [cancelled] is polled between reads; once true the run is stopped and the
     * outcome is {@code interrupted}. A timeout also stops the run.
     */
    Outcome run(String t3Thread, String title, String text, Listener listener, BooleanSupplier cancelled) throws Exception {
        String thread = t3Thread == null ? "" : t3Thread;
        String previousRun = "";
        int previousMessages = 0;
        if (thread.isEmpty()) {
            thread = createThread(title, text);
            listener.bound(thread);
            listener.sent();
        } else {
            JSONObject before = readThread(thread, config.messages);
            previousRun = before.getJSONObject("thread").optString("latestRunId");
            previousMessages = before.getJSONObject("thread").optInt("itemCount", -1);
            listener.bound(thread);
            send(thread, text);
            listener.sent();
        }
        long deadline = clock.getAsLong() + config.turnTimeoutMs;
        String reply = "", status = "", runId = "";
        boolean stopSent = false;
        while (true) {
            if (!stopSent && cancelled != null && cancelled.getAsBoolean()) {
                stopSent = true;
                try { interrupt(thread); }
                catch (IOException unsupported) { return new Outcome("interrupted", thread, reply, code(unsupported)); }
            }
            if (clock.getAsLong() > deadline) {
                try { interrupt(thread); } catch (IOException ignored) { /* reported as the timeout */ }
                return new Outcome("failed", thread, reply, "T3_ENGINE_TIMEOUT");
            }
            JSONObject shown = readThread(thread, config.messages);
            JSONObject meta = shown.getJSONObject("thread");
            String latest = meta.optString("latestRunId");
            String active = meta.isNull("activeRunId") ? "" : meta.optString("activeRunId");
            boolean newRun = !latest.isEmpty() && !latest.equals(previousRun) || !active.isEmpty() && !active.equals(previousRun);
            if (newRun && runId.isEmpty()) runId = active.isEmpty() ? latest : active;
            if (!runId.isEmpty()) {
                String text2 = replyOf(shown.getJSONArray("messages"), runId);
                if (!text2.equals(reply)) {
                    if (text2.startsWith(reply)) listener.reply(text2.substring(reply.length()), text2, false);
                    else listener.reply(text2, text2, true);
                    reply = text2;
                }
                String now = meta.optString("status");
                if (!now.equals(status)) { status = now; listener.status(now); }
                if (active.isEmpty() && settled(now)) return new Outcome(outcome(now, stopSent), thread, reply, outcome(now, stopSent).equals("failed") ? "T3_ENGINE_RUN_FAILED" : "");
            } else if (stopSent) {
                return new Outcome("interrupted", thread, reply, "");
            } else if (previousMessages >= 0 && !latest.isEmpty() && active.isEmpty() && settled(meta.optString("status"))
                    && meta.optInt("itemCount", -1) > previousMessages && latest.equals(previousRun)) {
                // The turn was taken into the same run id (some providers reuse it): read it as that run.
                runId = latest;
                continue;
            }
            sleeper.sleep(config.pollMs);
        }
    }

    /** True for T3 statuses that mean the run is over. */
    static boolean settled(String status) {
        switch (status == null ? "" : status.toLowerCase(Locale.ROOT)) {
            case "completed": case "complete": case "done": case "idle": case "failed": case "error": case "errored":
            case "interrupted": case "stopped": case "cancelled": case "canceled":
                return true;
            default: return false;
        }
    }

    static String outcome(String status, boolean stopSent) {
        switch (status == null ? "" : status.toLowerCase(Locale.ROOT)) {
            case "failed": case "error": case "errored": return "failed";
            case "interrupted": case "stopped": case "cancelled": case "canceled": return "interrupted";
            default: return stopSent ? "interrupted" : "completed";
        }
    }

    /** The assistant text of [runId] in [messages] (joined in order), empty when it has none yet. */
    static String replyOf(JSONArray messages, String runId) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null || !runId.equals(m.optString("runId"))) continue;
            String role = m.optString("role");
            if (!"assistant".equals(role) && !"agent".equals(role)) continue;
            if (out.length() > 0) out.append("\n\n");
            out.append(m.optString("text"));
        }
        return out.toString();
    }

    /** Native-shaped turns (userMessage / agentMessage items) from {@code thread show} messages, one turn per run. */
    static JSONArray turns(JSONArray messages) throws JSONException {
        JSONArray turns = new JSONArray();
        JSONObject turn = null;
        String run = null;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("runId", "");
            if (turn == null || !id.equals(run)) {
                run = id;
                turn = new JSONObject().put("id", id.isEmpty() ? "t3-" + i : id).put("status", "completed").put("items", new JSONArray());
                turns.put(turn);
            }
            JSONArray items = turn.getJSONArray("items");
            String itemId = turn.getString("id") + "-" + items.length();
            if ("user".equals(m.optString("role"))) {
                items.put(new JSONObject().put("id", itemId).put("type", "userMessage")
                        .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", m.optString("text")))));
            } else {
                items.put(new JSONObject().put("id", itemId).put("type", "agentMessage").put("text", m.optString("text")).put("phase", JSONObject.NULL));
            }
        }
        return turns;
    }

    // ---- plumbing -------------------------------------------------------------------------------

    private List<String> cli(String... args) {
        List<String> argv = new ArrayList<>();
        argv.add(config.ctl);
        argv.add("cli");
        for (String a : args) argv.add(a);
        return argv;
    }

    private String call(List<String> argv, String stdin, long timeoutMs) throws IOException {
        Result r = runner.run(argv, stdin, timeoutMs);
        if (r.exit != 0) throw new IOException(failureCode(r));
        return r.stdout;
    }

    /** The stable code for a failed controller call, from its stderr. */
    static String failureCode(Result r) {
        String err = (r.stderr == null ? "" : r.stderr) + "\n" + (r.stdout == null ? "" : r.stdout);
        String lower = err.toLowerCase(Locale.ROOT);
        if (lower.contains("t3 is not running")) return "T3_ENGINE_UNAVAILABLE";
        if (lower.contains("unknown subcommand") || lower.contains("unknown command") || lower.contains("unrecognized")
                || lower.contains("not a valid subcommand") || lower.contains("usage:")) return "T3_ENGINE_UNSUPPORTED";
        if (lower.contains("not found") && lower.contains("thread")) return "T3_ENGINE_THREAD_NOT_FOUND";
        return "T3_ENGINE_FAILED";
    }

    static String code(IOException failure) {
        String m = failure.getMessage();
        return m != null && m.matches("T3_ENGINE_[A-Z_]+") ? m : "T3_ENGINE_FAILED";
    }

    private static Object json(String text) throws IOException {
        String t = text == null ? "" : text.trim();
        // Some CLI builds print a log line before the JSON document: read from the first bracket.
        int start = -1;
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) == '{' || t.charAt(i) == '[') { start = i; break; }
        if (start < 0) throw new IOException("T3_ENGINE_BAD_OUTPUT");
        try { return new org.json.JSONTokener(t.substring(start)).nextValue(); }
        catch (JSONException bad) { throw new IOException("T3_ENGINE_BAD_OUTPUT"); }
    }

    private static String threadId(JSONObject parsed) {
        String id = parsed.optString("threadId");
        if (id.isEmpty() && parsed.optJSONObject("thread") != null) id = parsed.optJSONObject("thread").optString("threadId", parsed.optJSONObject("thread").optString("id"));
        if (id.isEmpty()) id = parsed.optString("id");
        return id;
    }

    static String thread(String id) throws IOException {
        if (id == null || !THREAD.matcher(id).matches()) throw new IOException("T3_ENGINE_THREAD_INVALID");
        return id;
    }

    static String slug(String value) throws IOException {
        if (value == null || !SLUG.matcher(value).matches()) throw new IOException("T3_ENGINE_CONFIG_INVALID");
        return value;
    }

    static String title(String value) throws IOException {
        String t = value == null ? "" : value.trim();
        if (t.isEmpty() || t.length() > MAX_TITLE || t.startsWith("-")) throw new IOException("T3_ENGINE_TITLE_INVALID");
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) < 0x20 || t.charAt(i) == 0x7f) throw new IOException("T3_ENGINE_TITLE_INVALID");
        return t;
    }

    static String text(String value) throws IOException {
        if (value == null || value.trim().isEmpty() || value.length() > MAX_TEXT) throw new IOException("T3_ENGINE_TEXT_INVALID");
        return value;
    }

    /** The real runner: no shell, bounded output, destroyed at its deadline. */
    static final Runner PROCESS = (argv, stdin, timeoutMs) -> {
        if (argv.isEmpty() || !new File(argv.get(0)).isFile()) throw new IOException("T3_ENGINE_NOT_INSTALLED");
        java.lang.Process p;
        try { p = new ProcessBuilder(argv).start(); }
        catch (IOException cannotStart) { throw new IOException("T3_ENGINE_NOT_INSTALLED", cannotStart); }
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        Thread outReader = drain(p.getInputStream(), out), errReader = drain(p.getErrorStream(), err);
        try (OutputStream in = p.getOutputStream()) {
            in.write((stdin == null ? "" : stdin).getBytes(StandardCharsets.UTF_8));
        } catch (IOException closedEarly) { /* the child decides; its exit code reports it */ }
        try {
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new IOException("T3_ENGINE_TIMEOUT");
            }
            outReader.join(1_000);
            errReader.join(1_000);
        } catch (InterruptedException interrupted) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("T3_ENGINE_TIMEOUT");
        }
        synchronized (out) {
            synchronized (err) {
                return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
            }
        }
    };

    private static Thread drain(InputStream stream, ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try (InputStream in = stream) {
                int n;
                while ((n = in.read(buffer)) > 0) synchronized (sink) { if (sink.size() < MAX_OUTPUT) sink.write(buffer, 0, n); }
            } catch (IOException closed) { /* process ended */ }
        }, "t3-engine-output");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
