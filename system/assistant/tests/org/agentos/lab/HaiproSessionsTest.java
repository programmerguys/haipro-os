package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro conversation desk. Lookup: `sessions/list` and `sessions/read` over this phone's chat projection
 * (listing, keyword and content search, archived and deleted conversations, noise filtering, paging, truncation)
 * and over two machines through signed synchronous calls (routing, default node, `scope:"all"` merging, an
 * unreachable machine, forged or tampered answers, untrusted rows). Management: `sessions/create|send|stop|rename|
 * archive|unarchive|delete` on this phone through a fake runtime (queued sends, the main chat's guard rails, send
 * backlog and rate budget, validation) and `sessions.send` / `sessions.stop` routed to a Mac that enabled them.
 */
public final class HaiproSessionsTest {
    private static int checks;
    static final String A = "aaaaaaaa-0000-4000-8000-0000000000a1", B = "bbbbbbbb-0000-4000-8000-0000000000b2",
            C = "cccccccc-0000-4000-8000-0000000000c3", D = "dddddddd-0000-4000-8000-0000000000d4",
            E = "eeeeeeee-0000-4000-8000-0000000000e5", H = "ffffffff-0000-4000-8000-0000000000f6";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** Test-only shared secrets (32+ characters); production secrets come from env or owner-only files. */
    static final String HEX_DIGITS = "0123456789abcdef";
    static final String MINI_SECRET = HEX_DIGITS + HEX_DIGITS, AIR_SECRET = new StringBuilder(MINI_SECRET).reverse().toString();
    static final Map<String, String> ENV = Map.of("HAIPRO_NODE_MAC_MINI_SECRET", MINI_SECRET, "HAIPRO_NODE_MACBOOK_AIR_SECRET", AIR_SECRET,
            "HAIPRO_NODE_LINUX_SECRET", MINI_SECRET);
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    /** 2027-01-15 in seconds: the native runtime writes conversation times in seconds. */
    static final long T = 1_800_000_000L;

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

    /** One Mac answering sessions.list / sessions.read the way haipro-node-bridge.py does: a signed RESPONSE bound to the request. */
    static final class FakeMac {
        final String id;
        final byte[] secret;
        final List<JSONObject> sessions = new ArrayList<>();
        final Map<String, JSONArray> messages = new HashMap<>();
        /** Extra header fields a read answers with (originSource, adopted, adoptedTaskId, cwd, importedFrom), per provider/sessionId. */
        final Map<String, JSONObject> readExtra = new HashMap<>();
        final List<JSONObject> requests = new ArrayList<>();
        boolean tamper, mismatch, offline;
        /** A bridge from before maxResponseBytes: refuses unknown fields, clips at maxCharsPerMessage (80-8000, default 1200). */
        boolean legacy;

        FakeMac(String id, String secret) { this.id = id; this.secret = secret.getBytes(StandardCharsets.UTF_8); }

        RemoteNodeBridge.Response handle(String method, String path, Map<String, String> headers, byte[] body) throws Exception {
            if (offline) throw new IOException("REMOTE_NODE_UNREACHABLE");
            RemoteNodeBridge.verify(secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, path, body, clock.get());
            JSONObject request = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONObject input = request.getJSONObject("input");
            requests.add(new JSONObject().put("task", request.getString("task")).put("input", input));
            JSONObject result;
            switch (request.getString("task")) {
                case "sessions.list" -> {
                    JSONArray rows = new JSONArray();
                    String query = input.optString("query").toLowerCase(java.util.Locale.ROOT);
                    for (JSONObject row : sessions) {
                        if (!input.optString("provider").isEmpty() && !input.getString("provider").equals(row.optString("provider"))) continue;
                        if (!query.isEmpty() && !row.optString("title").toLowerCase(java.util.Locale.ROOT).contains(query)) continue;
                        rows.put(new JSONObject(row.toString()));
                    }
                    result = new JSONObject().put("sessions", rows);
                }
                case "sessions.read" -> {
                    if (legacy && (input.has("maxResponseBytes") || input.optInt("maxCharsPerMessage", 1200) < 80 || input.optInt("maxCharsPerMessage", 1200) > 8000))
                        return new RemoteNodeBridge.Response(400, "{\"error\":\"INPUT_INVALID\"}");
                    JSONArray all = messages.get(input.getString("provider") + "/" + input.getString("sessionId"));
                    if (all == null) return new RemoteNodeBridge.Response(404, "{\"error\":\"SESSION_NOT_FOUND\"}");
                    int before = input.optInt("beforeSeq", Integer.MAX_VALUE), limit = input.getInt("limit");
                    JSONArray page = new JSONArray();
                    int end = 0;
                    for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).optInt("seq", 0) < before) end = i + 1;
                    int start = Math.max(0, end - limit);
                    for (int i = start; i < end; i++) {
                        JSONObject one = new JSONObject(all.getJSONObject(i).toString());
                        int cap = input.optInt("maxCharsPerMessage", legacy ? 1200 : 0);
                        String text = one.optString("text");
                        if (cap > 0 && text.length() > cap) one.put("text", text.substring(0, cap - 1) + "…").put("truncated", true).put("chars", text.length());
                        page.put(one);
                    }
                    result = new JSONObject().put("title", "Remote " + input.getString("sessionId")).put("messages", page).put("hasMore", start > 0);
                    JSONObject extra = readExtra.get(input.getString("provider") + "/" + input.getString("sessionId"));
                    for (String key : extra == null ? java.util.Set.<String>of() : extra.keySet()) result.put(key, extra.get(key));
                }
                case "sessions.send" -> {
                    if (input.getString("sessionId").equals("missing")) return new RemoteNodeBridge.Response(404, "{\"error\":\"SESSION_NOT_FOUND\"}");
                    result = new JSONObject().put("provider", input.getString("provider")).put("sessionId", input.getString("sessionId"))
                            .put("sent", true).put("accepted", true);
                }
                case "sessions.stop" -> result = new JSONObject().put("provider", input.getString("provider")).put("sessionId", input.getString("sessionId"))
                        .put("stopped", true);
                default -> { return new RemoteNodeBridge.Response(403, "{\"error\":\"TASK_NOT_ALLOWED\"}"); }
            }
            String requestId = mismatch ? "rt_000000000000000000000000" : request.getString("taskId");
            String payload = new JSONObject().put("node", id).put("requestId", requestId).put("task", request.getString("task")).put("result", result).toString();
            String timestamp = Long.toString(clock.get() / 1000);
            String signature = RemoteNodeBridge.signature(secret, timestamp, "RESPONSE", "/v1/tasks/dispatch", payload.getBytes(StandardCharsets.UTF_8));
            if (tamper) payload = payload.replace("Remote", "Forged");
            return new RemoteNodeBridge.Response(200, new JSONObject().put("accepted", true).put("taskId", request.getString("taskId"))
                    .put("result", new JSONObject().put("payload", payload).put("timestamp", timestamp).put("signature", signature)).toString());
        }
    }

    /** This phone's conversation runtime as SessionDirectory drives it, recording every call. */
    static final class FakeRuntime implements SessionDirectory.Actuator {
        final File root;
        final Map<String, String> active = new HashMap<>();
        final Map<String, String> titles = new HashMap<>();
        final List<JSONObject> queued = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        int created, cancelled;
        boolean failRename;

        FakeRuntime(File root) { this.root = root; }

        public String create() throws Exception {
            String id = String.format("12345678-0000-4000-8000-%012d", ++created);
            calls.add("create");
            write(new File(root, "agent-view/" + id + ".json"), new JSONObject().put("id", id).put("turns", new JSONArray()));
            return id;
        }
        public void rename(String id, String title) throws Exception {
            calls.add("rename " + id);
            if (failRename) throw new IOException("SESSIONS_CONTROL_FAILED");
            titles.put(id, title);
        }
        public JSONObject remove(String id, String target) throws Exception {
            calls.add(target + " " + id);
            write(new File(root, "thread-availability/" + id + ".json"), new JSONObject().put("threadId", id).put("state", target.equals("delete") ? "deleted" : "archived"));
            return new JSONObject().put("threadId", id).put("target", target).put("status", "pending");
        }
        public void unarchive(String id) throws Exception {
            calls.add("unarchive " + id);
            write(new File(root, "thread-availability/" + id + ".json"), new JSONObject().put("threadId", id).put("state", "current"));
        }
        public String activeTurn(String id) { return active.getOrDefault(id, ""); }
        public void interrupt(String id, String turn) {
            calls.add("interrupt " + id + " " + turn);
            active.remove(id);
        }
        public String queue(String id, String text, String model) throws Exception {
            calls.add("queue " + id);
            queued.add(new JSONObject().put("sessionId", id).put("text", text).put("model", model).put("started", false));
            return Integer.toString(queued.size());
        }
        public int cancelQueued(String id) throws Exception {
            calls.add("cancel " + id);
            int n = 0;
            for (java.util.Iterator<JSONObject> it = queued.iterator(); it.hasNext(); ) {
                JSONObject task = it.next();
                if (task.getString("sessionId").equals(id) && !task.getBoolean("started")) { it.remove(); n++; }
            }
            cancelled += n;
            return n;
        }
        public int pendingSends(String id) throws Exception {
            int n = 0;
            for (JSONObject task : queued) if (task.getString("sessionId").equals(id) && !task.getBoolean("started")) n++;
            return n;
        }
        /** The broker ran every queued task. */
        void drain() throws Exception { for (JSONObject task : queued) task.put("started", true); }
    }

    static JSONObject config() throws Exception {
        JSONArray sessionTasks = new JSONArray().put("sessions.list").put("sessions.read");
        JSONArray writeTasks = new JSONArray().put("sessions.list").put("sessions.read").put("sessions.send").put("sessions.stop");
        return new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("delegateDefaultNode", "mac-mini")
                .put("trustedHosts", new JSONArray().put("mac-mini.example.net").put("air.example.net").put("linux.example.net"))
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("id", "linux-box").put("label", "Linux box").put("url", "http://linux.example.net:8787")
                                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_NODE_LINUX_SECRET"))
                        .put(new JSONObject().put("id", "macbook-air").put("label", "MacBook Air").put("url", "http://air.example.net:8787")
                                .put("tasks", sessionTasks).put("secretEnv", "HAIPRO_NODE_MACBOOK_AIR_SECRET"))
                        .put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("url", "http://mac-mini.example.net:8787")
                                .put("tasks", writeTasks).put("secretEnv", "HAIPRO_NODE_MAC_MINI_SECRET")));
    }

    static JSONObject user(String text) throws Exception {
        return new JSONObject().put("type", "userMessage").put("id", "u").put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
    }

    static JSONObject agent(String text, Object phase) throws Exception {
        return new JSONObject().put("type", "agentMessage").put("id", "a").put("text", text).put("phase", phase);
    }

    static void write(File file, JSONObject value) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), value.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** A runtime directory shaped like the broker's: agent-view/threads.json, agent-view/<id>.json, thread-availability/<id>.json. */
    static File runtime() throws Exception {
        File root = Files.createTempDirectory("haipro-sessions").toFile();
        File views = new File(root, "agent-view");
        JSONArray rows = new JSONArray()
                .put(new JSONObject().put("id", A).put("name", "Trip planning").put("preview", "Book the hotel").put("createdAt", T - 900).put("updatedAt", T - 100)
                        .put("lastUserText", "Which hotel near the station?").put("lastUserAt", (T - 50) * 1000).put("status", new JSONObject().put("type", "idle")))
                .put(new JSONObject().put("id", B).put("name", "Weekly report").put("preview", "Draft the summary").put("createdAt", T - 5000).put("updatedAt", T - 4000))
                .put(new JSONObject().put("id", H).put("name", "Internal title generator").put("updatedAt", T))
                .put(new JSONObject().put("id", D).put("name", "Deleted chat").put("updatedAt", T - 10))
                .put(new JSONObject().put("id", "not-a-thread").put("name", "Broken row"));
        write(new File(views, "threads.json"), new JSONObject().put("data", rows).put("source", "app-server"));
        JSONArray turns = new JSONArray()
                .put(new JSONObject().put("id", "turn-1").put("items", new JSONArray()
                        .put(new JSONObject().put("type", "userMessage").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "text").put("text", "<environment_context>\n<cwd>/work</cwd>\n</environment_context>"))
                                .put(new JSONObject().put("type", "text").put("text", "Find a hotel near the station"))
                                .put(new JSONObject().put("type", "image").put("text", "[Image data omitted]"))))
                        .put(new JSONObject().put("type", "reasoning").put("summary", new JSONArray().put("secret chain of thought")))
                        .put(agent("Let me search the map first.", "commentary"))
                        .put(new JSONObject().put("type", "commandExecution").put("command", "curl internal"))
                        .put(agent("The Riverside Inn is a 3-minute walk, 480 per night.", "final_answer"))))
                .put(new JSONObject().put("id", "turn-2").put("items", new JSONArray()
                        .put(user("And breakfast?"))
                        .put(agent("Breakfast is included until 10:00. " + "x".repeat(3000), JSONObject.NULL))));
        for (int i = 3; i <= 14; i++)
            turns.put(new JSONObject().put("id", "turn-" + i).put("items", new JSONArray().put(user("question " + i)).put(agent("answer " + i, "final_answer"))));
        write(new File(views, A + ".json"), new JSONObject().put("id", A).put("name", "Trip planning").put("turns", turns));
        write(new File(views, B + ".json"), new JSONObject().put("id", B).put("name", "Weekly report").put("turns", new JSONArray()
                .put(new JSONObject().put("id", "t").put("items", new JSONArray().put(user("Summarize the Zephyr migration status")).put(agent("Zephyr is 80% migrated.", "final_answer"))))));
        write(new File(views, H + ".json"), new JSONObject().put("id", H).put("turns", new JSONArray()));
        write(new File(views, D + ".json"), new JSONObject().put("id", D).put("name", "Deleted chat").put("turns", new JSONArray()));
        // Archived conversation: gone from threads.json, projection kept beside its marker.
        write(new File(views, C + ".json"), new JSONObject().put("id", C).put("name", "Old archived budget").put("updatedAt", T - 9000)
                .put("turns", new JSONArray().put(new JSONObject().put("id", "t").put("items", new JSONArray().put(user("budget for Q3")).put(agent("Q3 budget is 12k.", "final_answer"))))));
        write(new File(root, "thread-availability/" + C + ".json"), new JSONObject().put("schema", "taku.thread-availability/1").put("threadId", C).put("state", "archived"));
        write(new File(root, "thread-availability/" + D + ".json"), new JSONObject().put("schema", "taku.thread-availability/1").put("threadId", D).put("state", "deleted"));
        // A deleted marker without a projection, and an archived marker whose projection is gone: neither may surface.
        write(new File(root, "thread-availability/" + E + ".json"), new JSONObject().put("threadId", E).put("state", "archived"));
        return root;
    }

    static JSONObject call(HaiproControl control, String action, JSONObject spec) throws Exception {
        return control.control(new JSONObject(spec.toString()).put("action", action));
    }

    public static void main(String[] args) throws Exception {
        File root = runtime();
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
        RemoteNodeBridge remote = new RemoteNodeBridge(HaiproSessionsTest::config, ENV::get, new Memory(), transport, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, publisher);
        rejects("SESSIONS_UNAVAILABLE", () -> call(control, "sessions/list", new JSONObject()));
        SessionDirectory directory = new SessionDirectory(new File(root, "agent-view"), remote);
        directory.hidden = id -> id.equals(H);
        control.attachSessions(directory);
        check(HaiproControl.ACTIONS.containsAll(java.util.Set.of("sessions/list", "sessions/read")), "Actions registered");
        check(HaiproControl.ACTIONS.containsAll(SessionDirectory.WRITE_ACTIONS) && SessionDirectory.WRITE_ACTIONS.size() == 7, "Write actions registered");

        local(control);
        localRead(control);
        validation(control);
        remoteCalls(control, mini, air);
        brokenConfig(root, items);
        manage(control, directory, root);
        remoteWrites(control, directory, mini, air);
        harness();
        System.out.println("HaiproSessionsTest passed (" + checks + " checks)");
    }

    static void local(HaiproControl control) throws Exception {
        JSONObject list = call(control, "sessions/list", new JSONObject().put("scope", "local"));
        JSONArray rows = list.getJSONArray("sessions");
        check(rows.length() == 2, "Visible local conversations only (hidden, deleted and malformed rows dropped): " + rows);
        JSONObject first = rows.getJSONObject(0);
        check(first.getString("sessionId").equals(A) && rows.getJSONObject(1).getString("sessionId").equals(B), "Newest first");
        check(first.getString("title").equals("Trip planning") && first.getString("preview").equals("Which hotel near the station?")
                && first.getString("scope").equals("local") && first.getString("provider").equals("phone") && !first.getBoolean("archived"),
                "Row carries title, the latest user words as preview, scope and provider");
        check(first.getLong("updatedAt") == (T - 50) * 1000 && first.getLong("createdAt") == (T - 900) * 1000 && first.getString("status").equals("idle"),
                "Times normalized to milliseconds (latest activity wins); status object flattened");
        check(!first.has("lastReply") && list.getBoolean("readOnly") && !list.has("nodes"), "No internal fields; read-only marker; no remote part for local");

        JSONObject archived = call(control, "sessions/list", new JSONObject().put("scope", "local").put("includeArchived", true));
        check(archived.getJSONArray("sessions").length() == 3 && archived.getJSONArray("sessions").getJSONObject(2).getString("sessionId").equals(C)
                && archived.getJSONArray("sessions").getJSONObject(2).getBoolean("archived"), "includeArchived adds archived conversations, never deleted ones");

        JSONObject byTitle = call(control, "sessions/list", new JSONObject().put("scope", "local").put("query", "TRIP"));
        check(byTitle.getJSONArray("sessions").length() == 1 && byTitle.getJSONArray("sessions").getJSONObject(0).getString("match").equals("title"),
                "Keyword search is case-insensitive over titles and previews");
        JSONObject byContent = call(control, "sessions/list", new JSONObject().put("scope", "local").put("query", "zephyr migrated"));
        check(byContent.getJSONArray("sessions").length() == 1 && byContent.getJSONArray("sessions").getJSONObject(0).getString("sessionId").equals(B)
                && byContent.getJSONArray("sessions").getJSONObject(0).getString("match").equals("content"), "Every term must match; message content is searched too");
        check(call(control, "sessions/list", new JSONObject().put("scope", "local").put("query", "chain of thought")).getJSONArray("sessions").length() == 0,
                "Reasoning is never searchable");
        check(call(control, "sessions/list", new JSONObject().put("scope", "local").put("query", "budget")).getJSONArray("sessions").length() == 0
                && call(control, "sessions/list", new JSONObject().put("scope", "local").put("query", "budget").put("includeArchived", true)).getJSONArray("sessions").length() == 1,
                "Archived content is searched only with includeArchived");
        check(call(control, "sessions/list", new JSONObject().put("scope", "local").put("limit", 1)).getJSONArray("sessions").length() == 1, "limit");
        check(call(control, "sessions/list", new JSONObject().put("scope", "local").put("provider", "codex")).getJSONArray("sessions").length() == 0,
                "A non-phone provider never lists phone conversations");
    }

    static void localRead(HaiproControl control) throws Exception {
        JSONObject read = call(control, "sessions/read", new JSONObject().put("sessionId", A).put("limit", 50));
        JSONArray messages = read.getJSONArray("messages");
        check(messages.length() == 28, "Two first turns (4 messages) + 12 turns (24 messages), noise removed: " + messages.length());
        JSONObject m1 = messages.getJSONObject(0), m2 = messages.getJSONObject(1);
        check(m1.getInt("seq") == 1 && m1.getString("role").equals("user") && m1.getString("text").equals("Find a hotel near the station")
                && m1.getString("turnId").equals("turn-1"), "Context blocks and images are not the user's words");
        check(m2.getString("role").equals("assistant") && m2.getString("text").startsWith("The Riverside Inn"), "Commentary, reasoning and tool calls are skipped");
        check(!read.toString().contains("secret chain") && !read.toString().contains("curl internal") && !read.toString().contains("search the map"), "No noise leaks");
        JSONObject long1 = messages.getJSONObject(3);
        check(!long1.has("truncated") && long1.getString("text").length() == long1.getInt("chars") && long1.getInt("chars") > 3000
                && !read.has("truncated"), "By default a long message comes back whole");
        check(read.getString("title").equals("Trip planning") && read.getString("scope").equals("local") && !read.getBoolean("hasMore")
                && read.getBoolean("readOnly") && !read.getBoolean("archived"), "Header fields");

        JSONObject recent = call(control, "sessions/read", new JSONObject().put("scope", "local").put("sessionId", A));
        check(recent.getJSONArray("messages").length() == SessionDirectory.DEFAULT_LIMIT && recent.getBoolean("hasMore")
                && recent.getJSONArray("messages").getJSONObject(19).getInt("seq") == 28 && recent.getInt("nextBeforeSeq") == 9,
                "Default: the 20 newest messages, oldest first, with a cursor to older ones");
        JSONObject older = call(control, "sessions/read", new JSONObject().put("sessionId", A).put("beforeSeq", recent.getInt("nextBeforeSeq")).put("limit", 5));
        check(older.getJSONArray("messages").length() == 5 && older.getJSONArray("messages").getJSONObject(4).getInt("seq") == 8
                && older.getInt("nextBeforeSeq") == 4, "beforeSeq pages backwards");
        JSONObject oldest = call(control, "sessions/read", new JSONObject().put("sessionId", A).put("beforeSeq", 5).put("maxCharsPerMessage", 80));
        check(oldest.getJSONArray("messages").length() == 4 && !oldest.getBoolean("hasMore") && !oldest.has("nextBeforeSeq")
                && oldest.getJSONArray("messages").getJSONObject(3).getString("text").length() == 80, "Last page and a tighter cap");

        // No character caps any more: one 60,000-character report and 50 messages of 9000 (450,000 in all) come back whole.
        List<JSONObject> big = new ArrayList<>();
        for (int i = 1; i <= 50; i++) big.add(new JSONObject().put("seq", i).put("role", "user").put("text", String.valueOf((char) ('a' + i % 26)).repeat(9000)));
        JSONObject page = SessionDirectory.page(big, 50, 0, SessionDirectory.FULL_MESSAGES);
        int total = 0;
        for (int i = 0; i < page.getJSONArray("messages").length(); i++) total += page.getJSONArray("messages").getJSONObject(i).getString("text").length();
        check(total == 50 * 9000 && total > 24_000 && !page.getBoolean("hasMore") && !page.has("truncated")
                && page.getJSONArray("messages").getJSONObject(49).getString("text").equals(big.get(49).getString("text")), "Many long messages, all whole: " + total);
        JSONObject skim = SessionDirectory.page(big, 50, 0, 20_000);
        check(!skim.has("truncated") && skim.getJSONArray("messages").length() == 50, "A cap above every message clips nothing");
        JSONObject clipped = SessionDirectory.page(big, 50, 0, 9);
        check(clipped.getBoolean("truncated") && clipped.getJSONArray("messages").getJSONObject(0).getString("text").length() == 9
                && clipped.getJSONArray("messages").getJSONObject(0).getInt("chars") == 9000, "An explicit cap still clips");
        // The byte budget only pages: older messages wait for the next page, whole.
        JSONObject paged = SessionDirectory.page(big, 50, 0, 0, 30_000);
        check(paged.getBoolean("hasMore") && paged.getJSONArray("messages").length() == 3 && paged.getInt("nextBeforeSeq") == 48 && !paged.has("truncated"),
                "Past the page budget older messages wait, never cut: " + paged.getJSONArray("messages").length());
        // A single message larger than a whole page is the one thing cut (the memory-bomb floor), and says so.
        List<JSONObject> bomb = List.of(new JSONObject().put("seq", 1).put("role", "assistant").put("text", "报告".repeat(40_000)));
        JSONObject floor = SessionDirectory.page(bomb, 50, 0, 0, 100_000);
        JSONObject cut = floor.getJSONArray("messages").getJSONObject(0);
        check(cut.getBoolean("truncated") && cut.getInt("chars") == 80_000 && cut.getString("text").endsWith("…")
                && cut.toString().getBytes(StandardCharsets.UTF_8).length <= 100_000 && cut.getString("text").length() > 30_000, "Oversized single message floor: " + cut.getString("text").length());
        check(SessionDirectory.MAX_PAGE_BYTES + 200_000 < 6_000_000, "A full page fits the app's native socket answer");
        String emoji = "a".repeat(98) + "😀" + "b";
        check(!Character.isHighSurrogate(SessionDirectory.clip(emoji, 100).text.charAt(SessionDirectory.clip(emoji, 100).text.length() - 2)), "No split surrogate");

        JSONObject archived = call(control, "sessions/read", new JSONObject().put("sessionId", C));
        check(archived.getBoolean("archived") && archived.getJSONArray("messages").length() == 2, "An archived conversation is still readable");
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/read", new JSONObject().put("sessionId", D)));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/read", new JSONObject().put("sessionId", H)));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/read", new JSONObject().put("sessionId", E)));
        rejects("SESSIONS_ID_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", "../threads")));
    }

    static void validation(HaiproControl control) throws Exception {
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/list", new JSONObject().put("message", "hi")));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("send", "hello")));
        rejects("SESSIONS_SCOPE_INVALID", () -> call(control, "sessions/list", new JSONObject().put("scope", "everywhere")));
        rejects("SESSIONS_SCOPE_INVALID", () -> call(control, "sessions/read", new JSONObject().put("scope", "all").put("sessionId", A)));
        rejects("SESSIONS_SCOPE_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("nodeId", "mac-mini")));
        rejects("SESSIONS_LIMIT_INVALID", () -> call(control, "sessions/list", new JSONObject().put("limit", 51)));
        rejects("SESSIONS_LIMIT_INVALID", () -> call(control, "sessions/list", new JSONObject().put("limit", "5")));
        rejects("SESSIONS_LIMIT_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("limit", 0)));
        rejects("SESSIONS_QUERY_INVALID", () -> call(control, "sessions/list", new JSONObject().put("query", "q".repeat(201))));
        rejects("SESSIONS_QUERY_INVALID", () -> call(control, "sessions/list", new JSONObject().put("query", 7)));
        rejects("SESSIONS_FLAG_INVALID", () -> call(control, "sessions/list", new JSONObject().put("includeArchived", "yes")));
        rejects("SESSIONS_NODE_INVALID", () -> call(control, "sessions/list", new JSONObject().put("nodeId", "Mac Mini")));
        rejects("SESSIONS_PROVIDER_INVALID", () -> call(control, "sessions/list", new JSONObject().put("provider", "--exec")));
        rejects("SESSIONS_BEFORE_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("beforeSeq", 0)));
        rejects("SESSIONS_CHARS_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("maxCharsPerMessage", -1)));
        rejects("SESSIONS_CHARS_INVALID", () -> call(control, "sessions/read", new JSONObject().put("sessionId", A).put("maxCharsPerMessage", "9000")));
        check(call(control, "sessions/read", new JSONObject().put("sessionId", A).put("maxCharsPerMessage", 9000)).getJSONArray("messages").length() > 0
                && call(control, "sessions/read", new JSONObject().put("sessionId", A).put("maxCharsPerMessage", 0)).getJSONArray("messages").length() > 0,
                "maxCharsPerMessage above 8000 and 0 (whole) are accepted");
        rejects("SESSIONS_ID_INVALID", () -> call(control, "sessions/read", new JSONObject()));
    }

    static void remoteCalls(HaiproControl control, FakeMac mini, FakeMac air) throws Exception {
        mini.sessions.add(new JSONObject().put("provider", "codex").put("sessionId", "019a-mini-1").put("title", "Refactor the trip planner")
                .put("updatedAt", T - 20).put("preview", "split the module"));
        mini.sessions.add(new JSONObject().put("provider", "claude").put("sessionId", "sess_mini_2").put("title", "Release notes").put("updatedAt", (T - 6000) * 1000));
        mini.sessions.add(new JSONObject().put("provider", "claude").put("sessionId", "-rf").put("title", "bad id dropped"));
        mini.sessions.add(new JSONObject().put("provider", "Bad Provider").put("sessionId", "ok-id").put("title", "bad provider dropped"));
        mini.sessions.add(new JSONObject().put("provider", "codex").put("sessionId", "019a-mini-3").put("title", "T".repeat(500)).put("updatedAt", T - 7000));
        air.sessions.add(new JSONObject().put("provider", "claude").put("sessionId", "sess_air_1").put("title", "Trip photos").put("updatedAt", T - 3000));
        JSONArray history = new JSONArray().put(new JSONObject().put("seq", "x").put("role", "user").put("text", "dropped: seq not a number"));
        for (int i = 1; i <= 30; i++) history.put(new JSONObject().put("seq", i).put("role", i % 2 == 1 ? "user" : "assistant").put("text", "remote line " + i).put("at", T + i));
        history.put(new JSONObject().put("seq", 31).put("role", "tool").put("text", "z".repeat(5000)));
        mini.messages.put("codex/019a-mini-1", history);

        // Explicit node.
        JSONObject list = call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini"));
        JSONArray rows = list.getJSONArray("sessions");
        check(rows.length() == 3, "Rows with an invalid ID or provider are dropped: " + rows);
        check(rows.getJSONObject(0).getString("sessionId").equals("019a-mini-1") && rows.getJSONObject(0).getString("nodeId").equals("mac-mini")
                && rows.getJSONObject(0).getString("nodeLabel").equals("Mac mini") && rows.getJSONObject(0).getString("scope").equals("remote")
                && rows.getJSONObject(0).getLong("updatedAt") == (T - 20) * 1000, "Remote rows are annotated and time-normalized");
        check(rows.getJSONObject(2).getString("title").length() == SessionDirectory.TITLE_CHARS && list.getBoolean("untrusted"), "Remote titles are clipped");
        check(mini.requests.get(mini.requests.size() - 1).getString("task").equals("sessions.list")
                && mini.requests.get(mini.requests.size() - 1).getJSONObject("input").getInt("limit") == 20, "sessions.list goes to the named Mac with the limit");
        check(air.requests.isEmpty(), "Only the named Mac is asked");

        // Query and provider are forwarded.
        JSONObject filtered = call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini").put("query", "release").put("provider", "claude"));
        check(filtered.getJSONArray("sessions").length() == 1 && filtered.getJSONArray("sessions").getJSONObject(0).getString("sessionId").equals("sess_mini_2")
                && mini.requests.get(mini.requests.size() - 1).getJSONObject("input").getString("provider").equals("claude"), "query and provider reach the Mac");

        // scope=all: phone + both Macs merged newest first.
        JSONObject all = call(control, "sessions/list", new JSONObject());
        JSONArray merged = all.getJSONArray("sessions");
        List<String> order = new ArrayList<>();
        for (int i = 0; i < merged.length(); i++) order.add(merged.getJSONObject(i).getString("sessionId"));
        check(order.equals(List.of("019a-mini-1", A, "sess_air_1", B, "sess_mini_2", "019a-mini-3")), "scope=all merges by time: " + order);
        check(all.getJSONArray("nodes").length() == 2 && !all.has("errors") && all.getInt("total") == 6, "Both session-enabled Macs asked, the Linux box not");
        JSONObject trip = call(control, "sessions/list", new JSONObject().put("query", "trip"));
        check(trip.getJSONArray("sessions").length() == 3, "Keyword across phone and Macs");

        // One Mac offline: the list still answers, with the error named.
        air.offline = true;
        JSONObject partial = call(control, "sessions/list", new JSONObject().put("scope", "all"));
        check(partial.getJSONArray("sessions").length() == 5 && partial.getJSONArray("errors").getJSONObject(0).getString("nodeId").equals("macbook-air")
                && partial.getJSONArray("errors").getJSONObject(0).getString("code").startsWith("REMOTE_NODE_UNREACHABLE"), "An offline Mac is reported, not fatal");
        rejects("REMOTE_NODE_UNREACHABLE", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "macbook-air")));
        air.offline = false;

        rejects("SESSIONS_NODE_NOT_ENABLED", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "linux-box")));
        rejects("REMOTE_NODE_NOT_FOUND", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "nowhere")));

        // Remote read: default node (delegateDefaultNode = mac-mini), paging, re-clipping, role normalization.
        int before = mini.requests.size();
        JSONObject read = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "019a-mini-1").put("limit", 5));
        JSONArray messages = read.getJSONArray("messages");
        check(mini.requests.size() == before + 1 && mini.requests.get(before).getString("task").equals("sessions.read")
                && !mini.requests.get(before).getJSONObject("input").has("maxCharsPerMessage")
                && mini.requests.get(before).getJSONObject("input").getInt("maxResponseBytes") == SessionDirectory.REMOTE_READ_BYTES,
                "sessions.read goes to the default Mac asking for whole messages and naming the answer size it accepts");
        check(messages.length() == 5 && messages.getJSONObject(4).getInt("seq") == 31 && messages.getJSONObject(4).getString("role").equals("other")
                && messages.getJSONObject(4).getString("text").length() == 5000 && !messages.getJSONObject(4).has("truncated"),
                "Unknown roles become other; remote text is not clipped");
        JSONObject skimmed = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "019a-mini-1")
                .put("limit", 1).put("maxCharsPerMessage", 120));
        check(mini.requests.get(mini.requests.size() - 1).getJSONObject("input").getInt("maxCharsPerMessage") == 120
                && skimmed.getJSONArray("messages").getJSONObject(0).getString("text").length() == 120 && skimmed.getJSONArray("messages").getJSONObject(0).getBoolean("truncated")
                && skimmed.getJSONArray("messages").getJSONObject(0).getInt("chars") == 5000, "An explicit cap reaches the Mac and the phone");

        // A long research report and a long code answer (50,000 and 120,000 characters, 300 KB+ of UTF-8) come back whole.
        JSONArray reports = new JSONArray()
                .put(new JSONObject().put("seq", 1).put("role", "user").put("text", "写一份完整的调研报告"))
                .put(new JSONObject().put("seq", 2).put("role", "assistant").put("text", "调研结论：".repeat(10_000)))
                .put(new JSONObject().put("seq", 3).put("role", "assistant").put("text", "fun main() { println(\"x\") }\n".repeat(4_000)));
        mini.messages.put("claude/sess_long", reports);
        JSONObject whole = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "claude").put("sessionId", "sess_long"));
        JSONArray wholeMessages = whole.getJSONArray("messages");
        check(wholeMessages.length() == 3 && wholeMessages.getJSONObject(1).getString("text").equals(reports.getJSONObject(1).getString("text"))
                && wholeMessages.getJSONObject(2).getString("text").equals(reports.getJSONObject(2).getString("text"))
                && !whole.has("truncated") && whole.toString().getBytes(StandardCharsets.UTF_8).length > 250_000, "Long remote messages are not cut");

        // A Mac bridge from before maxResponseBytes refuses the field: the phone asks again the old way, and says what was cut.
        mini.legacy = true;
        int legacyBefore = mini.requests.size();
        JSONObject legacyRead = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "claude").put("sessionId", "sess_long"));
        JSONObject legacyReport = legacyRead.getJSONArray("messages").getJSONObject(1);
        check(mini.requests.size() == legacyBefore + 2 && !mini.requests.get(legacyBefore + 1).getJSONObject("input").has("maxResponseBytes")
                && mini.requests.get(legacyBefore + 1).getJSONObject("input").getInt("maxCharsPerMessage") == SessionDirectory.LEGACY_MAX_MESSAGE_CHARS
                && legacyReport.getBoolean("truncated") && legacyReport.getInt("chars") == 50_000 && legacyReport.getString("text").length() == 8000
                && legacyRead.getBoolean("truncated"), "Legacy bridge fallback: " + legacyReport.optInt("chars"));
        mini.legacy = false;
        check(read.getBoolean("hasMore") && read.getInt("nextBeforeSeq") == 27 && read.getString("title").equals("Remote 019a-mini-1")
                && read.getString("nodeId").equals("mac-mini") && read.getBoolean("untrusted") && messages.getJSONObject(0).getLong("at") == (T + 27) * 1000,
                "Remote paging cursor and header");
        JSONObject older = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini").put("provider", "codex")
                .put("sessionId", "019a-mini-1").put("beforeSeq", 27).put("limit", 50));
        check(older.getJSONArray("messages").length() == 26 && !older.getBoolean("hasMore")
                && mini.requests.get(mini.requests.size() - 1).getJSONObject("input").getInt("beforeSeq") == 27, "beforeSeq reaches the Mac");
        rejects("REMOTE_CALL_REJECTED:SESSION_NOT_FOUND", () -> call(control, "sessions/read", new JSONObject().put("scope", "remote")
                .put("provider", "codex").put("sessionId", "missing")));
        rejects("SESSIONS_PROVIDER_INVALID", () -> call(control, "sessions/read", new JSONObject().put("scope", "remote").put("sessionId", "019a-mini-1")));
        rejects("SESSIONS_ID_INVALID", () -> call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "-p")));
        rejects("SESSIONS_NODE_NOT_ENABLED", () -> call(control, "sessions/read", new JSONObject().put("scope", "remote").put("nodeId", "linux-box")
                .put("provider", "codex").put("sessionId", "x1")));

        // Built-in scanners on the Mac (Claude Code / Codex / T3): where a conversation lives and whether it became a HaiPro
        // native run pass through, re-checked; `source` is the same as `provider`.
        String adoptedRun = "dg_0123456789abcdef01234567";
        mini.sessions.add(new JSONObject().put("provider", "t3").put("sessionId", "thread-alpha").put("title", "Refactor the sync engine")
                .put("updatedAt", T - 10).put("originSource", "t3").put("adopted", true).put("adoptedTaskId", adoptedRun).put("cwd", "/srv/work/repo")
                .put("updatedAtMs", (T - 10) * 1000));
        mini.sessions.add(new JSONObject().put("provider", "claude").put("sessionId", "sess_mini_4").put("title", "Unadopted").put("updatedAt", T - 11)
                .put("originSource", "claude").put("adopted", false).put("adoptedTaskId", JSONObject.NULL).put("cwd", "relative/not-kept"));
        mini.sessions.add(new JSONObject().put("provider", "codex").put("sessionId", "sess_mini_5").put("title", "Forged adoption").put("updatedAt", T - 12)
                .put("originSource", "phone").put("adopted", true).put("adoptedTaskId", "../../etc").put("mirrorOf", new JSONObject().put("source", "t3").put("sessionId", "thread-beta")));
        JSONArray scanned = call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini")).getJSONArray("sessions");
        Map<String, JSONObject> byId = new HashMap<>();
        for (int i = 0; i < scanned.length(); i++) byId.put(scanned.getJSONObject(i).getString("sessionId"), scanned.getJSONObject(i));
        JSONObject alpha = byId.get("thread-alpha"), unadopted = byId.get("sess_mini_4"), forged = byId.get("sess_mini_5");
        check(alpha.getString("originSource").equals("t3") && alpha.getBoolean("adopted") && alpha.getString("adoptedTaskId").equals(adoptedRun)
                && alpha.getString("cwd").equals("/srv/work/repo") && alpha.getLong("updatedAtMs") == alpha.getLong("updatedAt"), "Adoption fields pass through");
        check(unadopted.getString("originSource").equals("claude") && !unadopted.getBoolean("adopted") && unadopted.isNull("adoptedTaskId") && !unadopted.has("cwd"),
                "Not adopted: adoptedTaskId is null; a relative cwd is dropped");
        check(forged.getString("originSource").equals("codex") && !forged.getBoolean("adopted") && forged.isNull("adoptedTaskId")
                && forged.getJSONObject("mirrorOf").getString("sessionId").equals("thread-beta"), "A forged origin or run ID is not believed");
        check(byId.get("019a-mini-1").getString("originSource").equals("codex") && !byId.get("019a-mini-1").getBoolean("adopted"),
                "Rows from an older bridge read as not adopted, from their provider");
        call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini").put("source", "t3"));
        check(mini.requests.get(mini.requests.size() - 1).getJSONObject("input").getString("provider").equals("t3"), "source reaches the Mac as provider");
        rejects("SESSIONS_PROVIDER_INVALID", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote").put("provider", "codex").put("source", "t3")));
        mini.messages.put("haipro/" + adoptedRun, new JSONArray().put(new JSONObject().put("seq", 1).put("role", "user").put("text", "Split the sync engine").put("at", T))
                .put(new JSONObject().put("seq", 2).put("role", "assistant").put("text", "Done.").put("timestampMs", (T + 5) * 1000)));
        mini.readExtra.put("haipro/" + adoptedRun, new JSONObject().put("originSource", "haipro").put("adopted", true).put("adoptedTaskId", adoptedRun)
                .put("cwd", "/srv/work/repo").put("importedFrom", new JSONObject().put("source", "t3").put("sessionId", "thread-alpha")));
        JSONObject nativeRead = call(control, "sessions/read", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini").put("source", "haipro").put("sessionId", adoptedRun));
        check(nativeRead.getString("provider").equals("haipro") && nativeRead.getString("originSource").equals("haipro") && nativeRead.getBoolean("adopted")
                && nativeRead.getString("adoptedTaskId").equals(adoptedRun) && nativeRead.getJSONObject("importedFrom").getString("sessionId").equals("thread-alpha")
                && nativeRead.getString("cwd").equals("/srv/work/repo"), "An adopted run reads with its origin");
        JSONArray nativeMessages = nativeRead.getJSONArray("messages");
        check(nativeMessages.getJSONObject(0).getLong("timestampMs") == T * 1000 && nativeMessages.getJSONObject(1).getLong("timestampMs") == (T + 5) * 1000
                && nativeMessages.getJSONObject(1).getLong("at") == (T + 5) * 1000, "Messages carry timestampMs (from at or timestampMs)");
        for (String id : List.of("thread-alpha", "sess_mini_4", "sess_mini_5")) mini.sessions.removeIf(row -> row.optString("sessionId").equals(id));

        // Forged or replayed answers never reach the agent.
        mini.tamper = true;
        rejects("REMOTE_SIGNATURE_INVALID", () -> call(control, "sessions/read", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "019a-mini-1")));
        mini.tamper = false;
        mini.mismatch = true;
        rejects("REMOTE_CALL_MISMATCH", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini")));
        mini.mismatch = false;
        for (FakeMac mac : List.of(mini, air))
            for (JSONObject request : mac.requests)
                check(request.getString("task").equals("sessions.list") || request.getString("task").equals("sessions.read"), "Lookups send only lookup tasks");
    }

    static void brokenConfig(File root, WorkItemStore items) throws Exception {
        RemoteNodeBridge broken = new RemoteNodeBridge(() -> { throw new SecurityException("REMOTE_CONFIG_PERMISSIONS"); }, ENV::get, new Memory(),
                (method, url, headers, body) -> { throw new IOException("unreachable"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), broken, (source, fields) -> new JSONObject());
        control.attachSessions(new SessionDirectory(new File(root, "agent-view"), broken));
        JSONObject all = call(control, "sessions/list", new JSONObject());
        check(all.getJSONArray("sessions").length() == 3 && all.getJSONArray("errors").getJSONObject(0).getString("code").equals("REMOTE_CONFIG_PERMISSIONS"),
                "A broken node config leaves the phone's own conversations listed, with the error named: " + all);
        rejects("REMOTE_CONFIG_PERMISSIONS", () -> call(control, "sessions/list", new JSONObject().put("scope", "remote")));
        check(call(control, "sessions/read", new JSONObject().put("sessionId", A)).getJSONArray("messages").length() == 20, "Local reads need no node config");
    }

    static void manage(HaiproControl control, SessionDirectory directory, File root) throws Exception {
        rejects("SESSIONS_CONTROL_UNAVAILABLE", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "hi")));
        FakeRuntime runtime = new FakeRuntime(root);
        directory.actuator = runtime;
        AtomicLong now = new AtomicLong(1_000_000L);
        directory.clock = now::get;
        String main = B;
        directory.mainThread = () -> main;

        // create: at once, optionally titled (locked) and with a first message queued in the background.
        JSONObject bare = call(control, "sessions/create", new JSONObject());
        String first = bare.getString("sessionId");
        check(bare.getBoolean("created") && !bare.getBoolean("queued") && first.matches("[a-f0-9-]{36}") && runtime.calls.equals(List.of("create")),
                "sessions/create returns the new ID at once: " + bare);
        JSONObject full = call(control, "sessions/create", new JSONObject().put("title", "  Trip budget  ").put("prompt", "Draft a budget for the trip").put("model", "gemini-3-pro"));
        String second = full.getString("sessionId");
        check(full.getString("title").equals("Trip budget") && full.getBoolean("titleLocked") && full.getBoolean("queued") && full.getString("taskId").equals("1")
                && runtime.titles.get(second).equals("Trip budget"), "Title applied and locked; first message queued: " + full);
        check(runtime.queued.get(0).getString("sessionId").equals(second) && runtime.queued.get(0).getString("text").equals("Draft a budget for the trip")
                && runtime.queued.get(0).getString("model").equals("gemini-3-pro"), "The first message and its model reach the new conversation");
        runtime.failRename = true;
        JSONObject partial = call(control, "sessions/create", new JSONObject().put("title", "Will fail"));
        check(partial.has("sessionId") && partial.getString("titleError").equals("SESSIONS_CONTROL_FAILED") && !partial.has("title"),
                "A failed rename still returns the new conversation, with the error named");
        runtime.failRename = false;
        rejects("SESSIONS_MODEL_NEEDS_PROMPT", () -> call(control, "sessions/create", new JSONObject().put("model", "gemini-3-pro")));
        rejects("SESSIONS_MODEL_INVALID", () -> call(control, "sessions/create", new JSONObject().put("prompt", "x").put("model", "--exec")));
        rejects("SESSIONS_TITLE_INVALID", () -> call(control, "sessions/create", new JSONObject().put("title", "t".repeat(121))));
        rejects("SESSIONS_TITLE_INVALID", () -> call(control, "sessions/create", new JSONObject().put("title", "   ")));
        rejects("SESSIONS_TEXT_INVALID", () -> call(control, "sessions/create", new JSONObject().put("prompt", "  ")));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/create", new JSONObject().put("sessionId", A)));

        // send: queued in the target conversation, never run inside the call; busy targets queue behind their turn.
        runtime.active.put(A, "turn-a");
        JSONObject sent = call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "Also compare the cheaper hotel"));
        check(sent.getBoolean("sent") && sent.getBoolean("queued") && sent.getBoolean("busy") && sent.getString("scope").equals("local")
                && runtime.queued.get(runtime.queued.size() - 1).getString("sessionId").equals(A) && runtime.active.get(A).equals("turn-a"),
                "A message to a busy conversation waits behind its turn: " + sent);
        JSONObject toMainIdle = call(control, "sessions/send", new JSONObject().put("scope", "local").put("sessionId", main).put("text", "Report back here")
                .put("model", "gpt-5.5"));
        check(toMainIdle.getBoolean("queued") && !toMainIdle.getBoolean("busy") && toMainIdle.getString("model").equals("gpt-5.5"),
                "Another conversation may message the main chat while it is idle");
        runtime.active.put(main, "turn-main");
        rejects("SESSIONS_SELF_SEND", () -> call(control, "sessions/send", new JSONObject().put("sessionId", main).put("text", "loop")));
        rejects("SESSIONS_ARCHIVED", () -> call(control, "sessions/send", new JSONObject().put("sessionId", C).put("text", "hi")));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/send", new JSONObject().put("sessionId", D).put("text", "hi")));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/send", new JSONObject().put("sessionId", H).put("text", "hi")));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/send", new JSONObject().put("sessionId", "99999999-0000-4000-8000-000000000099").put("text", "hi")));
        rejects("SESSIONS_ID_INVALID", () -> call(control, "sessions/send", new JSONObject().put("sessionId", "../x").put("text", "hi")));
        rejects("SESSIONS_TEXT_INVALID", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "x".repeat(16_001))));
        rejects("SESSIONS_TEXT_INVALID", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A)));
        rejects("SESSIONS_SCOPE_INVALID", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "hi").put("nodeId", "mac-mini")));
        rejects("SESSIONS_SCOPE_INVALID", () -> call(control, "sessions/send", new JSONObject().put("scope", "all").put("sessionId", A).put("text", "hi")));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "hi").put("permissionMode", "full")));

        // Backlog: well past the old cap of 3, a batch of messages may wait in one conversation; only the memory guard refuses.
        check(SessionDirectory.MAX_PENDING_SENDS >= 50, "the backlog is a memory guard, not a low slot count");
        for (int i = 2; i <= SessionDirectory.MAX_PENDING_SENDS; i++)
            call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "batch " + i));
        rejects("SESSIONS_SEND_BACKLOG", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "one past the guard")));
        // Rolling budget per conversation: two conversations bouncing messages run out of budget.
        runtime.drain();
        for (int i = 0; i < SessionDirectory.MAX_SENDS_PER_TARGET - SessionDirectory.MAX_PENDING_SENDS; i++) {
            call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "ping " + i));
            runtime.drain();
        }
        rejects("SESSIONS_SEND_RATE_LIMITED", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "one too many")));
        now.addAndGet(SessionDirectory.SEND_WINDOW_MS + 1);
        check(call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "after the window")).getBoolean("queued"),
                "The budget rolls over");

        // stop: interrupts the running turn and cancels what still waits; idle is not an error; the main chat never stops itself.
        runtime.active.put(A, "turn-a2");
        JSONObject stopped = call(control, "sessions/stop", new JSONObject().put("sessionId", A));
        check(stopped.getBoolean("stopped") && stopped.getString("interruptedTurnId").equals("turn-a2") && stopped.getInt("cancelledQueued") == 1
                && runtime.calls.contains("interrupt " + A + " turn-a2") && !runtime.active.containsKey(A), "Stop interrupts and cancels the queue: " + stopped);
        JSONObject idle = call(control, "sessions/stop", new JSONObject().put("scope", "local").put("sessionId", A));
        check(!idle.getBoolean("stopped") && !idle.has("interruptedTurnId") && idle.getInt("cancelledQueued") == 0, "Stopping an idle conversation is a no-op");
        rejects("SESSIONS_SELF_STOP", () -> call(control, "sessions/stop", new JSONObject().put("sessionId", main)));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/stop", new JSONObject().put("sessionId", A).put("text", "x")));

        // rename: locked like the owner's own.
        JSONObject renamed = call(control, "sessions/rename", new JSONObject().put("sessionId", A).put("title", "Trip planning (final)"));
        check(renamed.getBoolean("titleLocked") && runtime.titles.get(A).equals("Trip planning (final)"), "Rename");
        rejects("SESSIONS_TITLE_INVALID", () -> call(control, "sessions/rename", new JSONObject().put("sessionId", A)));
        rejects("SESSIONS_TITLE_INVALID", () -> call(control, "sessions/rename", new JSONObject().put("sessionId", A).put("title", "a\nb")));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/rename", new JSONObject().put("sessionId", D).put("title", "x")));

        // archive / unarchive / delete, with the main chat and running conversations protected.
        rejects("SESSIONS_MAIN_THREAD_PROTECTED", () -> call(control, "sessions/archive", new JSONObject().put("sessionId", main)));
        runtime.active.remove(main);
        rejects("SESSIONS_MAIN_THREAD_PROTECTED", () -> call(control, "sessions/delete", new JSONObject().put("sessionId", main)));
        runtime.active.put(A, "turn-a3");
        rejects("SESSIONS_BUSY", () -> call(control, "sessions/delete", new JSONObject().put("sessionId", A)));
        rejects("SESSIONS_BUSY", () -> call(control, "sessions/archive", new JSONObject().put("sessionId", A)));
        runtime.active.remove(A);
        check(call(control, "sessions/archive", new JSONObject().put("sessionId", C)).getBoolean("already"), "Archiving an archived conversation is a no-op");
        rejects("SESSIONS_NOT_ARCHIVED", () -> call(control, "sessions/unarchive", new JSONObject().put("sessionId", A)));
        JSONObject archived = call(control, "sessions/archive", new JSONObject().put("sessionId", A));
        check(archived.getBoolean("archived") && archived.getJSONObject("receipt").getString("target").equals("archive") && runtime.calls.contains("archive " + A),
                "Archive goes through the removal store");
        check(call(control, "sessions/read", new JSONObject().put("sessionId", A)).getBoolean("archived"), "An archived conversation reads as archived");
        rejects("SESSIONS_ARCHIVED", () -> call(control, "sessions/send", new JSONObject().put("sessionId", A).put("text", "hi")));
        JSONObject back = call(control, "sessions/unarchive", new JSONObject().put("sessionId", A));
        check(!back.getBoolean("archived") && runtime.calls.contains("unarchive " + A), "Unarchive");
        JSONObject deleted = call(control, "sessions/delete", new JSONObject().put("sessionId", second));
        check(deleted.getBoolean("deleted") && runtime.calls.contains("delete " + second), "Delete");
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/delete", new JSONObject().put("sessionId", second)));
        rejects("SESSIONS_NOT_FOUND", () -> call(control, "sessions/read", new JSONObject().put("sessionId", second)));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/delete", new JSONObject().put("sessionId", first).put("force", true)));

        // An unknown main chat (never reported) still protects whatever is running, including the caller itself.
        directory.mainThread = () -> null;
        runtime.active.put(first, "turn-self");
        rejects("SESSIONS_BUSY", () -> call(control, "sessions/delete", new JSONObject().put("sessionId", first)));
        runtime.active.clear();
        directory.mainThread = () -> { throw new IllegalStateException("broken"); };
        check(call(control, "sessions/stop", new JSONObject().put("sessionId", first)).getInt("cancelledQueued") == 0, "A broken main-chat record is unknown, not fatal");
    }

    static void remoteWrites(HaiproControl control, SessionDirectory directory, FakeMac mini, FakeMac air) throws Exception {
        directory.clock = clock::get;
        int before = mini.requests.size();
        JSONObject sent = call(control, "sessions/send", new JSONObject().put("scope", "remote").put("nodeId", "mac-mini").put("provider", "codex")
                .put("sessionId", "019a-mini-1").put("text", "Run the tests again and report"));
        JSONObject request = mini.requests.get(before);
        check(request.getString("task").equals("sessions.send") && request.getJSONObject("input").getString("text").equals("Run the tests again and report")
                && request.getJSONObject("input").getString("provider").equals("codex") && request.getJSONObject("input").length() == 3,
                "sessions.send reaches the named Mac with provider, session and text only: " + request);
        check(sent.getBoolean("sent") && sent.getBoolean("accepted") && sent.getString("scope").equals("remote") && sent.getString("nodeLabel").equals("Mac mini")
                && sent.getBoolean("untrusted"), "Remote send header: " + sent);
        JSONObject byDefault = call(control, "sessions/stop", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "019a-mini-1"));
        check(byDefault.getBoolean("stopped") && byDefault.getString("nodeId").equals("mac-mini")
                && mini.requests.get(mini.requests.size() - 1).getString("task").equals("sessions.stop"), "sessions.stop goes to the default Mac");
        rejects("SESSIONS_NODE_NOT_ENABLED", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote").put("nodeId", "macbook-air")
                .put("provider", "claude").put("sessionId", "sess_air_1").put("text", "hi")));
        rejects("SESSIONS_NODE_NOT_ENABLED", () -> call(control, "sessions/stop", new JSONObject().put("scope", "remote").put("nodeId", "macbook-air")
                .put("provider", "claude").put("sessionId", "sess_air_1")));
        for (int i = 0; i <= SessionDirectory.MAX_SENDS_PER_TARGET; i++)
            rejects("REMOTE_CALL_REJECTED:SESSION_NOT_FOUND", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote")
                    .put("provider", "codex").put("sessionId", "missing").put("text", "hi")));  // A failed send gives its budget back.
        rejects("SESSIONS_PROVIDER_INVALID", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote").put("sessionId", "019a-mini-1").put("text", "hi")));
        rejects("SESSIONS_PROVIDER_INVALID", () -> call(control, "sessions/stop", new JSONObject().put("scope", "remote").put("provider", "phone").put("sessionId", "x1")));
        rejects("SESSIONS_ID_INVALID", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "-rf").put("text", "hi")));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote").put("provider", "codex")
                .put("sessionId", "019a-mini-1").put("text", "hi").put("model", "x")));
        for (JSONObject sentRequest : air.requests) check(!sentRequest.getString("task").equals("sessions.send"), "Nothing was sent to a Mac that did not enable it");
        for (int i = 0; i < SessionDirectory.MAX_SENDS_PER_TARGET - 1; i++)
            call(control, "sessions/send", new JSONObject().put("scope", "remote").put("provider", "codex").put("sessionId", "019a-mini-1").put("text", "again " + i));
        rejects("SESSIONS_SEND_RATE_LIMITED", () -> call(control, "sessions/send", new JSONObject().put("scope", "remote").put("provider", "codex")
                .put("sessionId", "019a-mini-1").put("text", "loop")));
    }

    static void harness() throws Exception {
        String skill = Files.readString(java.nio.file.Path.of("system/assistant/assets/skills/haipro-personal-workflow/SKILL.md"));
        for (String needle : new String[]{"sessions/list", "sessions/read", "beforeSeq", "maxCharsPerMessage", "scope", "nodeId",
                "sessions/create", "sessions/send", "sessions/stop", "sessions/rename", "sessions/archive", "sessions/unarchive", "sessions/delete",
                "SESSIONS_MAIN_THREAD_PROTECTED", "SESSIONS_SELF_SEND", "SESSIONS_SEND_RATE_LIMITED", "sessions.send", "sessions.stop"})
            check(skill.contains(needle), "Built-in skill documents " + needle);
        check(!skill.contains("Strictly read-only") && !skill.contains("Never send a message to"), "The old read-only restriction is gone");
        java.util.regex.Matcher description = java.util.regex.Pattern.compile("(?m)^description: (.*)$").matcher(skill);
        check(description.find() && description.group(1).contains("sessions/list") && description.group(1).contains("sessions/read")
                        && description.group(1).contains("sessions/send") && description.group(1).contains("sessions/create"),
                "The skill index (description) names the conversation desk calls");
        // Codex skips a skill whose description is longer than 1024 characters, which would hide every HaiPro call from the agent.
        check(description.group(1).length() <= 1024, "Skill description fits the 1024-character limit: " + description.group(1).length());
    }
}
