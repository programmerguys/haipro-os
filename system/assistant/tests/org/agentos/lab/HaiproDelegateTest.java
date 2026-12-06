package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro delegated Mac work: `delegate/*` RPCs over signed synchronous calls to two machines, the phone's task record,
 * `delegate.result` events pulled with `remote/events/poll`, idempotent closing, and the Single Chat wake through the
 * real event bus (one-shot wait, delivery again after a race, wake job created).
 */
public final class HaiproDelegateTest {
    private static int checks;
    static final String A = "aaaaaaaa-0000-4000-8000-0000000000a1";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** Test-only shared secrets (32+ characters); production secrets come from env or owner-only files. */
    static final String HEX_DIGITS = "0123456789abcdef";
    static final String MINI_SECRET = HEX_DIGITS + HEX_DIGITS, AIR_SECRET = new StringBuilder(MINI_SECRET).reverse().toString();
    static final Map<String, String> ENV = Map.of("HAIPRO_NODE_MAC_MINI_SECRET", MINI_SECRET, "HAIPRO_NODE_MACBOOK_AIR_SECRET", AIR_SECRET,
            "HAIPRO_NODE_LINUX_SECRET", MINI_SECRET);
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String WORK = "/srv/work";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    /**
     * One Mac running the reference bridge protocol: verifies every signed request, answers delegate.* synchronously
     * with a signed RESPONSE envelope and serves its durable event queue the way haipro-node-bridge.py does.
     */
    static final class FakeMac {
        final String id;
        final byte[] secret;
        final Map<String, JSONObject> tasks = new LinkedHashMap<>();
        final List<String> queue = new ArrayList<>();
        boolean tamper, mismatch, offline;
        /** The input of the latest delegate.start, as the machine received it. */
        JSONObject lastStart;
        int calls;

        FakeMac(String id, String secret) { this.id = id; this.secret = secret.getBytes(StandardCharsets.UTF_8); }

        RemoteNodeBridge.Response handle(String method, String pathAndQuery, Map<String, String> headers, byte[] body) throws Exception {
            if (offline) throw new IOException("REMOTE_NODE_UNREACHABLE");
            RemoteNodeBridge.verify(secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, pathAndQuery, body, clock.get());
            check(id.equals(headers.get("X-HaiPro-Node")), "Requests name the node");
            if (method.equals("GET") && pathAndQuery.startsWith("/v1/events?")) return events(pathAndQuery);
            calls++;
            JSONObject request = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONObject input = request.getJSONObject("input");
            JSONObject result;
            switch (request.getString("task")) {
                case "delegate.start" -> {
                    lastStart = new JSONObject(input.toString());
                    String cwd = input.optString("cwd", WORK);
                    if (!cwd.equals(WORK) && !cwd.startsWith(WORK + "/")) return new RemoteNodeBridge.Response(403, "{\"error\":\"CWD_NOT_ALLOWED\"}");
                    String runner = input.optString("runner");
                    if (!runner.isEmpty() && !runner.equals("claude") && !runner.equals("codex"))
                        return new RemoteNodeBridge.Response(403, "{\"error\":\"RUNNER_NOT_ALLOWED\"}");
                    // The reference bridge: with no runner and no "cli" backend the run goes to the Mac's T3 Server (queued first).
                    boolean t3 = runner.isEmpty() && !"cli".equals(input.optString("backend"));
                    String provider = input.optString("provider", runner);
                    if ("auto".equals(provider)) provider = "claude";
                    JSONObject row = new JSONObject().put("taskId", input.getString("taskId")).put("nodeId", id).put("title", input.getString("title"))
                            .put("runner", runner.isEmpty() ? provider : runner).put("cwd", cwd).put("status", t3 ? "queued" : "running").put("summary", "")
                            .put("elapsedMs", 0).put("startedAt", clock.get()).put("backend", t3 ? "t3" : "cli").put("provider", provider)
                            .put("model", input.optString("model", "auto".equals(input.optString("provider")) ? "claude-opus-5-5" : ""))
                            .put("effort", input.optString("effort"));
                    if (t3) row.put("remoteThreadId", "thread-" + input.getString("taskId").substring(3, 11));
                    tasks.put(row.getString("taskId"), row);
                    result = new JSONObject(row.toString());
                }
                case "delegate.status" -> {
                    JSONObject row = tasks.get(input.getString("taskId"));
                    if (row == null) return new RemoteNodeBridge.Response(404, "{\"error\":\"DELEGATE_UNKNOWN\"}");
                    if (row.getString("status").equals("queued")) row.put("status", "running");
                    result = new JSONObject(row.toString()).put("outputTail", "step 3 of 5").put("summary", "step 3 of 5")
                            .put("elapsedMs", clock.get() - row.getLong("startedAt"));
                }
                case "delegate.list" -> {
                    JSONArray rows = new JSONArray();
                    for (JSONObject row : tasks.values()) rows.put(new JSONObject(row.toString()));
                    result = new JSONObject().put("nodeId", id).put("tasks", rows);
                }
                case "delegate.cancel" -> {
                    JSONObject row = tasks.get(input.getString("taskId"));
                    finish(row.getString("taskId"), "cancelled", "cancelled on request");
                    result = new JSONObject(row.toString());
                }
                default -> { return new RemoteNodeBridge.Response(403, "{\"error\":\"TASK_NOT_ALLOWED\"}"); }
            }
            String requestId = mismatch ? "rt_000000000000000000000000" : request.getString("taskId");
            String payload = new JSONObject().put("node", id).put("requestId", requestId).put("task", request.getString("task")).put("result", result).toString();
            String timestamp = Long.toString(clock.get() / 1000);
            String signature = RemoteNodeBridge.signature(secret, timestamp, "RESPONSE", "/v1/tasks/dispatch", payload.getBytes(StandardCharsets.UTF_8));
            if (tamper) payload = payload.replace("running", "complete");
            return new RemoteNodeBridge.Response(200, new JSONObject().put("accepted", true).put("taskId", request.getString("taskId"))
                    .put("result", new JSONObject().put("payload", payload).put("timestamp", timestamp).put("signature", signature)).toString());
        }

        /** The bridge's DelegateExecutor.emit: a terminal state plus one queued `delegate.result` event. */
        void finish(String taskId, String status, String summary) throws Exception {
            JSONObject row = tasks.get(taskId);
            row.put("status", status).put("summary", summary).put("elapsedMs", clock.get() - row.getLong("startedAt"));
            queue.add(new JSONObject().put("eventId", "dlg-" + taskId + "-" + status).put("kind", "event").put("node", id).put("topic", "delegate.result")
                    .put("summary", row.getString("title") + ": " + status).put("data", new JSONObject().put("taskId", taskId).put("nodeId", id)
                            .put("title", row.getString("title")).put("status", status).put("summary", summary).put("elapsedMs", row.getLong("elapsedMs"))
                            .put("runner", row.getString("runner")).put("remoteThreadId", row.optString("remoteThreadId"))
                            .put("exitCode", status.equals("completed") ? 0 : 1)).toString());
        }

        /** A foreign event body signed with this Mac's key (used to test that only the owning node may close a task). */
        void forge(String body) { queue.add(body); }

        RemoteNodeBridge.Response events(String path) throws Exception {
            String query = path.substring(path.indexOf('?') + 1);
            long after = Long.parseLong(query.replaceAll("after=([0-9]+).*", "$1"));
            String timestamp = Long.toString(clock.get() / 1000);
            JSONArray events = new JSONArray();
            for (int i = (int) after; i < queue.size(); i++) {
                String body = queue.get(i);
                events.put(new JSONObject().put("seq", i + 1).put("timestamp", timestamp).put("body", body)
                        .put("signature", RemoteNodeBridge.signature(secret, timestamp, "POST", "/v1/ingest", body.getBytes(StandardCharsets.UTF_8))));
            }
            String payload = new JSONObject().put("node", id).put("after", after).put("events", events)
                    .put("nextCursor", Math.max(after, queue.size())).put("head", queue.size()).toString();
            return new RemoteNodeBridge.Response(200, new JSONObject().put("payload", payload).put("timestamp", timestamp)
                    .put("signature", RemoteNodeBridge.signature(secret, timestamp, "RESPONSE", path, payload.getBytes(StandardCharsets.UTF_8))).toString());
        }
    }

    static JSONObject config() throws Exception {
        JSONArray delegateTasks = new JSONArray().put("delegate.start").put("delegate.status").put("delegate.list").put("delegate.cancel");
        return new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("delegateDefaultNode", "mac-mini")
                .put("trustedHosts", new JSONArray().put("mac-mini.example.net").put("air.example.net").put("linux.example.net"))
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("id", "linux-box").put("label", "Linux box").put("url", "http://linux.example.net:8787")
                                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_NODE_LINUX_SECRET"))
                        .put(new JSONObject().put("id", "macbook-air").put("label", "MacBook Air").put("url", "http://air.example.net:8787")
                                .put("labels", new JSONArray().put("portable")).put("tasks", delegateTasks).put("secretEnv", "HAIPRO_NODE_MACBOOK_AIR_SECRET"))
                        .put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("url", "http://mac-mini.example.net:8787")
                                .put("labels", new JSONArray().put("always-on").put("gpu")).put("tasks", delegateTasks).put("pollSeconds", 60)
                                .put("secretEnv", "HAIPRO_NODE_MAC_MINI_SECRET")));
    }

    public static void main(String[] args) throws Exception {
        FakeMac mini = new FakeMac("mac-mini", MINI_SECRET), air = new FakeMac("macbook-air", AIR_SECRET);
        Map<String, FakeMac> macs = new HashMap<>(Map.of("mac-mini.example.net", mini, "air.example.net", air));
        RemoteNodeBridge.Transport transport = (method, url, headers, body) -> {
            FakeMac mac = macs.get(url.getHost());
            if (mac == null) throw new IOException("connection refused");
            try { return mac.handle(method, url.getRawPath() + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery()), headers, body); }
            catch (IOException | RuntimeException passthrough) { throw passthrough; }
            catch (Exception other) { throw new IOException(other.getMessage()); }
        };
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        RemoteNodeBridge.Publisher publisher = (source, fields) -> ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(HaiproDelegateTest::config, ENV::get, new Memory(), transport, clock::get, items);
        Memory store = new Memory();
        RemoteDelegateManager manager = new RemoteDelegateManager(store, remote, publisher, RemoteDelegateManager.busWaker(bus), clock::get);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, publisher);
        control.attachDelegates(manager);

        // ---- delegate/nodes: both Macs, labels, default; the Linux box (no delegate tasks) is not offered.
        JSONObject nodes = control.control(new JSONObject().put("action", "delegate/nodes"));
        JSONArray rows = nodes.getJSONArray("nodes");
        check(rows.length() == 2 && rows.getJSONObject(0).getString("id").equals("macbook-air") && rows.getJSONObject(1).getString("id").equals("mac-mini"),
                "delegate/nodes lists the two Macs in config order");
        check(nodes.getString("defaultNode").equals("mac-mini") && rows.getJSONObject(1).getBoolean("default") && !rows.getJSONObject(0).getBoolean("default"),
                "delegateDefaultNode picks the Mac mini");
        check(rows.getJSONObject(1).getJSONArray("labels").getString(0).equals("always-on") && rows.getJSONObject(0).getJSONArray("labels").getString(0).equals("portable")
                && rows.getJSONObject(1).getBoolean("secretReady") && rows.getJSONObject(1).getInt("pollSeconds") == 60
                && rows.getJSONObject(1).getJSONArray("tasks").length() == 4, "Node rows carry labels, readiness, poll cadence and delegate tasks");
        check(!nodes.toString().contains(MINI_SECRET) && !nodes.toString().contains(AIR_SECRET), "No secret in delegate/nodes");
        rejects("REMOTE_NODE_LABELS_INVALID", () -> RemoteNodeBridge.node(new JSONObject().put("id", "x").put("url", "https://x.example.net")
                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_X").put("labels", new JSONArray().put("Bad Label")), java.util.Set.of()));

        // ---- delegate/start: refusals first.
        JSONObject base = new JSONObject().put("action", "delegate/start").put("title", "Fix the flaky test").put("prompt", "Make CI green").put("runner", "claude");
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject(base.toString()).put("shell", "rm -rf /")));
        rejects("DELEGATE_TITLE_INVALID", () -> control.control(new JSONObject(base.toString()).put("title", "")));
        rejects("DELEGATE_PROMPT_INVALID", () -> control.control(new JSONObject(base.toString()).put("prompt", "x".repeat(16_001))));
        rejects("DELEGATE_RUNNER_INVALID", () -> control.control(new JSONObject(base.toString()).put("runner", "../bin/sh")));
        rejects("DELEGATE_CWD_INVALID", () -> control.control(new JSONObject(base.toString()).put("cwd", "relative")));
        rejects("DELEGATE_THREAD_INVALID", () -> control.control(new JSONObject(base.toString()).put("notifyThreadId", "main")));
        rejects("DELEGATE_TIMEOUT_INVALID", () -> control.control(new JSONObject(base.toString()).put("timeoutSec", 5)));
        rejects("DELEGATE_NODE_NOT_ENABLED", () -> control.control(new JSONObject(base.toString()).put("nodeId", "linux-box")));
        rejects("REMOTE_NODE_NOT_FOUND", () -> control.control(new JSONObject(base.toString()).put("nodeId", "ghost")));
        rejects("REMOTE_CALL_REJECTED:CWD_NOT_ALLOWED", () -> control.control(new JSONObject(base.toString()).put("cwd", "/etc")));
        rejects("REMOTE_CALL_REJECTED:RUNNER_NOT_ALLOWED", () -> control.control(new JSONObject(base.toString()).put("runner", "bash")));
        mini.tamper = true;
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(new JSONObject(base.toString())));
        mini.tamper = false;
        mini.mismatch = true;
        rejects("REMOTE_CALL_MISMATCH", () -> control.control(new JSONObject(base.toString())));
        mini.mismatch = false;
        JSONObject failed = control.control(new JSONObject().put("action", "delegate/list").put("status", "start_failed"));
        check(failed.getInt("total") == 4 && failed.getJSONArray("tasks").getJSONObject(0).optString("error").startsWith("REMOTE_CALL_MISMATCH"),
                "Refused starts are kept as start_failed with the machine's error");

        // ---- A real start: default node, returns at once, arms the Single Chat wait.
        JSONObject started = control.control(new JSONObject(base.toString()).put("cwd", WORK + "/app").put("notifyThreadId", A).put("timeoutSec", 600));
        String first = started.getString("taskId");
        check(first.matches("dg_[0-9a-f]{24}") && started.getString("status").equals("running") && started.getString("nodeId").equals("mac-mini")
                && started.getString("nodeLabel").equals("Mac mini"), "delegate/start returns taskId, running and the default node at once");
        check(mini.tasks.get(first).getString("cwd").equals(WORK + "/app"), "The Mac received the delegated task with its working directory");
        JSONObject notify = started.getJSONObject("notify");
        check(notify.getBoolean("armed") && notify.getString("via").equals("wait") && notify.getString("threadId").equals(A), "Single Chat wait armed");
        JSONArray bindings = bus.listBindings(ProactiveEventBus.Caller.user(), A);
        check(bindings.length() == 1 && bindings.getJSONObject(0).getString("source").equals("remote_delegate")
                && bindings.getJSONObject(0).getBoolean("once") && bindings.getJSONObject(0).getString("matchKey").equals("*"), "The wait is a one-shot remote_delegate wait");
        JSONObject second = control.control(new JSONObject(base.toString()).put("nodeId", "macbook-air").put("title", "Draft release notes")
                .put("runner", "codex").put("model", "gpt-x").put("notifyThreadId", A));
        String onAir = second.getString("taskId");
        check(second.getString("nodeId").equals("macbook-air") && second.getJSONObject("notify").getString("via").equals("existing_wait"),
                "A second delegation to the MacBook Air reuses the conversation's wait");
        check(bus.listBindings(ProactiveEventBus.Caller.user(), A).length() == 1, "Still one wait for the conversation");

        // ---- status and list.
        clock.addAndGet(65_000);
        JSONObject status = control.control(new JSONObject().put("action", "delegate/status").put("taskId", first));
        check(status.getJSONObject("task").getString("status").equals("running") && status.getJSONObject("live").getString("outputTail").equals("step 3 of 5")
                && status.getJSONObject("live").getLong("elapsedMs") == 65_000, "delegate/status refreshes from the Mac");
        check(status.getJSONObject("task").getString("summary").equals("step 3 of 5"), "The live summary is kept on the phone");
        mini.offline = true;
        JSONObject offline = control.control(new JSONObject().put("action", "delegate/status").put("taskId", first));
        check(offline.getString("refreshError").equals("REMOTE_NODE_UNREACHABLE") && offline.getJSONObject("task").getString("status").equals("running"),
                "An unreachable Mac still answers from the phone's record");
        mini.offline = false;
        JSONObject listed = control.control(new JSONObject().put("action", "delegate/list").put("status", "running"));
        check(listed.getInt("running") == 2 && listed.getJSONArray("tasks").getJSONObject(0).getString("taskId").equals(onAir), "delegate/list newest first");
        check(control.control(new JSONObject().put("action", "delegate/list").put("nodeId", "mac-mini").put("status", "running")).getInt("total") == 1, "List filters by node");
        rejects("DELEGATE_NOT_FOUND", () -> control.control(new JSONObject().put("action", "delegate/status").put("taskId", "dg_ffffffffffffffffffffffff")));
        rejects("DELEGATE_ID_INVALID", () -> control.control(new JSONObject().put("action", "delegate/status").put("taskId", "rt_1")));
        rejects("DELEGATE_STATUS_INVALID", () -> control.control(new JSONObject().put("action", "delegate/list").put("status", "weird")));

        // ---- The Mac finishes; the phone pulls delegate.result, closes the task once and wakes Single Chat.
        clock.addAndGet(120_000);
        mini.finish(first, "completed", "All 212 tests pass; fixed a race in the retry helper");
        JSONObject polled = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac-mini"));
        check(polled.getInt("accepted") == 1 && polled.getJSONArray("rejected").length() == 0, "The signed delegate.result event is accepted");
        JSONObject done = control.control(new JSONObject().put("action", "delegate/status").put("taskId", first)).getJSONObject("task");
        check(done.getString("status").equals("completed") && done.getString("resultVia").equals("event") && done.getLong("elapsedMs") == 185_000,
                "The task closes from the event");
        check(done.getString("notice").equals("Mac mini finished “Fix the flaky test” after 3m 5s"), "A refined one-line notice: " + done.optString("notice"));
        check(done.getJSONObject("notified").getBoolean("reached") && done.getJSONObject("notified").getInt("deliveries") == 1, "The notice reached Single Chat");
        JSONObject event = null;
        JSONArray log = bus.log(10, true);
        for (int i = 0; i < log.length(); i++) if (log.getJSONObject(i).getString("source").equals("remote_delegate")) event = log.getJSONObject(i);
        check(event != null && event.getString("matchKey").equals("mac-mini") && event.getJSONObject("payload").getString("taskId").equals(first)
                && event.getJSONObject("payload").getString("summary").startsWith("All 212 tests pass")
                && event.getJSONObject("payload").getString("threadId").equals(A), "remote_delegate event on the bus carries the result");
        List<JSONObject> wakes = bus.flushDue(at -> "task-" + at);
        check(wakes.size() == 1 && wakes.get(0).getString("threadId").equals(A) && wakes.get(0).getString("kind").equals("wake"),
                "Single Chat is woken by itself (a wake job, not a proposal)");
        check(bus.listBindings(ProactiveEventBus.Caller.user(), A).length() == 0, "The one-shot wait was used up");
        finish(bus, wakes);

        // ---- Idempotence: a replayed pull, a second copy of the result and a status refresh change nothing.
        JSONObject replayed = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac-mini").put("reset", true));
        check(replayed.getInt("duplicates") == 1 && replayed.getInt("accepted") == 0, "Replayed result dropped by the replay guard");
        check(manager.apply("mac-mini", new JSONObject().put("taskId", first).put("status", "failed").put("summary", "late"), "event") == null,
                "A second terminal state for a closed task is ignored");
        int callsBefore = mini.calls;
        check(control.control(new JSONObject().put("action", "delegate/status").put("taskId", first)).getJSONObject("task").getString("summary").startsWith("All 212"),
                "Status of a finished task comes from the phone without calling the Mac");
        check(mini.calls == callsBefore, "No refresh call for a finished task");
        int events = 0;
        log = bus.log(50, false);
        for (int i = 0; i < log.length(); i++) if (log.getJSONObject(i).getString("source").equals("remote_delegate")) events++;
        check(events == 1, "Exactly one remote_delegate event for the task");

        // ---- Only the machine that runs a task may close it; unknown tasks are ignored.
        manager.tick();  // Re-arms the wait: the Air task is still open.
        check(bus.listBindings(ProactiveEventBus.Caller.user(), A).length() == 1, "tick() keeps a wait armed while runs are open");
        mini.forge(new JSONObject().put("eventId", "dlg-forged-0001").put("kind", "event").put("node", "mac-mini").put("topic", "delegate.result")
                .put("data", new JSONObject().put("taskId", onAir).put("nodeId", "macbook-air").put("status", "completed").put("summary", "not mine")).toString());
        mini.forge(new JSONObject().put("eventId", "dlg-unknown-0001").put("kind", "event").put("node", "mac-mini").put("topic", "delegate.result")
                .put("data", new JSONObject().put("taskId", "dg_0000000000000000000000ff").put("status", "completed")).toString());
        control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac-mini"));
        check(control.control(new JSONObject().put("action", "delegate/status").put("taskId", onAir).put("refresh", false)).getJSONObject("task")
                .getString("status").equals("running"), "A result from another machine does not close the task");
        check(manager.snapshot().getJSONObject("tasks").optJSONObject("dg_0000000000000000000000ff") == null, "An unknown task is not invented");

        // ---- Two results in one pull: the second misses the used-up wait, tick() delivers it again.
        JSONObject third = control.control(new JSONObject(base.toString()).put("title", "Bump deps").put("notifyThreadId", A));
        JSONObject fourth = control.control(new JSONObject(base.toString()).put("title", "Write docs").put("notifyThreadId", A));
        clock.addAndGet(30_000);
        mini.finish(third.getString("taskId"), "completed", "deps bumped");
        mini.finish(fourth.getString("taskId"), "failed", "docs build broke");
        control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac-mini"));
        JSONObject thirdRow = manager.snapshot().getJSONObject("tasks").getJSONObject(third.getString("taskId"));
        JSONObject fourthRow = manager.snapshot().getJSONObject("tasks").getJSONObject(fourth.getString("taskId"));
        check(thirdRow.getJSONObject("notified").getBoolean("reached") && !fourthRow.getJSONObject("notified").getBoolean("reached"),
                "The second result in the same pull found the wait already used");
        List<JSONObject> firstWake = bus.flushDue(at -> "task-b-" + at);
        check(firstWake.size() == 1, "The first one wakes Single Chat");
        finish(bus, firstWake);
        manager.tick();
        fourthRow = manager.snapshot().getJSONObject("tasks").getJSONObject(fourth.getString("taskId"));
        check(fourthRow.getJSONObject("notified").getBoolean("reached") && fourthRow.getJSONObject("notified").getInt("attempts") == 2
                && fourthRow.getString("notice").startsWith("Mac mini failed"), "tick() delivers the missed result once more");
        check(bus.flushDue(at -> "task-c-" + at).size() == 1, "...and it wakes Single Chat too");
        manager.tick();
        check(manager.snapshot().getJSONObject("tasks").getJSONObject(fourth.getString("taskId")).getJSONObject("notified").getInt("attempts") == 2,
                "A delivered result is not sent again");

        // ---- Cancel on the MacBook Air: closes now; the Mac's own result event later is a no-op.
        JSONObject cancelled = control.control(new JSONObject().put("action", "delegate/cancel").put("taskId", onAir));
        check(cancelled.getJSONObject("task").getString("status").equals("cancelled") && cancelled.getJSONObject("task").getString("resultVia").equals("cancel"),
                "delegate/cancel closes the task as cancelled");
        check(cancelled.getJSONObject("task").getString("notice").equals("MacBook Air cancelled “Draft release notes” after " + RemoteDelegateManager.duration(
                cancelled.getJSONObject("task").getLong("elapsedMs"))), "Cancel notice");
        JSONObject airPoll = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "macbook-air"));
        check(airPoll.getInt("accepted") == 1, "The Air's own cancelled event is accepted by the bridge");
        check(control.control(new JSONObject().put("action", "delegate/cancel").put("taskId", onAir)).getBoolean("alreadyFinished"), "Cancelling twice is harmless");
        events = 0;
        log = bus.log(100, true);
        for (int i = 0; i < log.length(); i++)
            if (log.getJSONObject(i).getString("source").equals("remote_delegate") && log.getJSONObject(i).getJSONObject("payload").getString("taskId").equals(onAir)) events++;
        check(events == 1, "One notification for the cancelled task, not two");

        // ---- The record survives a broker restart.
        RemoteDelegateManager restarted = new RemoteDelegateManager(store, remote, publisher, RemoteDelegateManager.busWaker(bus), clock::get);
        check(restarted.list(new JSONObject()).getInt("total") == 8 && restarted.list(new JSONObject()).getInt("running") == 0, "Tasks persist across restarts");
        check(RemoteDelegateManager.duration(59_000).equals("59s") && RemoteDelegateManager.duration(3_725_000).equals("1h 2m"), "Durations read naturally");
        check(!store.saved.toString().contains("Make CI green"), "The prompt itself is not stored on the phone (only its length)");
        modelsAndBackends(control, manager, mini, air, bus, store);
        System.out.println("HaiproDelegateTest passed (" + checks + " checks)");
    }

    /**
     * Named models and runtimes: provider, model, effort and backend reach the Mac, every answer and the event carry the
     * card fields, T3 Server runs go queued → running → completed with their remote thread, and older callers and
     * records keep working.
     */
    static void modelsAndBackends(HaiproControl control, RemoteDelegateManager manager, FakeMac mini, FakeMac air, ProactiveEventBus bus,
                                  Memory store) throws Exception {
        JSONObject base = new JSONObject().put("action", "delegate/start").put("title", "Redesign the settings page").put("prompt", "Make it calm");
        rejects("DELEGATE_PROVIDER_INVALID", () -> control.control(new JSONObject(base.toString()).put("provider", "mistral")));
        rejects("DELEGATE_EFFORT_INVALID", () -> control.control(new JSONObject(base.toString()).put("effort", "ultra")));
        rejects("DELEGATE_BACKEND_INVALID", () -> control.control(new JSONObject(base.toString()).put("backend", "ssh")));
        rejects("DELEGATE_MODEL_INVALID", () -> control.control(new JSONObject(base.toString()).put("model", "--dangerously-skip")));
        rejects("DELEGATE_CWD_INVALID", () -> control.control(new JSONObject(base.toString()).put("cwd", WORK).put("workspace", "/elsewhere")));
        check(RemoteDelegateManager.provider("claudeAgent").equals("claude") && RemoteDelegateManager.provider("antigravity").equals("gemini")
                && RemoteDelegateManager.provider("agy").equals("gemini") && RemoteDelegateManager.provider("Codex").equals("codex")
                && RemoteDelegateManager.provider("auto").equals("auto") && RemoteDelegateManager.provider("bash") == null,
                "T3 instance and runner names fold into claude, codex and gemini");

        // A T3 Server run with a named model and effort on the Mac mini, the workspace as its folder.
        JSONObject t3 = control.control(new JSONObject(base.toString()).put("provider", "claudeAgent").put("model", "claude-fable-5-2")
                .put("effort", "max").put("workspace", WORK + "/web").put("notifyThreadId", A));
        String t3Id = t3.getString("taskId");
        JSONObject sent = mini.lastStart;
        check(sent.getString("provider").equals("claude") && sent.getString("model").equals("claude-fable-5-2") && sent.getString("effort").equals("max")
                && sent.getString("cwd").equals(WORK + "/web") && !sent.has("runner") && !sent.has("backend") && !sent.has("workspace"),
                "The Mac receives the normalized provider, model, effort and folder: " + sent);
        check(t3.getString("status").equals("queued") && t3.getString("backend").equals("t3") && t3.getString("provider").equals("claude")
                && t3.getString("model").equals("claude-fable-5-2") && t3.getString("effort").equals("max")
                && t3.getString("remoteThreadId").equals("thread-" + t3Id.substring(3, 11)) && t3.getString("nodeLabel").equals("Mac mini")
                && t3.getLong("startedAtMs") == clock.get() && t3.getLong("finishedAtMs") == 0 && t3.getString("title").equals("Redesign the settings page"),
                "The start answer is the whole card: " + t3);
        check(control.control(new JSONObject().put("action", "delegate/list").put("status", "queued")).getInt("total") == 1, "Queued is a listable state");
        check(control.control(new JSONObject().put("action", "delegate/list")).getInt("running") >= 1, "A queued run counts as open");
        clock.addAndGet(12_000);
        JSONObject live = control.control(new JSONObject().put("action", "delegate/status").put("taskId", t3Id));
        check(live.getJSONObject("task").getString("status").equals("running") && live.getJSONObject("card").getString("status").equals("running")
                && live.getJSONObject("card").getString("backend").equals("t3"), "The machine's refresh moves queued to running");
        clock.addAndGet(150_000);
        mini.finish(t3Id, "completed", "Settings page redesigned; screenshots attached");
        control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac-mini"));
        JSONObject closed = control.control(new JSONObject().put("action", "delegate/status").put("taskId", t3Id)).getJSONObject("card");
        check(closed.getString("status").equals("completed") && closed.getLong("finishedAtMs") == clock.get()
                && closed.getLong("startedAtMs") == clock.get() - 162_000 && closed.getString("summary").startsWith("Settings page redesigned")
                && closed.getString("remoteThreadId").startsWith("thread-") && closed.getLong("elapsedMs") == 162_000, "The closed card: " + closed);
        // What deliver() publishes on remote_delegate, through the source's own normalizer.
        JSONObject row = manager.snapshot().getJSONObject("tasks").getJSONObject(t3Id);
        JSONObject event = ProactiveEventSources.remoteDelegate(RemoteDelegateManager.card(row).put("notice", row.getString("notice"))
                .put("elapsedMs", row.getLong("elapsedMs")).put("runner", row.getString("runner")).put("threadId", A)).payload();
        check(event.getString("provider").equals("claude") && event.getString("model").equals("claude-fable-5-2")
                && event.getString("effort").equals("max") && event.getString("backend").equals("t3") && event.getString("remoteThreadId").startsWith("thread-")
                && event.getLong("startedAtMs") > 0 && event.getLong("finishedAtMs") > 0 && event.getString("nodeLabel").equals("Mac mini")
                && event.getString("notice").startsWith("Mac mini finished"), "The remote_delegate event carries the card fields: " + event);
        JSONObject forged = ProactiveEventSources.remoteDelegate(new JSONObject(event.toString()).put("provider", "evil").put("backend", "ssh")
                .put("model", "-rf").put("remoteThreadId", "../x")).payload();
        check(forged.getString("provider").isEmpty() && forged.getString("backend").isEmpty() && forged.getString("model").isEmpty()
                && forged.getString("remoteThreadId").isEmpty(), "Unknown card values are dropped from the event");
        finish(bus, bus.flushDue(at -> "task-m-" + at));

        // Explicit CLI with Codex on the Air; auto with neither runner nor provider lets the machine choose.
        JSONObject cli = control.control(new JSONObject(base.toString()).put("nodeId", "macbook-air").put("provider", "codex").put("model", "gpt-6.2-sol")
                .put("backend", "cli"));
        check(air.lastStart.getString("backend").equals("cli") && cli.getString("backend").equals("cli") && cli.getString("status").equals("running")
                && cli.getString("provider").equals("codex") && cli.getString("remoteThreadId").isEmpty(), "backend:cli runs the local CLI: " + cli);
        JSONObject auto = control.control(new JSONObject(base.toString()).put("title", "Survey options"));
        check(mini.lastStart.getString("provider").equals("auto") && auto.getString("provider").equals("claude")
                && auto.getString("model").equals("claude-opus-5-5"), "auto: the machine's choice of provider and model is recorded: " + auto);
        JSONObject stopped = control.control(new JSONObject().put("action", "delegate/cancel").put("taskId", auto.getString("taskId")));
        check(stopped.getJSONObject("card").getString("status").equals("cancelled") && stopped.getJSONObject("card").getLong("finishedAtMs") > 0,
                "Cancel answers with the closed card");

        // Older callers (runner only) send exactly the older shape; older records read as cards.
        control.control(new JSONObject(base.toString()).put("runner", "codex").put("model", "gpt-x").put("title", "Legacy call"));
        check(!mini.lastStart.has("provider") && !mini.lastStart.has("backend") && !mini.lastStart.has("effort")
                && mini.lastStart.getString("runner").equals("codex"), "A runner-only call reaches an older bridge unchanged: " + mini.lastStart);
        JSONObject legacy = RemoteDelegateManager.card(new JSONObject().put("taskId", "dg_00000000000000000000aaaa").put("title", "Old")
                .put("nodeId", "mac-mini").put("runner", "claude").put("status", "completed").put("createdAt", 5L).put("finishedAt", 9L).put("elapsedMs", 4L));
        check(legacy.getString("provider").equals("claude") && legacy.getString("backend").equals("cli") && legacy.getLong("startedAtMs") == 5
                && legacy.getLong("finishedAtMs") == 9 && legacy.getString("nodeLabel").equals("mac-mini"), "An older record becomes a card: " + legacy);
        check(RemoteDelegateManager.card(new JSONObject().put("runner", "agy").put("status", "start_failed")).getString("status").equals("failed")
                && RemoteDelegateManager.card(new JSONObject().put("runner", "x").put("model", "gemini-4-neon").put("status", "running")).getString("provider").equals("gemini"),
                "start_failed reads as failed; the model names the provider when the runner does not");
        JSONObject listedCard = control.control(new JSONObject().put("action", "delegate/list").put("limit", 100)).getJSONArray("tasks").getJSONObject(0);
        check(listedCard.has("provider") && listedCard.has("backend") && listedCard.has("startedAtMs"), "Listed rows carry the card fields");
    }

    /** What TaskBroker does with a wake: create its job, run it, mark it finished (the conversation is free again). */
    static void finish(ProactiveEventBus bus, List<JSONObject> wakes) throws Exception {
        for (JSONObject wake : wakes) {
            bus.materialized(wake.getString("taskId"));
            bus.taskFinished(wake.getString("taskId"), "completed");
        }
    }
}
