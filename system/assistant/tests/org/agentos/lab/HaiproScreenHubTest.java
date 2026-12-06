package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Unified Screen Hub: the eight `screen/*` calls over a fake `local:bg` driver and two Macs answering
 * signed synchronous `screen.*` calls the way haipro-node-bridge.py does: listing with online, offline and slow
 * machines, request validation, normalized and screen coordinates, per-node task allowlists, forged, mismatched
 * and malformed answers (image bytes, element text), the local user-takeover boundary and the skill index.
 */
public final class HaiproScreenHubTest {
    private static int checks;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** Test-only shared secrets (32+ characters); production secrets come from env or owner-only files. */
    static final String HEX_DIGITS = "0123456789abcdef";
    static final String MINI_SECRET = HEX_DIGITS + HEX_DIGITS, AIR_SECRET = new StringBuilder(MINI_SECRET).reverse().toString();
    static final Map<String, String> ENV = Map.of("HAIPRO_NODE_MAC_MINI_SECRET", MINI_SECRET, "HAIPRO_NODE_MACBOOK_AIR_SECRET", AIR_SECRET,
            "HAIPRO_NODE_LINUX_SECRET", MINI_SECRET);
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String THREAD = "aaaaaaaa-0000-4000-8000-0000000000a1", GENERATION = "bbbbbbbb-0000-4000-8000-0000000000b2",
            SCREEN_KEY = "task-0123456789abcdef0123";
    /** A tiny but real JPEG header (SOI + APP0) and PNG signature, base64. */
    static final String JPEG = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1, 0, 1});
    static final String PNG = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13});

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

    /** One Mac answering screen.* the way haipro-node-bridge.py does: a signed RESPONSE bound to the request. */
    static final class FakeMac {
        final String id;
        final byte[] secret;
        final List<JSONObject> requests = new ArrayList<>();
        boolean tamper, mismatch, offline, badImage;
        CountDownLatch hang;
        JSONObject snapshot;

        FakeMac(String id, String secret) { this.id = id; this.secret = secret.getBytes(StandardCharsets.UTF_8); }

        RemoteNodeBridge.Response handle(String method, String path, Map<String, String> headers, byte[] body) throws Exception {
            if (hang != null) hang.await();
            if (offline) throw new IOException("connection refused");
            RemoteNodeBridge.verify(secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, path, body, clock.get());
            JSONObject request = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONObject input = request.getJSONObject("input");
            synchronized (requests) { requests.add(new JSONObject().put("task", request.getString("task")).put("input", input)); }
            JSONObject result;
            switch (request.getString("task")) {
                case "screen.info" -> result = new JSONObject().put("platform", "macOS").put("width", 1512).put("height", 982).put("scale", 2)
                        .put("capabilities", new JSONArray().put("snapshot").put("screenshot").put("click").put("type").put("press").put("scroll").put("launch"));
                case "screen.screenshot" -> result = new JSONObject().put("mime", "image/jpeg").put("width", 960).put("height", 623)
                        .put("data", badImage ? PNG : JPEG).put("coordinateSpace", new JSONObject().put("width", 1512).put("height", 982)).put("capturedAt", clock.get() / 1000);
                case "screen.snapshot" -> result = snapshot;
                case "screen.click", "screen.scroll", "screen.press" -> result = new JSONObject().put("ok", true).put("screenX", 756).put("screenY", 491);
                case "screen.type" -> result = new JSONObject().put("ok", true).put("typed", input.getString("text").length());
                case "screen.launch" -> result = new JSONObject().put("ok", true).put("app", input.getString("app"));
                default -> { return new RemoteNodeBridge.Response(403, "{\"error\":\"TASK_NOT_ALLOWED\"}"); }
            }
            String requestId = mismatch ? "rt_000000000000000000000000" : request.getString("taskId");
            String payload = new JSONObject().put("node", id).put("requestId", requestId).put("task", request.getString("task")).put("result", result).toString();
            String timestamp = Long.toString(clock.get() / 1000);
            String signature = RemoteNodeBridge.signature(secret, timestamp, "RESPONSE", "/v1/tasks/dispatch", payload.getBytes(StandardCharsets.UTF_8));
            if (tamper) payload = payload.replace("756", "999");
            return new RemoteNodeBridge.Response(200, new JSONObject().put("accepted", true).put("taskId", request.getString("taskId"))
                    .put("result", new JSONObject().put("payload", payload).put("timestamp", timestamp).put("signature", signature)).toString());
        }

        JSONObject last() { synchronized (requests) { return requests.get(requests.size() - 1); } }
    }

    /** The background screen as the device driver reports it; records what the hub asked for. */
    static final class FakeLocal implements ScreenHubManager.LocalDriver {
        final List<JSONObject> runs = new ArrayList<>();
        boolean agentOwns = true, idle;
        public JSONObject info() throws Exception {
            JSONArray screens = new JSONArray();
            if (!idle) screens.put(new JSONObject().put("threadId", THREAD).put("screenKey", SCREEN_KEY).put("generation", GENERATION)
                    .put("controlOwner", agentOwns ? "agent" : "user").put("packageName", "com.example.maps"));
            return new JSONObject().put("online", !idle).put("status", idle ? "idle" : agentOwns ? "agent" : "user").put("width", 720).put("height", 1280)
                    .put("capabilities", new JSONArray().put("snapshot").put("screenshot").put("click").put("scroll").put("press")).put("screens", screens);
        }
        public JSONObject run(String operation, JSONObject request) throws Exception {
            runs.add(new JSONObject().put("operation", operation).put("request", request));
            if (idle) throw new IllegalStateException("SCREEN_LOCAL_IDLE");
            switch (operation) {
                case "type", "launch" -> throw new IllegalStateException("SCREEN_CAPABILITY_UNSUPPORTED");
                case "screenshot" -> { return new JSONObject().put("mime", "image/jpeg").put("width", 720).put("height", 1280).put("data", JPEG); }
                case "snapshot" -> { return new JSONObject().put("app", "com.example.maps").put("controlOwner", agentOwns ? "agent" : "user").put("width", 720).put("height", 1280).put("elements", new JSONArray()); }
                default -> {
                    if (agentOwns) throw new java.io.IOException("SCREEN_USER_CONTROL_REQUIRED");
                    return new JSONObject().put("ok", true);
                }
            }
        }
    }

    static JSONObject config() throws Exception {
        JSONArray all = new JSONArray();
        for (String task : new String[]{"screen.info", "screen.snapshot", "screen.screenshot", "screen.click", "screen.type", "screen.press", "screen.scroll", "screen.launch"}) all.put(task);
        return new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA)
                .put("trustedHosts", new JSONArray().put("mac-mini.example.net").put("air.example.net").put("linux.example.net"))
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("id", "linux-box").put("label", "Linux box").put("url", "http://linux.example.net:8787")
                                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_NODE_LINUX_SECRET"))
                        .put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("url", "http://mac-mini.example.net:8787")
                                .put("tasks", all).put("secretEnv", "HAIPRO_NODE_MAC_MINI_SECRET"))
                        // The phone lets the Air be looked at and clicked, nothing else, whatever the Air offers.
                        .put(new JSONObject().put("id", "macbook-air").put("label", "MacBook Air").put("url", "http://air.example.net:8787")
                                .put("tasks", new JSONArray().put("screen.info").put("screen.screenshot").put("screen.click")).put("secretEnv", "HAIPRO_NODE_MACBOOK_AIR_SECRET")));
    }

    static JSONObject call(HaiproControl control, String action, JSONObject spec) throws Exception {
        return control.control(new JSONObject(spec.toString()).put("action", action));
    }

    static JSONObject mini(String extra) throws Exception { return new JSONObject().put("target", "remote:mac-mini"); }

    public static void main(String[] args) throws Exception {
        FakeMac mini = new FakeMac("mac-mini", MINI_SECRET), air = new FakeMac("macbook-air", AIR_SECRET);
        Map<String, FakeMac> macs = new HashMap<>(Map.of("mac-mini.example.net", mini, "air.example.net", air));
        RemoteNodeBridge.Transport transport = (method, url, headers, body) -> {
            FakeMac mac = macs.get(url.getHost());
            if (mac == null) throw new IOException("connection refused");
            try { return mac.handle(method, url.getRawPath(), headers, body); }
            catch (IOException | RuntimeException passthrough) { throw passthrough; }
            catch (Exception other) { throw new IOException(other.getMessage()); }
        };
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(HaiproScreenHubTest::config, ENV::get, new Memory(), transport, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (source, fields) -> new JSONObject());
        rejects("SCREEN_UNAVAILABLE", () -> call(control, "screen/list", new JSONObject()));
        ScreenHubManager hub = new ScreenHubManager(remote, clock::get);
        control.attachScreens(hub);

        // The eight calls exist once, and the GUI reaches only its subset.
        for (String action : ScreenHubManager.ACTIONS) check(HaiproControl.ACTIONS.contains(action), "Broker action " + action);
        check(ScreenHubManager.ACTIONS.size() == 8, "Eight screen calls");
        for (String operation : ScreenHubManager.GUI_OPERATIONS) check(ScreenHubManager.ACTIONS.contains("screen/" + operation), "GUI operation " + operation);
        check(!ScreenHubManager.GUI_OPERATIONS.contains("launch") && !ScreenHubManager.GUI_OPERATIONS.contains("snapshot"), "GUI cannot launch or read the UI tree");

        // Without the device driver the Macs still list; local:bg answers unavailable.
        JSONObject noLocal = call(control, "screen/list", new JSONObject());
        check(noLocal.getJSONArray("screens").length() == 2 && noLocal.getJSONArray("screens").getJSONObject(0).getString("target").equals("remote:mac-mini"),
                "Without a local driver only machines with screen.info list: " + noLocal);
        rejects("SCREEN_LOCAL_UNAVAILABLE", () -> call(control, "screen/screenshot", new JSONObject().put("target", "local:bg")));

        FakeLocal local = new FakeLocal();
        hub.local = local;
        listing(control, mini, air);
        validation(control, mini);
        remoteCalls(control, mini, air);
        localCalls(control, local);
        offline(control, hub, mini, air);
        brokenConfig(items);
        harness();
        System.out.println("HaiproScreenHubTest passed " + checks + " checks");
    }

    static void listing(HaiproControl control, FakeMac mini, FakeMac air) throws Exception {
        JSONObject list = call(control, "screen/list", new JSONObject());
        JSONArray screens = list.getJSONArray("screens");
        check(list.getString("schema").equals("haipro.screens/1") && screens.length() == 3 && !list.has("errors"), "Local plus two machines: " + list);
        JSONObject phone = screens.getJSONObject(0), macMini = screens.getJSONObject(1), macAir = screens.getJSONObject(2);
        check(phone.getString("target").equals("local:bg") && phone.getString("kind").equals("local") && phone.getBoolean("online")
                && phone.getInt("width") == 720 && phone.getJSONArray("screens").length() == 1, "The phone's background screen comes first: " + phone);
        check(phone.getJSONArray("capabilities").toString().equals("[\"snapshot\",\"screenshot\",\"click\",\"press\",\"scroll\"]"), "Local capabilities as the driver reports");
        check(macMini.getString("target").equals("remote:mac-mini") && macMini.getBoolean("online") && macMini.getString("label").equals("Mac mini")
                && macMini.getInt("width") == 1512 && macMini.getInt("height") == 982 && macMini.getDouble("scale") == 2
                && macMini.getJSONObject("coordinateSpace").getInt("width") == 1512 && macMini.getString("platform").equals("macOS"), "Mac mini online with its size: " + macMini);
        check(macMini.getJSONArray("capabilities").length() == 7, "Mac mini offers every operation");
        check(macAir.getJSONArray("capabilities").toString().equals("[\"screenshot\",\"click\"]"),
                "A machine's capabilities are narrowed to the tasks the phone lists for it: " + macAir);
        for (FakeMac mac : List.of(mini, air)) check(mac.last().getString("task").equals("screen.info"), "screen/list asks screen.info");
    }

    static void validation(HaiproControl control, FakeMac mini) throws Exception {
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "screen/list", new JSONObject().put("target", "local:bg")));
        rejects("SCREEN_TARGET_REQUIRED", () -> call(control, "screen/screenshot", new JSONObject()));
        rejects("SCREEN_TARGET_INVALID", () -> call(control, "screen/screenshot", new JSONObject().put("target", "mac-mini")));
        rejects("SCREEN_TARGET_INVALID", () -> call(control, "screen/screenshot", new JSONObject().put("target", "remote:Mac Mini")));
        rejects("SCREEN_TARGET_INVALID", () -> call(control, "screen/screenshot", new JSONObject().put("target", 7)));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "screen/click", mini("").put("x", 0.5).put("y", 0.5).put("command", "rm")));
        rejects("UNSUPPORTED_PARAMETER", () -> call(control, "screen/click", mini("").put("x", 0.5).put("y", 0.5).put("threadId", THREAD)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", 1.5).put("y", 0.5)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", -0.1).put("y", 0.5)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", 0.5)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", "0.5").put("y", 0.5)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", 10.5).put("y", 3).put("space", "screen")));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/click", mini("").put("x", 10).put("y", 3).put("space", "pixels")));
        rejects("SCREEN_BUTTON_INVALID", () -> call(control, "screen/click", mini("").put("x", 0.5).put("y", 0.5).put("button", "middle")));
        rejects("SCREEN_FIELD_INVALID", () -> call(control, "screen/click", mini("").put("x", 0.5).put("y", 0.5).put("count", 3)));
        rejects("SCREEN_TEXT_INVALID", () -> call(control, "screen/type", mini("").put("text", "")));
        rejects("SCREEN_TEXT_INVALID", () -> call(control, "screen/type", mini("").put("text", "x".repeat(ScreenHubManager.MAX_TEXT + 1))));
        rejects("SCREEN_TEXT_INVALID", () -> call(control, "screen/type", mini("").put("text", "ok\u001b[2J")));
        rejects("SCREEN_KEY_INVALID", () -> call(control, "screen/press", mini("").put("key", "power")));
        rejects("SCREEN_KEY_INVALID", () -> call(control, "screen/press", mini("").put("key", "q")));
        rejects("SCREEN_KEY_INVALID", () -> call(control, "screen/press", mini("").put("key", "q").put("modifiers", new JSONArray().put("cmd").put("cmd"))));
        rejects("SCREEN_KEY_INVALID", () -> call(control, "screen/press", mini("").put("key", "q").put("modifiers", new JSONArray().put("hyper"))));
        rejects("SCREEN_SCROLL_INVALID", () -> call(control, "screen/scroll", mini("").put("dy", 0)));
        rejects("SCREEN_SCROLL_INVALID", () -> call(control, "screen/scroll", mini("").put("dy", 51)));
        rejects("SCREEN_POINT_INVALID", () -> call(control, "screen/scroll", mini("").put("dy", 2).put("space", "screen")));
        rejects("SCREEN_APP_INVALID", () -> call(control, "screen/launch", mini("").put("app", "-a /bin/sh")));
        rejects("SCREEN_APP_INVALID", () -> call(control, "screen/launch", mini("").put("app", "Safari; rm -rf ~")));
        rejects("SCREEN_APP_INVALID", () -> call(control, "screen/launch", mini("").put("app", "../../Applications/Evil")));
        rejects("SCREEN_FIELD_INVALID", () -> call(control, "screen/screenshot", mini("").put("maxWidth", 100)));
        rejects("SCREEN_FIELD_INVALID", () -> call(control, "screen/snapshot", mini("").put("maxElements", 401)));
        rejects("SCREEN_LEASE_INVALID", () -> call(control, "screen/screenshot", new JSONObject().put("target", "local:bg").put("threadId", "x").put("screenKey", SCREEN_KEY).put("generation", GENERATION)));
        check(mini.requests.stream().noneMatch(r -> !r.getString("task").equals("screen.info")), "A refused request never reaches the Mac");
    }

    static void remoteCalls(HaiproControl control, FakeMac mini, FakeMac air) throws Exception {
        JSONObject shot = call(control, "screen/screenshot", mini("").put("maxWidth", 960));
        check(shot.getString("mime").equals("image/jpeg") && shot.getString("data").equals(JPEG) && shot.getInt("width") == 960
                && shot.getJSONObject("coordinateSpace").getInt("width") == 1512 && shot.getBoolean("untrusted") && shot.getString("nodeId").equals("mac-mini")
                && shot.getLong("capturedAt") == clock.get() / 1000 * 1000 && shot.getInt("bytes") == 18, "Remote screenshot re-validated: " + shot);
        check(mini.last().getString("task").equals("screen.screenshot") && mini.last().getJSONObject("input").getInt("maxWidth") == 960, "maxWidth forwarded");
        mini.badImage = true;
        rejects("SCREEN_IMAGE_INVALID", () -> call(control, "screen/screenshot", mini("")));
        mini.badImage = false;

        JSONObject click = call(control, "screen/click", mini("").put("x", 0.123456).put("y", 0.5));
        check(click.getBoolean("ok") && click.getInt("screenX") == 756, "Click answered: " + click);
        JSONObject sent = mini.last().getJSONObject("input");
        check(mini.last().getString("task").equals("screen.click") && sent.getDouble("x") == 0.1235 && sent.getDouble("y") == 0.5 && !sent.has("space") && !sent.has("button"),
                "Normalized coordinates are rounded to four decimals and sent alone: " + sent);
        call(control, "screen/click", mini("").put("x", 1511).put("y", 0).put("space", "screen").put("button", "right").put("count", 2));
        sent = mini.last().getJSONObject("input");
        check(sent.getInt("x") == 1511 && sent.getString("space").equals("screen") && sent.getString("button").equals("right") && sent.getInt("count") == 2, "Screen space click: " + sent);
        check(call(control, "screen/type", mini("").put("text", "你好 world\n")).getInt("typed") == 9, "Typing reports the characters typed");
        call(control, "screen/press", mini("").put("key", "ENTER"));
        check(mini.last().getJSONObject("input").getString("key").equals("enter"), "Keys are lower-cased");
        call(control, "screen/press", mini("").put("key", "c").put("modifiers", new JSONArray().put("cmd")));
        check(mini.last().getJSONObject("input").getJSONArray("modifiers").getString(0).equals("cmd"), "A shortcut carries its modifiers");
        call(control, "screen/scroll", mini("").put("dy", -3).put("x", 0.5).put("y", 0.25));
        sent = mini.last().getJSONObject("input");
        check(sent.getInt("dy") == -3 && sent.getInt("dx") == 0 && sent.getDouble("y") == 0.25, "Scroll with a position: " + sent);
        check(call(control, "screen/launch", mini("").put("app", "com.apple.Safari")).getString("app").equals("com.apple.Safari"), "Launch by bundle ID");
        call(control, "screen/launch", mini("").put("app", "Visual Studio Code"));

        // Untrusted UI tree: control characters dropped, text clipped, elements capped.
        JSONArray elements = new JSONArray();
        for (int i = 0; i < 450; i++) elements.put(new JSONObject().put("role", "AXButton").put("title", i == 0 ? "Send\u0007\u001b now" + "y".repeat(400) : "b" + i)
                .put("x", 0.1).put("y", 0.2).put("w", 0.05).put("h", 0.02).put("depth", 99));
        elements.put(0, new JSONObject().put("role", "AXWindow").put("title", "Doc").put("x", "left"));
        mini.snapshot = new JSONObject().put("app", "Notes").put("window", "Shopping list").put("width", 1512).put("height", 982).put("elements", elements);
        JSONObject tree = call(control, "screen/snapshot", mini(""));
        JSONArray kept = tree.getJSONArray("elements");
        check(kept.length() == ScreenHubManager.MAX_ELEMENTS && tree.getBoolean("truncated") && tree.getString("app").equals("Notes")
                && tree.getJSONObject("coordinateSpace").getInt("height") == 982 && tree.getBoolean("untrusted"), "Snapshot capped and marked untrusted");
        check(!kept.getJSONObject(0).has("x") && kept.getJSONObject(0).getString("title").equals("Doc"), "An element with a bad box keeps its text without a box");
        String title = kept.getJSONObject(1).getString("title");
        check(title.length() <= 200 && !title.contains("\u0007") && !title.contains("\u001b") && kept.getJSONObject(1).getInt("depth") == 32, "Element text cleaned: " + title);
        check(call(control, "screen/snapshot", mini("").put("maxElements", 5)) != null && mini.last().getJSONObject("input").getInt("maxElements") == 5, "maxElements forwarded");

        // Per-node allowlist on the phone: the Air may be looked at and clicked, not typed into.
        rejects("SCREEN_NODE_NOT_ENABLED", () -> call(control, "screen/type", new JSONObject().put("target", "remote:macbook-air").put("text", "hi")));
        rejects("SCREEN_NODE_NOT_ENABLED", () -> call(control, "screen/screenshot", new JSONObject().put("target", "remote:linux-box")));
        rejects("REMOTE_NODE_NOT_FOUND", () -> call(control, "screen/screenshot", new JSONObject().put("target", "remote:nowhere")));
        check(air.requests.stream().noneMatch(r -> r.getString("task").equals("screen.type")), "A task the phone does not list is never sent");

        // Forged or replayed answers never reach the caller.
        mini.tamper = true;
        rejects("REMOTE_SIGNATURE_INVALID", () -> call(control, "screen/click", mini("").put("x", 0.5).put("y", 0.5)));
        mini.tamper = false;
        mini.mismatch = true;
        rejects("REMOTE_CALL_MISMATCH", () -> call(control, "screen/screenshot", mini("")));
        mini.mismatch = false;
    }

    static void localCalls(HaiproControl control, FakeLocal local) throws Exception {
        JSONObject shot = call(control, "screen/screenshot", new JSONObject().put("target", "local:bg"));
        check(shot.getString("target").equals("local:bg") && shot.getInt("height") == 1280 && !shot.has("untrusted") && !shot.has("nodeId"), "Local screenshot: " + shot);
        // Looking is allowed while the agent works; touching is not.
        rejects("SCREEN_USER_CONTROL_REQUIRED", () -> call(control, "screen/click", new JSONObject().put("target", "local:bg").put("x", 0.5).put("y", 0.5)));
        local.agentOwns = false;
        check(call(control, "screen/click", new JSONObject().put("target", "local:bg").put("x", 0.5).put("y", 0.5)
                .put("threadId", THREAD).put("screenKey", SCREEN_KEY).put("generation", GENERATION)).getBoolean("ok"), "Click once the user took over");
        JSONObject run = local.runs.get(local.runs.size() - 1);
        check(run.getString("operation").equals("click") && run.getJSONObject("request").getJSONObject("lease").getString("screenKey").equals(SCREEN_KEY)
                && run.getJSONObject("request").getDouble("x") == 0.5, "The local driver receives the exact lease and the point: " + run);
        call(control, "screen/scroll", new JSONObject().put("target", "local:bg").put("dy", 4));
        check(!local.runs.get(local.runs.size() - 1).getJSONObject("request").has("lease"), "Without a lease the driver picks the screen");
        rejects("SCREEN_CAPABILITY_UNSUPPORTED", () -> call(control, "screen/type", new JSONObject().put("target", "local:bg").put("text", "hi")));
        rejects("SCREEN_CAPABILITY_UNSUPPORTED", () -> call(control, "screen/launch", new JSONObject().put("target", "local:bg").put("app", "Maps")));
        local.idle = true;
        JSONObject idle = call(control, "screen/list", new JSONObject()).getJSONArray("screens").getJSONObject(0);
        check(!idle.getBoolean("online") && idle.getString("status").equals("idle"), "No background work: local:bg listed idle: " + idle);
        rejects("SCREEN_LOCAL_IDLE", () -> call(control, "screen/screenshot", new JSONObject().put("target", "local:bg")));
        local.idle = false;
    }

    static void offline(HaiproControl control, ScreenHubManager hub, FakeMac mini, FakeMac air) throws Exception {
        air.offline = true;
        JSONObject list = call(control, "screen/list", new JSONObject());
        JSONObject macAir = list.getJSONArray("screens").getJSONObject(2);
        check(!macAir.getBoolean("online") && macAir.getString("status").equals("offline") && macAir.getString("error").equals("REMOTE_NODE_UNREACHABLE")
                && macAir.getInt("width") == 1512 && macAir.has("lastSeenAt") && macAir.getJSONArray("capabilities").length() == 0,
                "An unreachable Mac is listed offline with its last known size: " + macAir);
        check(list.getJSONArray("screens").getJSONObject(0).getBoolean("online") && list.getJSONArray("screens").getJSONObject(1).getBoolean("online")
                && list.getJSONArray("errors").getJSONObject(0).getString("target").equals("remote:macbook-air"), "The others still list");
        rejects("REMOTE_NODE_UNREACHABLE", () -> call(control, "screen/screenshot", new JSONObject().put("target", "remote:macbook-air")));
        air.offline = false;

        // A machine that never answers does not hold the list past its deadline.
        hub.listTimeoutMs = 300;
        mini.hang = new CountDownLatch(1);
        long started = System.nanoTime();
        JSONObject slow = call(control, "screen/list", new JSONObject());
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        mini.hang.countDown();
        mini.hang = null;
        JSONObject macMini = slow.getJSONArray("screens").getJSONObject(1);
        check(tookMs < 3000 && !macMini.getBoolean("online") && macMini.getString("error").equals("REMOTE_NODE_TIMEOUT")
                && slow.getJSONArray("screens").getJSONObject(2).getBoolean("online"), "A hanging Mac times out alone (" + tookMs + " ms): " + slow);
        hub.listTimeoutMs = ScreenHubManager.LIST_TIMEOUT_MS;
    }

    static void brokenConfig(WorkItemStore items) throws Exception {
        RemoteNodeBridge broken = new RemoteNodeBridge(() -> { throw new SecurityException("REMOTE_CONFIG_PERMISSIONS"); }, ENV::get, new Memory(),
                (method, url, headers, body) -> { throw new IOException("unreachable"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), broken, (source, fields) -> new JSONObject());
        ScreenHubManager hub = new ScreenHubManager(broken, clock::get);
        hub.local = new FakeLocal();
        control.attachScreens(hub);
        JSONObject list = call(control, "screen/list", new JSONObject());
        check(list.getJSONArray("screens").length() == 1 && list.getJSONArray("screens").getJSONObject(0).getString("target").equals("local:bg")
                && list.getJSONArray("errors").getJSONObject(0).getString("code").equals("REMOTE_CONFIG_PERMISSIONS"),
                "A broken node config leaves the phone's own screen listed, with the error named: " + list);
    }

    static void harness() throws Exception {
        String skill = Files.readString(java.nio.file.Path.of("system/assistant/assets/skills/haipro-personal-workflow/SKILL.md"));
        for (String needle : new String[]{"screen/list", "screen/screenshot", "screen/click", "screen/type", "screen/press", "screen/scroll",
                "screen/launch", "screen/snapshot", "local:bg", "remote:", "SCREEN_USER_CONTROL_REQUIRED", "untrusted"})
            check(skill.contains(needle), "Built-in skill documents " + needle);
        java.util.regex.Matcher description = java.util.regex.Pattern.compile("(?m)^description: (.*)$").matcher(skill);
        check(description.find() && description.group(1).contains("screen/*") && description.group(1).contains("sessions/list"),
                "The skill index (description) names screen/* and keeps sessions/list");
        check(description.group(1).length() <= 1024, "Skill description fits the 1024-character limit: " + description.group(1).length());
    }
}
