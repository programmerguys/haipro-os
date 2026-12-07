package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The engine switch ({@code engine/status}, {@code engine/set}) through the real {@link HaiproControl}, the
 * T3-owned conversation record, the agy default staying untouched, and {@link T3EngineBackend}'s whole
 * conversation lifecycle against a scripted controller and a real mock controller process.
 */
public final class HaiproEngineTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String CTL = "/data/local/agentos/t3-engine/t3-engine-ctl.sh";
    static final String THREAD = "aaaaaaaa-0000-4000-8000-000000000001";
    static final String THREAD2 = "aaaaaaaa-0000-4000-8000-000000000002";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    /** A scripted controller: answers by argv prefix, records every call and its stdin. */
    static final class Fake implements T3EngineBackend.Runner {
        final List<List<String>> calls = new ArrayList<>();
        final List<String> stdins = new ArrayList<>();
        final java.util.Map<String, Deque<Object>> answers = new java.util.HashMap<>();
        boolean missing;

        Fake on(String key, Object... results) {
            answers.computeIfAbsent(key, k -> new ArrayDeque<>()).addAll(List.of(results));
            return this;
        }

        @Override public T3EngineBackend.Result run(List<String> argv, String stdin, long timeoutMs) throws IOException {
            calls.add(new ArrayList<>(argv));
            stdins.add(stdin);
            if (missing) throw new IOException("T3_ENGINE_NOT_INSTALLED");
            check(argv.get(0).equals(CTL), "every call goes through the controller");
            String key = argv.size() > 1 && argv.get(1).equals("cli") ? argv.get(2) + " " + argv.get(3) : argv.get(1);
            Deque<Object> queue = answers.get(key);
            if (queue == null || queue.isEmpty()) throw new AssertionError("unexpected call " + argv);
            Object next = queue.size() > 1 ? queue.poll() : queue.peek();
            if (next instanceof IOException) throw (IOException) next;
            if (next instanceof T3EngineBackend.Result) return (T3EngineBackend.Result) next;
            return ok(next.toString());
        }

        int count(String key) {
            int n = 0;
            for (List<String> c : calls) {
                String k = c.size() > 1 && c.get(1).equals("cli") ? c.get(2) + " " + c.get(3) : c.get(1);
                if (k.equals(key)) n++;
            }
            return n;
        }
    }

    static T3EngineBackend.Result ok(String out) { return new T3EngineBackend.Result(0, out, ""); }
    static T3EngineBackend.Result fail(String err) { return new T3EngineBackend.Result(1, "", err); }
    static final String RUNNING = "PID=4242 HTTP=200\nVmRSS: 1000 kB\nMemAvailable: 9 kB\n";
    static final String STOPPED = "stopped\nMemAvailable: 9 kB\n";

    static T3EngineBackend backend(Fake fake) {
        T3EngineBackend.Config config = new T3EngineBackend.Config();
        config.pollMs = 1;
        config.turnTimeoutMs = 60_000;
        return new T3EngineBackend(config, fake, clock::get, millis -> clock.addAndGet(millis));
    }

    static File temp;

    static T3EngineManager manager(File dir, Fake fake) throws Exception {
        return new T3EngineManager(new HaiproStateFile(dir, "engine", T3EngineManager.VERSION),
                new HaiproStateFile(dir, "t3-threads", T3EngineManager.VERSION), backend(fake), clock::get);
    }

    public static void main(String[] args) throws Exception {
        temp = Files.createTempDirectory("haipro-engine").toFile();
        defaultIsAgy();
        switching();
        ownership();
        lifecycle();
        streaming();
        realProcess();
        System.out.println("HaiproEngineTest passed (" + checks + " checks)");
    }

    /** No manager, no switch: every routing question answers agy / not T3, so the default path is the old one. */
    static void defaultIsAgy() throws Exception {
        T3EngineManager.install(null);
        check(!T3EngineManager.t3Active(), "no manager: new conversations stay on agy");
        check(!T3EngineManager.ownedByT3(THREAD), "no manager: no conversation is T3's");
        check(HaiproControl.ACTIONS.containsAll(T3EngineManager.ACTIONS), "engine actions registered");
        // No chat side installed (host, or before TaskBroker starts): the routing points get null / nothing.
        T3EngineManager.chat = null;
        check(T3EngineManager.chatControl("thread/start", new JSONObject()) == null, "no chat side: control falls through");
        check(T3EngineManager.chatRpc("thread/read", new JSONObject().put("threadId", THREAD)) == null, "no chat side: rpc falls through");
        check(T3EngineManager.chatActiveTurn(THREAD).isEmpty(), "no chat side: no active turn");
        T3EngineManager.chatRestoreViews();
        List<String> seen = new ArrayList<>();
        T3EngineManager.chat = new T3EngineManager.Chat() {
            public JSONObject control(String method, JSONObject params) { seen.add("control:" + method); return new JSONObject().put("t3", true); }
            public JSONObject rpc(String method, JSONObject params) { seen.add("rpc:" + method); return null; }
            public void restoreViews() { seen.add("restore"); }
            public String activeTurn(String thread) { return "turn-1"; }
        };
        check(T3EngineManager.chatControl("thread/start", null).getBoolean("t3") && T3EngineManager.chatRpc("x", null) == null, "chat side delegated");
        T3EngineManager.chatRestoreViews();
        check("turn-1".equals(T3EngineManager.chatActiveTurn(THREAD)) && seen.equals(List.of("control:thread/start", "rpc:x", "restore")), "every hook reaches the chat side");
        T3EngineManager.chat = null;
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new HaiproWorkItemsTest.Memory(),
                (m, u, h, b) -> { throw new IOException("offline"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject());
        rejects("ENGINE_UNAVAILABLE", () -> control.control(new JSONObject().put("op", "haipro").put("action", "engine/status")));

        // Installed but never switched: still agy, with no T3 call at all for routing.
        File dir = new File(temp, "default");
        Fake fake = new Fake().on("status", RUNNING);
        T3EngineManager m = manager(dir, fake);
        control.attachEngine(m);
        check(T3EngineManager.shared() == m, "attach installs the routing manager");
        check(!T3EngineManager.t3Active() && !T3EngineManager.ownedByT3(THREAD), "fresh install routes nothing to T3");
        check(fake.calls.isEmpty(), "routing questions never call the controller");
        JSONObject status = control.control(new JSONObject().put("op", "haipro").put("action", "engine/status"));
        check("agy".equals(status.getString("engine")) && "agy".equals(status.getString("default")), "status: agy by default");
        check(status.getJSONObject("t3").getBoolean("running") && status.getJSONObject("t3").getInt("port") == 13774, "status: T3 health and port");
        check(status.getJSONObject("t3").getLong("pid") == 4242 && status.getJSONObject("t3").getLong("checkedAt") == clock.get(), "status: pid and check time");
        check(status.getJSONArray("options").length() == 2 && status.getJSONArray("options").getJSONObject(1).getBoolean("ready"), "status: both options, t3 ready");
        check(!new File(dir, "engine.json").exists(), "status writes nothing");
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("op", "haipro").put("action", "engine/status").put("x", 1)));
        JSONObject cached = m.control("engine/status", new JSONObject().put("refresh", false));
        check(fake.count("status") == 1 && cached.getJSONObject("t3").getBoolean("running"), "refresh:false reuses the last check");
        T3EngineManager.install(null);
    }

    static void switching() throws Exception {
        File dir = new File(temp, "switch");
        // Not installed: refuse, write nothing.
        Fake missing = new Fake();
        missing.missing = true;
        T3EngineManager absent = manager(dir, missing);
        JSONObject status = absent.status(true);
        check(!status.getJSONObject("t3").getBoolean("installed") && "T3_ENGINE_NOT_INSTALLED".equals(status.getJSONObject("t3").getString("error")), "missing controller reported");
        check(!status.getJSONArray("options").getJSONObject(1).getBoolean("available"), "t3 option unavailable without the engine");
        rejects("T3_ENGINE_NOT_INSTALLED", () -> absent.set(new JSONObject().put("engine", "t3")));
        check(!new File(dir, "engine.json").exists(), "refused switch writes nothing");

        // Stopped, no autoStart: unreachable, nothing written, never started.
        Fake stopped = new Fake().on("status", STOPPED);
        T3EngineManager m = manager(dir, stopped);
        rejects("T3_ENGINE_UNREACHABLE", () -> m.control("engine/set", new JSONObject().put("engine", "t3")));
        check(stopped.count("start") == 0 && !new File(dir, "engine.json").exists(), "no autoStart: no start, no write");
        rejects("ENGINE_INVALID", () -> m.control("engine/set", new JSONObject().put("engine", "codex")));
        rejects("ENGINE_INVALID", () -> m.control("engine/set", new JSONObject()));
        rejects("ENGINE_AUTOSTART_INVALID", () -> m.control("engine/set", new JSONObject().put("engine", "t3").put("autoStart", "yes")));
        rejects("UNSUPPORTED_PARAMETER", () -> m.control("engine/set", new JSONObject().put("engine", "t3").put("port", 1)));

        // autoStart: start, re-check, then record 0600.
        Fake starts = new Fake().on("status", STOPPED, RUNNING).on("start", "HTTP 200 in 3.10 s");
        T3EngineManager s = manager(dir, starts);
        JSONObject set = s.control("engine/set", new JSONObject().put("engine", "t3").put("autoStart", true));
        check(starts.count("start") == 1 && "t3".equals(set.getString("engine")) && set.getBoolean("changed"), "autoStart brings T3 up and switches");
        check(set.getBoolean("autoStart") && set.getLong("updatedAt") == clock.get(), "autoStart and time recorded");
        File engineJson = new File(dir, "engine.json");
        check(engineJson.isFile(), "engine.json written");
        check("rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(engineJson.toPath()))), "engine.json is 0600");
        check("t3".equals(new JSONObject(new String(Files.readAllBytes(engineJson.toPath()), StandardCharsets.UTF_8)).getString("engine")), "engine.json content");
        T3EngineManager.install(s);
        check(T3EngineManager.t3Active(), "switch on: new conversations go to T3");

        // Reloaded from disk: still t3.
        Fake later = new Fake();
        T3EngineManager reloaded = manager(dir, later);
        check("t3".equals(reloaded.engine()), "switch survives a broker restart");

        // Back to agy: instant, no T3 call even when T3 is gone.
        Fake gone = new Fake();
        gone.missing = true;
        T3EngineManager back = manager(dir, gone);
        T3EngineManager.install(back);
        long before = gone.calls.size();
        JSONObject rolled = back.set(new JSONObject().put("engine", "agy"));
        check("agy".equals(rolled.getString("engine")) && gone.calls.size() == before, "rollback to agy never calls T3");
        check(!T3EngineManager.t3Active(), "rolled back: new conversations go to agy");
        check(manager(dir, new Fake()).engine().equals("agy"), "rollback recorded");

        // A damaged engine.json is preserved and the switch reads agy.
        Files.write(engineJson.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        check("agy".equals(manager(dir, new Fake()).engine()), "damaged settings fall back to agy");
        T3EngineManager.install(null);
    }

    static void ownership() throws Exception {
        File dir = new File(temp, "owned");
        T3EngineManager m = manager(dir, new Fake().on("status", RUNNING));
        T3EngineManager.install(m);
        check(!m.owns(THREAD), "nothing owned at first");
        m.register(THREAD);
        check(m.owns(THREAD) && T3EngineManager.ownedByT3(THREAD) && m.t3Thread(THREAD).isEmpty(), "registered, unbound");
        rejects("THREAD_ALREADY_BOUND", () -> m.register(THREAD));
        rejects("INVALID_THREAD_ID", () -> m.register("../../etc"));
        check(!m.owns("not-a-uuid"), "invalid ids are never owned");
        m.bind(THREAD, "t3-thread-1");
        m.bind(THREAD, "t3-thread-1");
        check("t3-thread-1".equals(m.t3Thread(THREAD)), "bound to its T3 thread");
        rejects("THREAD_ALREADY_BOUND", () -> m.bind(THREAD, "t3-thread-2"));
        rejects("T3_ENGINE_THREAD_INVALID", () -> m.bind(THREAD, "--help"));
        rejects("THREAD_NOT_T3", () -> m.bind(THREAD2, "t3-thread-2"));
        m.register(THREAD2);
        check(m.ownedThreads().equals(List.of(THREAD, THREAD2)), "owned threads listed");
        T3EngineManager reloaded = manager(dir, new Fake());
        check(reloaded.owns(THREAD) && "t3-thread-1".equals(reloaded.t3Thread(THREAD)), "ownership persists");
        check("rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(new File(dir, "t3-threads.json").toPath()))), "t3-threads.json is 0600");
        m.markRemoved(THREAD, "archive");
        check(!m.owns(THREAD) && m.ownedThreads().equals(List.of(THREAD2)), "archived: no longer routed");
        m.markRemoved(THREAD2, "delete");
        check(!m.owns(THREAD2) && !new String(Files.readAllBytes(new File(dir, "t3-threads.json").toPath()), StandardCharsets.UTF_8).contains(THREAD2), "deleted: record dropped");
        rejects("REMOVAL_TARGET_INVALID", () -> m.markRemoved(THREAD, "purge"));
        check(m.status(true).getJSONObject("t3").getInt("conversations") == 0, "status counts live conversations");
        T3EngineManager.install(null);
    }

    static String show(String status, String latest, Object active, int items, String... messages) throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i + 2 < messages.length + 1; i += 3)
            rows.put(new JSONObject().put("role", messages[i]).put("runId", messages[i + 1]).put("text", messages[i + 2]));
        return new JSONObject().put("thread", new JSONObject().put("threadId", "t3-a").put("status", status).put("latestRunId", latest)
                .put("activeRunId", active == null ? JSONObject.NULL : active).put("itemCount", items)).put("messages", rows).toString();
    }

    static void lifecycle() throws Exception {
        Fake fake = new Fake()
                .on("thread list", "[{\"threadId\":\"t3-a\",\"title\":\"A\",\"status\":\"completed\"}]")
                .on("thread start", "{\"threadId\":\"t3-new\"}")
                .on("thread show", show("completed", "r1", null, 2, "user", "r1", "hi", "assistant", "r1", "hello"))
                .on("thread send", "{\"queued\":true}")
                .on("thread stop", "")
                .on("thread rename", "")
                .on("thread archive", "");
        T3EngineBackend b = backend(fake);
        JSONArray listed = b.listThreads();
        check(listed.length() == 1 && "t3-a".equals(listed.getJSONObject(0).getString("threadId")), "list threads");
        check(fake.calls.get(0).equals(List.of(CTL, "cli", "thread", "list", "--json")), "list argv");
        b.config.project = "/t3-home/work";
        b.listThreads();
        check(fake.calls.get(1).containsAll(List.of("--project", "/t3-home/work")), "list in the configured project");
        b.config.project = "";

        String id = b.createThread("Plan the week", "Plan my week\nplease");
        check("t3-new".equals(id), "create returns the T3 id");
        List<String> argv = fake.calls.get(fake.calls.size() - 1);
        check(argv.equals(List.of(CTL, "cli", "thread", "start", "--json", "--title", "Plan the week", "/workspace", "-")), "create argv: title, project, stdin");
        check("Plan my week\nplease".equals(fake.stdins.get(fake.stdins.size() - 1)), "message only on stdin");
        b.config.provider = "codex";
        b.config.model = "gpt-5.5";
        b.createThread("", "x");
        check(fake.calls.get(fake.calls.size() - 1).containsAll(List.of("--provider", "codex", "--model", "gpt-5.5")), "provider and model passed");
        b.config.provider = "";
        b.config.model = "";

        JSONObject read = b.readThread("t3-a", 500);
        check(read.getJSONArray("messages").length() == 2, "read messages");
        check(fake.calls.get(fake.calls.size() - 1).equals(List.of(CTL, "cli", "thread", "show", "--json", "--messages", "200", "t3-a")), "read argv, bounded count");
        JSONArray turns = T3EngineBackend.turns(read.getJSONArray("messages"));
        check(turns.length() == 1 && turns.getJSONObject(0).getJSONArray("items").length() == 2, "messages map to one native turn");
        check("userMessage".equals(turns.getJSONObject(0).getJSONArray("items").getJSONObject(0).getString("type"))
                && "hello".equals(turns.getJSONObject(0).getJSONArray("items").getJSONObject(1).getString("text")), "native item shapes");

        b.send("t3-a", "next");
        check(fake.calls.get(fake.calls.size() - 1).equals(List.of(CTL, "cli", "thread", "send", "--json", "t3-a", "-")) && "next".equals(fake.stdins.get(fake.stdins.size() - 1)), "send argv + stdin");
        b.interrupt("t3-a");
        check(fake.calls.get(fake.calls.size() - 1).equals(List.of(CTL, "cli", "thread", "stop", "t3-a")), "interrupt argv");
        b.rename("t3-a", "New title");
        check(fake.calls.get(fake.calls.size() - 1).equals(List.of(CTL, "cli", "thread", "rename", "t3-a", "New title")), "rename argv");
        b.archive("t3-a");
        check(fake.calls.get(fake.calls.size() - 1).equals(List.of(CTL, "cli", "thread", "archive", "t3-a")), "archive argv");

        // Argument defence: nothing reaches the controller.
        int before = fake.calls.size();
        rejects("T3_ENGINE_THREAD_INVALID", () -> b.send("--help", "x"));
        rejects("T3_ENGINE_THREAD_INVALID", () -> b.send("a b", "x"));
        rejects("T3_ENGINE_THREAD_INVALID", () -> b.readThread("$(reboot)", 1));
        rejects("T3_ENGINE_TEXT_INVALID", () -> b.send("t3-a", "   "));
        rejects("T3_ENGINE_TITLE_INVALID", () -> b.rename("t3-a", "two\nlines"));
        rejects("T3_ENGINE_TITLE_INVALID", () -> b.rename("t3-a", "--force"));
        rejects("T3_ENGINE_TITLE_INVALID", () -> b.rename("t3-a", "x".repeat(121)));
        b.config.project = "a;rm";
        rejects("T3_ENGINE_CONFIG_INVALID", () -> b.listThreads());
        b.config.project = "";
        check(fake.calls.size() == before, "invalid arguments never run anything");

        // Error codes come through.
        Fake errors = new Fake().on("thread stop", fail("error: unknown subcommand 'stop'"))
                .on("thread send", fail("T3 is not running"))
                .on("thread show", ok("not json"), ok("[1]"))
                .on("thread list", ok("{}"))
                .on("thread rename", fail("Thread not found: t3-x"))
                .on("thread archive", fail("boom"));
        T3EngineBackend e = backend(errors);
        rejects("T3_ENGINE_UNSUPPORTED", () -> e.interrupt("t3-a"));
        rejects("T3_ENGINE_UNAVAILABLE", () -> e.send("t3-a", "x"));
        rejects("T3_ENGINE_BAD_OUTPUT", () -> e.readThread("t3-a", 1));
        rejects("T3_ENGINE_BAD_OUTPUT", () -> e.readThread("t3-a", 1));
        rejects("T3_ENGINE_BAD_OUTPUT", () -> e.listThreads());
        rejects("T3_ENGINE_THREAD_NOT_FOUND", () -> e.rename("t3-x", "t"));
        rejects("T3_ENGINE_FAILED", () -> e.archive("t3-a"));
        Fake noisy = new Fake().on("thread list", "warn: cache cold\n[{\"threadId\":\"t3-z\"}]");
        check(backend(noisy).listThreads().length() == 1, "a log line before the JSON is tolerated");

        // Health: HTTP not 200, and a failing controller.
        JSONObject h = backend(new Fake().on("status", "PID=7 HTTP=503\n")).health();
        check(!h.getBoolean("running") && h.getInt("http") == 503 && "T3_ENGINE_HTTP_UNAVAILABLE".equals(h.getString("error")), "unhealthy HTTP");
        JSONObject h2 = backend(new Fake().on("status", fail("boom"))).health();
        check(h2.getBoolean("installed") && !h2.getBoolean("running") && "T3_ENGINE_FAILED".equals(h2.getString("error")), "failing controller");
        JSONObject h3 = backend(new Fake().on("status", STOPPED)).health();
        check(h3.getBoolean("installed") && !h3.getBoolean("running") && !h3.has("error"), "stopped is not an error");
        rejects("T3_ENGINE_FAILED", () -> backend(new Fake().on("start", fail("T3 startup failed"))).start());
    }

    static class Recorder implements T3EngineBackend.Listener {
        final List<String> events = new ArrayList<>();
        String bound = "";
        @Override public void bound(String t3Thread) { bound = t3Thread; events.add("bound:" + t3Thread); }
        @Override public void status(String status) { events.add("status:" + status); }
        @Override public void reply(String delta, String full, boolean replace) { events.add((replace ? "replace:" : "delta:") + delta); }
    }

    static void streaming() throws Exception {
        // A new conversation: start creates the thread, the reply streams in, the run settles.
        Fake fresh = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}")
                .on("thread show",
                        show("running", "r1", "r1", 1, "user", "r1", "hi"),
                        show("running", "r1", "r1", 2, "user", "r1", "hi", "assistant", "r1", "Hel"),
                        show("running", "r1", "r1", 2, "user", "r1", "hi", "assistant", "r1", "Hello"),
                        show("completed", "r1", null, 2, "user", "r1", "hi", "assistant", "r1", "Hello!"));
        Recorder rec = new Recorder();
        T3EngineBackend.Outcome done = backend(fresh).run("", "Hi", "hi", rec, () -> false);
        check("completed".equals(done.status) && "Hello!".equals(done.reply) && "t3-a".equals(done.t3Thread), "fresh turn completes");
        check(rec.events.equals(List.of("bound:t3-a", "status:running", "delta:Hel", "delta:lo", "delta:!", "status:completed")), "deltas stream in order: " + rec.events);
        check(fresh.count("thread send") == 0, "the first turn rides on start");

        // An existing thread: the old run is ignored, only the new run's text is reported.
        Fake existing = new Fake().on("thread send", "{}")
                .on("thread show",
                        show("completed", "r0", null, 2, "user", "r0", "old", "assistant", "r0", "old reply"),
                        show("completed", "r0", null, 2, "user", "r0", "old", "assistant", "r0", "old reply"),
                        show("running", "r1", "r1", 3, "user", "r0", "old", "assistant", "r0", "old reply", "user", "r1", "new"),
                        show("completed", "r1", null, 4, "user", "r0", "old", "assistant", "r0", "old reply", "user", "r1", "new", "assistant", "r1", "fresh"));
        Recorder rec2 = new Recorder();
        T3EngineBackend.Outcome next = backend(existing).run("t3-a", "", "new", rec2, () -> false);
        check("completed".equals(next.status) && "fresh".equals(next.reply), "existing thread: new run's reply only");
        check(rec2.events.get(0).equals("bound:t3-a") && rec2.events.contains("delta:fresh") && !rec2.events.toString().contains("old reply"), "old run never streamed");
        check(existing.count("thread send") == 1 && "new".equals(existing.stdins.get(1)), "existing thread sends on stdin");

        // A rewritten reply is reported as a replacement.
        Fake rewrite = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}")
                .on("thread show",
                        show("running", "r1", "r1", 2, "user", "r1", "q", "assistant", "r1", "Draft"),
                        show("completed", "r1", null, 2, "user", "r1", "q", "assistant", "r1", "Final"));
        Recorder rec3 = new Recorder();
        backend(rewrite).run("", "q", "q", rec3, () -> false);
        check(rec3.events.contains("replace:Final"), "rewrite reported as replace");

        // Cancel: stop is sent once and the run ends interrupted.
        Fake cancel = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}").on("thread stop", "")
                .on("thread show",
                        show("running", "r1", "r1", 2, "user", "r1", "q", "assistant", "r1", "Work"),
                        show("interrupted", "r1", null, 2, "user", "r1", "q", "assistant", "r1", "Work"));
        AtomicBoolean stop = new AtomicBoolean(false);
        Recorder rec4 = new Recorder() {
            @Override public void reply(String delta, String full, boolean replace) { super.reply(delta, full, replace); stop.set(true); }
        };
        T3EngineBackend.Outcome stopped = backend(cancel).run("", "q", "q", rec4, stop::get);
        check("interrupted".equals(stopped.status) && cancel.count("thread stop") == 1 && "Work".equals(stopped.reply), "cancel stops the run once");

        // Cancel on a CLI without stop: still ends, interrupted, code kept.
        Fake noStop = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}").on("thread stop", fail("unknown command"))
                .on("thread show", show("running", "r1", "r1", 1, "user", "r1", "q"));
        T3EngineBackend.Outcome unsupported = backend(noStop).run("", "q", "q", new Recorder(), () -> true);
        check("interrupted".equals(unsupported.status) && "T3_ENGINE_UNSUPPORTED".equals(unsupported.error), "unsupported stop reported");

        // Failure and timeout.
        Fake failed = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}")
                .on("thread show", show("failed", "r1", null, 1, "user", "r1", "q"));
        T3EngineBackend.Outcome f = backend(failed).run("", "q", "q", new Recorder(), () -> false);
        check("failed".equals(f.status) && "T3_ENGINE_RUN_FAILED".equals(f.error), "failed run");
        Fake slow = new Fake().on("thread start", "{\"threadId\":\"t3-a\"}").on("thread stop", "")
                .on("thread show", show("running", "r1", "r1", 1, "user", "r1", "q"));
        T3EngineBackend sb = backend(slow);
        sb.config.pollMs = 10_000;
        sb.config.turnTimeoutMs = 25_000;
        T3EngineBackend.Outcome t = sb.run("", "q", "q", new Recorder(), () -> false);
        check("failed".equals(t.status) && "T3_ENGINE_TIMEOUT".equals(t.error) && slow.count("thread stop") == 1, "timeout stops the run");
        rejects("T3_ENGINE_BAD_OUTPUT", () -> backend(new Fake().on("thread start", "{\"ok\":true}")).run("", "q", "q", new Recorder(), () -> false));

        check(T3EngineBackend.settled("completed") && !T3EngineBackend.settled("running") && !T3EngineBackend.settled("waiting"), "settled statuses");
    }

    /** The real process runner against a mock controller script: argv, stdin, exit codes, timeout. */
    static void realProcess() throws Exception {
        if (!new File("/bin/sh").canExecute()) return;
        File script = new File(temp, "mock-ctl.sh");
        Files.write(script.toPath(), ("#!/bin/sh\n"
                + "case \"$1 $2 $3 $4\" in\n"
                + "  'status   ') echo 'PID=99 HTTP=200' ;;\n"
                + "  'cli thread start --json') body=$(cat); printf '{\"threadId\":\"t3-%s\"}\\n' \"$(printf %s \"$body\" | wc -c | tr -d ' ')\" ;;\n"
                + "  'cli thread list --json') echo '[]' ;;\n"
                + "  'cli thread stop t3-a') echo 'error: unknown subcommand' >&2; exit 3 ;;\n"
                + "  'cli thread show --json') sleep 5 ;;\n"
                + "  *) echo \"unexpected $*\" >&2; exit 9 ;;\n"
                + "esac\n").getBytes(StandardCharsets.UTF_8));
        check(script.setExecutable(true), "mock controller executable");
        T3EngineBackend.Config config = new T3EngineBackend.Config();
        config.ctl = script.getPath();
        config.callTimeoutMs = 600;
        T3EngineBackend b = new T3EngineBackend(config);
        check(b.health().getBoolean("running"), "real runner: health");
        check("t3-11".equals(b.createThread("", "hello world")), "real runner: stdin reaches the child ('hello world' = 11 bytes)");
        check(b.createThread("", "$(touch /tmp/pwned) ; `id`").startsWith("t3-"), "shell metacharacters are inert data");
        check(b.listThreads().length() == 0, "real runner: list");
        rejects("T3_ENGINE_UNSUPPORTED", () -> b.interrupt("t3-a"));
        long started = System.nanoTime();
        rejects("T3_ENGINE_TIMEOUT", () -> b.readThread("t3-a", 1));
        check((System.nanoTime() - started) / 1_000_000 < 4_000, "a hung child is killed at its deadline");
        config.ctl = new File(temp, "absent.sh").getPath();
        check(!new T3EngineBackend(config).health().getBoolean("installed"), "real runner: missing controller");
    }
}
