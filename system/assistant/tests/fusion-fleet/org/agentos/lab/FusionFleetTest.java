// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-6B host test (test-fusion-fleet-host.sh): the {@code fleet} section (roster, counts, online, agents, the
 * phone's row, the latest run), {@code delegate.question} on the phone's records (recording, replay, stale, resolved,
 * expiry, clearing on result and on a new turn), the {@code delegate.answer} hook (signed call, once per ask, old
 * bridges, a machine that is away or says the ask is gone), {@code fusion/fleet/status} and {@code handoff}.
 * Two fake Macs speak the reference bridge protocol (signed answers, signed event pages).
 */
public final class FusionFleetTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String HEX = "0123456789abcdef", MINI_SECRET = HEX + HEX, AIR_SECRET = new StringBuilder(MINI_SECRET).reverse().toString();
    static final Map<String, String> ENV = Map.of("HAIPRO_NODE_MAC_MINI_SECRET", MINI_SECRET, "HAIPRO_NODE_MACBOOK_AIR_SECRET", AIR_SECRET,
            "HAIPRO_NODE_LINUX_SECRET", MINI_SECRET);
    static final String MAIN = "aaaaaaaa-0000-4000-8000-0000000000a1";

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void rejects(String code, Body body) throws Exception {
        try { body.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException refused) {
            check(String.valueOf(refused.getMessage()).startsWith(code), "refused with " + code + " (got " + refused.getMessage() + ")");
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    /** One Mac speaking the reference bridge protocol for the calls this PR uses. */
    static final class FakeMac {
        final String id;
        final byte[] secret;
        final Map<String, JSONObject> tasks = new LinkedHashMap<>();
        final List<String> queue = new ArrayList<>();
        final Map<String, String> answers = new LinkedHashMap<>();
        boolean offline, answersSupported = true;
        String answerRefusal;
        int answerCalls;
        JSONObject lastStart, lastAnswer;

        FakeMac(String id, String secret) { this.id = id; this.secret = secret.getBytes(StandardCharsets.UTF_8); }

        RemoteNodeBridge.Response handle(String method, String path, Map<String, String> headers, byte[] body) throws Exception {
            if (offline) throw new IOException("REMOTE_NODE_UNREACHABLE");
            RemoteNodeBridge.verify(secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, path, body, clock.get());
            if (method.equals("GET") && path.startsWith("/v1/events?")) return events(path);
            JSONObject request = new JSONObject(new String(body, StandardCharsets.UTF_8)), input = request.getJSONObject("input");
            JSONObject result;
            switch (request.getString("task")) {
                case "delegate.start" -> {
                    lastStart = new JSONObject(input.toString());
                    boolean nativeRun = "native".equals(input.optString("backend"));
                    JSONObject row = new JSONObject().put("taskId", input.getString("taskId")).put("nodeId", id).put("title", input.getString("title"))
                            .put("status", "running").put("backend", nativeRun ? "native" : "cli").put("provider", input.optString("provider", "claude"))
                            .put("runner", "claude").put("startedAt", clock.get());
                    if (nativeRun) row.put("turn", 1);
                    tasks.put(row.getString("taskId"), row);
                    result = new JSONObject(row.toString());
                }
                case "delegate.send" -> {
                    JSONObject row = tasks.get(input.getString("taskId"));
                    row.put("turn", input.getInt("turn")).put("status", "running");
                    result = new JSONObject(row.toString());
                }
                case "delegate.answer" -> {
                    answerCalls++;
                    lastAnswer = new JSONObject(input.toString());
                    if (!answersSupported) return new RemoteNodeBridge.Response(403, "{\"error\":\"TASK_NOT_ALLOWED\"}");
                    if (answerRefusal != null) return new RemoteNodeBridge.Response(409, "{\"error\":\"" + answerRefusal + "\"}");
                    String ask = input.getString("askId");
                    boolean duplicate = answers.containsKey(ask);
                    answers.putIfAbsent(ask, input.getString("optionId"));
                    result = new JSONObject().put("taskId", input.getString("taskId")).put("askId", ask).put("optionId", answers.get(ask))
                            .put("decision", answers.get(ask).equals("yes") ? "allowed" : "rejected").put("duplicate", duplicate);
                }
                default -> { return new RemoteNodeBridge.Response(403, "{\"error\":\"TASK_NOT_ALLOWED\"}"); }
            }
            String payload = new JSONObject().put("node", id).put("requestId", request.getString("taskId")).put("task", request.getString("task"))
                    .put("result", result).toString();
            String timestamp = Long.toString(clock.get() / 1000);
            return new RemoteNodeBridge.Response(200, new JSONObject().put("accepted", true).put("result", new JSONObject().put("payload", payload)
                    .put("timestamp", timestamp).put("signature", RemoteNodeBridge.signature(secret, timestamp, "RESPONSE", "/v1/tasks/dispatch",
                            payload.getBytes(StandardCharsets.UTF_8)))).toString());
        }

        void event(String topic, String eventId, JSONObject data) throws Exception {
            queue.add(new JSONObject().put("eventId", eventId).put("kind", "event").put("node", id).put("topic", topic).put("summary", topic)
                    .put("data", data).toString());
        }

        /** The bridge's _ask_opened: a permission question with an allow and a reject choice. */
        String question(String taskId, int turn, String askId, String text) throws Exception {
            event("delegate.question", "dlq-" + taskId + "-" + askId, new JSONObject().put("taskId", taskId).put("nodeId", id).put("turn", turn)
                    .put("askId", askId).put("kind", "permission").put("text", text).put("answerable", true).put("timeoutMs", 600_000)
                    .put("askedAt", clock.get() - 1_500)
                    .put("detail", "{\"command\":\"git push\"}")
                    .put("options", new JSONArray().put(new JSONObject().put("id", "yes").put("label", "Allow").put("kind", "allow"))
                            .put(new JSONObject().put("id", "no").put("label", "Reject").put("kind", "reject"))));
            return askId;
        }

        void resolved(String taskId, int turn, String askId, String outcome) throws Exception {
            event("delegate.question", "dlq-" + taskId + "-" + askId + "-done", new JSONObject().put("taskId", taskId).put("nodeId", id)
                    .put("turn", turn).put("askId", askId).put("resolved", true).put("outcome", outcome));
        }

        void finish(String taskId, String status) throws Exception {
            JSONObject row = tasks.get(taskId);
            row.put("status", status);
            int turn = row.optInt("turn", 1);
            JSONObject data = new JSONObject().put("taskId", taskId).put("nodeId", id).put("title", row.getString("title")).put("status", status)
                    .put("summary", "done").put("elapsedMs", 1000).put("runner", "claude").put("exitCode", 0);
            if (row.has("turn")) data.put("turn", turn).put("backend", "native").put("canContinue", true);
            event("delegate.result", turn > 1 ? "dlg-" + taskId + "-t" + turn + "-" + status : "dlg-" + taskId + "-" + status, data);
        }

        RemoteNodeBridge.Response events(String path) throws Exception {
            long after = Long.parseLong(path.substring(path.indexOf('?') + 1).replaceAll("after=([0-9]+).*", "$1"));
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
        JSONArray base = new JSONArray().put("delegate.start").put("delegate.status").put("delegate.list").put("delegate.cancel");
        JSONArray mini = new JSONArray(base.toString()).put("delegate.send").put("delegate.events").put("delegate.answer");
        return new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("delegateDefaultNode", "mac-mini")
                .put("trustedHosts", new JSONArray().put("mac-mini.example.net").put("air.example.net").put("linux.example.net"))
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("url", "http://mac-mini.example.net:8787")
                                .put("tasks", mini).put("pollSeconds", 60).put("secretEnv", "HAIPRO_NODE_MAC_MINI_SECRET"))
                        .put(new JSONObject().put("id", "macbook-air").put("label", "MacBook Air with a very long name for the row").put("url", "http://air.example.net:8787")
                                .put("tasks", base).put("secretEnv", "HAIPRO_NODE_MACBOOK_AIR_SECRET"))
                        .put(new JSONObject().put("id", "linux-box").put("label", "Linux box").put("url", "http://linux.example.net:8787")
                                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_NODE_LINUX_SECRET")));
    }

    static JSONObject node(JSONObject section, String id) {
        JSONArray nodes = section.getJSONArray("nodes");
        for (int i = 0; i < nodes.length(); i++) if (id.equals(nodes.getJSONObject(i).getString("id"))) return nodes.getJSONObject(i);
        return null;
    }

    /** The first published snapshot after {@code afterSeq} that carries the fleet section (seq 1 may predate it). */
    static JSONObject fleetOf(FusionFeed feed, long afterSeq) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        JSONObject snapshot = feed.await(afterSeq, 5_000);
        while (!snapshot.has("fleet") && System.currentTimeMillis() < deadline) snapshot = feed.await(snapshot.getLong("seq"), 1_000);
        return snapshot.getJSONObject("fleet");
    }

    static JSONObject row(Memory store, String taskId) { return store.saved.getJSONObject("tasks").getJSONObject(taskId); }

    public static void main(String[] args) throws Exception {
        FakeMac mini = new FakeMac("mac-mini", MINI_SECRET), air = new FakeMac("macbook-air", AIR_SECRET);
        Map<String, FakeMac> hosts = Map.of("mac-mini.example.net", mini, "air.example.net", air);
        RemoteNodeBridge.Transport transport = (method, url, headers, body) -> {
            FakeMac mac = hosts.get(url.getHost());
            if (mac == null) throw new IOException("connection refused");
            try { return mac.handle(method, url.getRawPath() + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery()), headers, body); }
            catch (IOException | RuntimeException passthrough) { throw passthrough; }
            catch (Exception other) { throw new IOException(other.getMessage()); }
        };
        JSONObject[] nodeConfig = {config()};
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> nodeConfig[0], ENV::get, new Memory(), transport, clock::get, null);
        Memory store = new Memory();
        RemoteDelegateManager manager = new RemoteDelegateManager(store, remote, null, null, clock::get);
        manager.mainThread = () -> MAIN;
        remote.addEventHook(manager::onRemoteEvent);
        AtomicInteger listened = new AtomicInteger();
        manager.addListener(changed -> { if (listened.incrementAndGet() == 1) throw new IllegalStateException("a listener that throws (once)"); });
        AtomicInteger local = new AtomicInteger(1);
        FusionFleetActions group = new FusionFleetActions(new FusionFleetActions.Delegates() {
            public RemoteDelegateManager manager() { return manager; }
            public RemoteNodeBridge remote() { return remote; }
        }, local::get, clock::get, 0);
        List<String> delivered = new ArrayList<>();
        FusionFeed feed = new FusionFeed(bytes -> { synchronized (delivered) { delivered.add(new String(bytes, StandardCharsets.UTF_8)); } return true; });
        group.start(feed);

        // ---- the section: roster in config order (delegate nodes only), phone last, nothing invented.
        System.out.println("fleet section");
        JSONObject section = fleetOf(feed, 0);
        check(section.getBoolean("ready"), "ready: a delegate node with its secret");
        JSONArray nodes = section.getJSONArray("nodes");
        check(nodes.length() == 3 && nodes.getJSONObject(0).getString("id").equals("mac-mini") && nodes.getJSONObject(1).getString("id").equals("macbook-air")
                && nodes.getJSONObject(2).getString("id").equals("phone"), "Mac mini, MacBook Air, then the phone; the Linux box takes no delegated work");
        JSONObject phone = node(section, "phone");
        check(phone.getBoolean("online") && phone.getInt("running") == 1 && phone.getJSONArray("agents").getString(0).equals("Taku")
                && phone.getString("label").equals("Phone"), "the phone's row: online, Taku, its open tasks");
        JSONObject idle = node(section, "mac-mini");
        check(!idle.getBoolean("online") && idle.getInt("running") == 0 && idle.getInt("needs") == 0 && idle.getJSONArray("agents").length() == 0,
                "a machine never heard from: offline, zero runs, no agents (no example data)");
        check(section.isNull("latest"), "no completed run yet: latest is null");
        for (int i = 0; i < nodes.length(); i++)
            check(nodes.getJSONObject(i).keySet().equals(java.util.Set.of("id", "label", "online", "agents", "running", "needs")),
                    "node " + nodes.getJSONObject(i).getString("id") + " has exactly the schema's keys");
        check(section.keySet().equals(java.util.Set.of("ready", "nodes", "latest")), "the section has exactly the schema's keys");

        // ---- runs on both Macs: counts and online by recent contact; agents from what ran there.
        System.out.println("counts and online");
        String first = manager.start(new JSONObject().put("title", "Fix the flaky test").put("prompt", "Make CI green").put("provider", "claude")).getString("taskId");
        clock.addAndGet(1_000);
        String second = manager.start(new JSONObject().put("title", "Write notes").put("prompt", "Summarize").put("provider", "codex").put("nodeId", "macbook-air"))
                .getString("taskId");
        clock.addAndGet(1_000);
        String nativeRun = manager.start(new JSONObject().put("title", "Native").put("prompt", "go").put("backend", "native").put("provider", "codex")).getString("taskId");
        check(listened.get() >= 3, "every saved change reaches the listeners, and a listener that throws changes nothing for the caller");
        section = feed.await(feed.seq(), 5_000).getJSONObject("fleet");
        long seqAfterStarts = feed.seq();
        JSONObject minis = node(section, "mac-mini"), airs = node(section, "macbook-air");
        check(minis.getInt("running") == 2 && airs.getInt("running") == 1 && minis.getBoolean("online") && airs.getBoolean("online"),
                "open runs counted per machine; recent contact reads online");
        check(minis.getJSONArray("agents").toList().equals(List.of("Codex", "Claude")) && airs.getJSONArray("agents").toList().equals(List.of("Codex")),
                "agents: providers seen working there, newest first");
        check(airs.getString("label").length() <= 128, "labels stay within the schema's bound");
        clock.addAndGet(FusionFleetView.HEARD_WINDOW_MS + 1);
        group.refresh(feed);
        section = feed.await(seqAfterStarts, 5_000).getJSONObject("fleet");
        check(!node(section, "mac-mini").getBoolean("online"), "no pull and no contact for 5 min: offline, and the re-check touched the feed");
        remote.pollDue(null);
        section = new FusionFleetView(new FusionFleetView.Sources() {
            public JSONObject roster() throws Exception { return remote.nodes(new JSONObject()); }
            public JSONObject delegates(long now) throws Exception { return manager.fleet(now); }
            public JSONArray readyProviders(String nodeId) { return new JSONArray().put("claude").put("auto"); }
        }, () -> 0, clock::get).snapshot();
        check(node(section, "mac-mini").getBoolean("online") && !node(section, "macbook-air").getBoolean("online"),
                "a good background pull reads online; the Air (no pull, no contact) stays offline");
        check(node(section, "mac-mini").getJSONArray("agents").toList().equals(List.of("Claude")), "ready providers the machine reported come first");
        mini.offline = true;
        clock.addAndGet(61_000);
        remote.pollDue(null);
        check(!FusionFleetView.online(remote.nodes(new JSONObject()).getJSONArray("nodes").getJSONObject(0), null, clock.get()),
                "a failing pull reads offline (the Mac is asleep)");
        mini.offline = false;
        clock.addAndGet(61_000);
        remote.pollDue(null);

        // ---- delegate.question: the ask on the record, the needs count, the machine's own words.
        System.out.println("questions");
        String text = "要把修复推送到 PR #148 吗？";
        String q1 = mini.question(first, 1, "q-00000000000000a1", text);
        long before = feed.seq();
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        JSONObject ask = row(store, first).getJSONObject("ask");
        check(ask.getString("askId").equals(q1) && ask.getString("text").equals(text) && ask.getBoolean("answerable")
                && ask.getJSONArray("options").length() == 2 && ask.getString("detail").equals("{\"command\":\"git push\"}")
                && ask.getLong("expiresAt") == clock.get() + 600_000 + RemoteDelegateManager.ASK_GRACE_MS
                && ask.getLong("askedAt") - ask.getLong("sentAt") == 1_500, "the question is the run's ask, word for word (with the Mac's send time)");
        section = feed.await(before, 5_000).getJSONObject("fleet");
        check(node(section, "mac-mini").getInt("needs") == 1, "the machine's row counts one run that waits for you");
        JSONObject status = group.control("fusion/fleet/status", new JSONObject(), null);
        JSONArray asks = status.getJSONArray("asks");
        check(asks.length() == 1 && asks.getJSONObject(0).getString("taskId").equals(first) && asks.getJSONObject(0).getString("nodeLabel").equals("Mac mini")
                && asks.getJSONObject(0).getString("text").equals(text) && status.getJSONObject("handoff").getBoolean("ready")
                && status.getJSONObject("handoff").getString("defaultNode").equals("mac-mini"), "fusion/fleet/status lists the ask for the Agent");
        rejects("UNSUPPORTED_PARAMETER", () -> group.control("fusion/fleet/status", new JSONObject().put("x", 1), null));
        check(manager.question("mac-mini", new JSONObject(mini.queue.get(mini.queue.size() - 1)).getJSONObject("data")) == null,
                "the same question again changes nothing");
        check(manager.question("macbook-air", new JSONObject().put("taskId", first).put("askId", "q-00000000000000b1").put("turn", 1)
                .put("kind", "permission").put("text", "x").put("answerable", true).put("options", new JSONArray())) == null,
                "a question about another machine's run is ignored");
        check(manager.question("mac-mini", new JSONObject().put("taskId", first).put("askId", "q-00000000000000b2").put("turn", 1).put("kind", "permission")
                .put("text", "x").put("options", new JSONArray().put(new JSONObject().put("id", "yes").put("kind", "maybe")))) == null,
                "a malformed option drops the question");
        check(manager.question("mac-mini", new JSONObject().put("taskId", first).put("askId", "q-00000000000000b3").put("turn", 2).put("kind", "permission")
                .put("text", "x").put("options", new JSONArray())) == null, "a question of a turn the record is not on is ignored");
        JSONArray t3 = manager.question("macbook-air", new JSONObject().put("taskId", second).put("askId", "q-00000000000000c1").put("turn", 1)
                .put("kind", "t3").put("text", "Which branch?").put("answerable", true)
                .put("options", new JSONArray().put(new JSONObject().put("id", "yes").put("kind", "allow").put("label", "Yes"))));
        check(t3 != null && !t3.getJSONObject(0).getBoolean("answerable") && t3.getJSONObject(0).getJSONArray("options").length() == 0
                && t3.getJSONObject(0).getLong("expiresAt") == 0, "a T3 wait is an ask only T3 can answer, with no deadline here");

        // ---- the answer hook: signed delegate.answer, once per ask.
        System.out.println("answers");
        rejects("DELEGATE_OPTION_INVALID", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "always")));
        rejects("DELEGATE_ASK_INVALID", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", "q-1").put("optionId", "yes")));
        rejects("DELEGATE_ID_INVALID", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", "nope").put("askId", q1).put("optionId", "yes")));
        rejects("DELEGATE_ASK_NOT_ANSWERABLE", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", second)
                .put("askId", "q-00000000000000c1").put("optionId", "yes")));
        mini.offline = true;
        rejects("REMOTE_NODE_UNREACHABLE", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "yes")));
        check(row(store, first).has("ask"), "a machine that is away: a clear error, and the ask stays");
        mini.offline = false;
        // FM-1 may carry its own keys along (its feed task id, the source): the hook reads the three it needs.
        JSONObject answered = FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "yes")
                .put("source", "delegate").put("id", "dlg-1"));
        check(answered.getBoolean("answered") && answered.getString("decision").equals("allowed") && !answered.getBoolean("duplicate")
                && mini.lastAnswer.toString().equals(new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "yes").toString()),
                "the answer goes to the machine as a signed delegate.answer");
        check(!row(store, first).has("ask") && !row(store, first).has("asks") && row(store, first).getJSONArray("answered").length() == 1,
                "answered: the ask is gone from the record and the answer remembered");
        int calls = mini.answerCalls;
        JSONObject again = FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "no"));
        check(again.getBoolean("duplicate") && again.getString("optionId").equals("yes") && mini.answerCalls == calls,
                "a second answer gets the first back, without asking the machine again");

        // ---- refusals from the machine: gone (expired / ended) drops the ask; an old bridge is unsupported.
        String q2 = mini.question(first, 1, "q-00000000000000a2", "Delete the branch?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        mini.answerRefusal = "ASK_EXPIRED";
        rejects("DELEGATE_ASK_GONE:ASK_EXPIRED", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q2).put("optionId", "no")));
        check(!row(store, first).has("ask"), "the machine already timed it out: the ask is dropped, never taken as consent");
        mini.answerRefusal = null;
        String q3 = mini.question(first, 1, "q-00000000000000a3", "Run migrations?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        mini.answersSupported = false;
        rejects("FUSION_ANSWER_UNSUPPORTED", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q3).put("optionId", "yes")));
        check(row(store, first).has("ask"), "a bridge that does not take answers: unsupported, the ask stays");
        mini.answersSupported = true;
        JSONArray airAsk = manager.question("macbook-air", new JSONObject().put("taskId", second).put("askId", "q-00000000000000c2").put("turn", 1)
                .put("kind", "permission").put("text", "Allow?").put("answerable", true)
                .put("options", new JSONArray().put(new JSONObject().put("id", "yes").put("kind", "allow").put("label", "Allow"))
                        .put(new JSONObject().put("id", "no").put("kind", "reject").put("label", "Reject"))));
        check(airAsk != null && airAsk.length() == 2, "asks queue up on one record (oldest first)");
        rejects("FUSION_ANSWER_UNSUPPORTED", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", second)
                .put("askId", "q-00000000000000c2").put("optionId", "yes")));
        check(air.answerCalls == 0, "a node whose config does not list delegate.answer is never called");

        // ---- resolved by the machine, the turn's result, a late question, expiry.
        mini.resolved(first, 1, q3, "resolved");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        check(!row(store, first).has("ask"), "resolved on the machine: the ask is dropped");
        String q4 = mini.question(first, 1, "q-00000000000000a4", "One more?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        check(row(store, first).has("ask"), "a new question opens again");
        mini.finish(first, "completed");
        mini.question(first, 1, "q-00000000000000a5", "Too late?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        check(row(store, first).getString("status").equals("completed") && !row(store, first).has("ask") && !row(store, first).has("asks"),
                "the result closes the turn and its asks; a question that arrives after the result is ignored");
        rejects("DELEGATE_ASK_GONE", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q4).put("optionId", "yes")));
        section = group.control("fusion/fleet/status", new JSONObject(), null).getJSONObject("fleet");
        check(section.getJSONObject("latest").getString("title").equals("Fix the flaky test") && section.getJSONObject("latest").getLong("endedAt") == clock.get(),
                "the latest completed run is the widget's last line");
        mini.question(nativeRun, 1, "q-00000000000000d1", "Write the file?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        clock.addAndGet(600_000 + RemoteDelegateManager.ASK_GRACE_MS);
        manager.tick();
        check(!row(store, nativeRun).has("ask"), "past its deadline (the Mac rejected it by then): the ask is dropped");
        check(row(store, second).getJSONArray("asks").length() == 1 && row(store, second).getJSONObject("ask").getString("askId").equals("q-00000000000000c1"),
                "a T3 wait outlives the permission deadline");
        mini.question(nativeRun, 1, "q-00000000000000d2", "Write again?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        mini.finish(nativeRun, "completed");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        manager.send(new JSONObject().put("taskId", nativeRun).put("prompt", "and again"));
        mini.question(nativeRun, 1, "q-00000000000000d3", "Turn one?");
        remote.poll(new JSONObject().put("nodeId", "mac-mini"), null);
        check(row(store, nativeRun).getInt("turn") == 2 && !row(store, nativeRun).has("ask"), "a question of an earlier turn never lands on the new one");
        clock.addAndGet(2 * 86_400_000L);
        check(manager.fleet(clock.get()).isNull("latest"), "a completed run older than a day is not shown as just finished");

        // ---- handoff.
        System.out.println("handoff");
        rejects("UNSUPPORTED_PARAMETER", () -> group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "x").put("shell", "rm"), null));
        for (JSONObject bad : List.of(new JSONObject(), new JSONObject().put("prompt", "  "), new JSONObject().put("prompt", 3),
                new JSONObject().put("prompt", "x".repeat(16_001)), new JSONObject().put("prompt", "x").put("title", ""),
                new JSONObject().put("prompt", "x").put("title", "---"), new JSONObject().put("prompt", "x").put("nodeId", "../mac"),
                new JSONObject().put("prompt", "x").put("attachments", new JSONArray().put(new JSONObject().put("kind", "link").put("url", "file:///etc"))),
                new JSONObject().put("prompt", "x").put("attachments", new JSONArray().put(new JSONObject().put("kind", "exe"))),
                new JSONObject().put("prompt", "x").put("attachments", new JSONArray().put(new JSONObject().put("kind", "text").put("text", "a").put("path", "/x"))),
                new JSONObject().put("prompt", "x").put("attachments", "nope")))
            rejects("FUSION_ARGUMENT_INVALID", () -> group.control("fusion/fleet/handoff", bad, null));
        JSONArray nine = new JSONArray();
        for (int i = 0; i < 9; i++) nine.put(new JSONObject().put("kind", "file").put("name", "f" + i));
        rejects("FUSION_ARGUMENT_INVALID", () -> group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "x").put("attachments", nine), null));
        rejects("REMOTE_NODE_NOT_FOUND", () -> group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "x").put("nodeId", "ghost"), null));
        JSONObject handed = group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "- Read this article and summarize it\nkeep it short")
                .put("attachments", new JSONArray().put(new JSONObject().put("kind", "link").put("title", "The article").put("url", "https://example.com/a"))
                        .put(new JSONObject().put("kind", "file").put("name", "notes.pdf"))), null);
        check(handed.getBoolean("handedOff") && handed.getJSONObject("task").getString("nodeId").equals("mac-mini"), "handed off to the default machine");
        check(mini.lastStart.getString("title").equals("Read this article and summarize it")
                && mini.lastStart.getString("prompt").equals("- Read this article and summarize it\nkeep it short\n\nAttachments:\n- The article — https://example.com/a\n- File on the phone: notes.pdf"),
                "the title is the prompt's first line (no leading dash); attachments are listed under the prompt");
        check(row(store, handed.getJSONObject("task").getString("taskId")).getString("threadId").equals(MAIN), "the main chat is the conversation it wakes");
        group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "Air please").put("nodeId", "macbook-air").put("title", "Air job"), null);
        check(air.lastStart.getString("title").equals("Air job"), "a named machine and title are used as given");
        nodeConfig[0] = new JSONObject(config().toString()).put("nodes", new JSONArray());
        rejects("DELEGATE_NO_NODE", () -> group.control("fusion/fleet/handoff", new JSONObject().put("prompt", "x"), null));
        group.refresh(feed);
        section = feed.await(feed.seq(), 3_000).getJSONObject("fleet");
        check(!section.getBoolean("ready") && section.getJSONArray("nodes").length() == 1 && node(section, "phone") != null,
                "no Mac configured: not ready, the phone's row only");
        rejects("HAIPRO_ACTION_INVALID", () -> group.control("fusion/fleet/nope", new JSONObject(), null));

        // ---- without delegated work, and through the family loader.
        FusionFleetActions bare = new FusionFleetActions(new FusionFleetActions.Delegates() {
            public RemoteDelegateManager manager() { return null; }
            public RemoteNodeBridge remote() { return remote; }
        }, () -> 0, clock::get, 0);
        FusionFeed other = new FusionFeed(bytes -> true);
        bare.start(other);
        rejects("FUSION_ANSWER_UNSUPPORTED", () -> FusionActions.callHook("delegate.answer", new JSONObject().put("taskId", first).put("askId", q1).put("optionId", "yes")));
        rejects("DELEGATE_UNAVAILABLE", () -> bare.control("fusion/fleet/handoff", new JSONObject().put("prompt", "x"), null));
        other.close();
        FusionActions.resetForTest();
        File dir = Files.createTempDirectory("fusion-fleet").toFile();
        dir.deleteOnExit();
        FusionActions family = new FusionActions(dir, new FusionFeed(bytes -> true));
        check(!family.loadedGroups().contains("fleet"), "without HaiPro (no node bridge) the fleet group does not start");
        rejects("FUSION_GROUP_UNAVAILABLE", () -> family.control("fusion/fleet/status", new JSONObject(), null));
        FusionActions.resetForTest();
        feed.close();
        System.out.println("FusionFleetTest: " + checks + " checks passed");
    }
}
