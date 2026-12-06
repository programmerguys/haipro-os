package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro ink boards (`inkboard/*`): the linter, durable storage, ordering, search, archive, delete and the RPC surface. */
public final class HaiproInkboardTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved; boolean fail;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) throws Exception { if (fail) throw new java.io.IOException("disk full"); saved = new JSONObject(state.toString()); }
    }

    /** A product walk-through: a phone, an app icon on its screen, a key, a server, a packet travelling between them. */
    static JSONObject sample(String title) {
        JSONArray beats = new JSONArray()
                .put(new JSONObject().put("id", "b1").put("label", "手机与服务器").put("say", "左边是你的手机，右边是服务器。")
                        .put("draw", new JSONArray()
                                .put(new JSONObject().put("id", "title").put("type", "text").put("text", title).put("size", 30).put("at", new JSONArray().put(48).put(24)))
                                .put(new JSONObject().put("id", "phone").put("type", "device").put("kind", "iphone").put("grid", true).put("label", "手机").put("at", new JSONArray().put(120).put(120)))
                                .put(new JSONObject().put("id", "app").put("type", "app_icon").put("glyph", "T").put("badge", "1").put("label", "Taku").put("on", "phone").put("pos", new JSONArray().put(0.3).put(0.2)))
                                .put(new JSONObject().put("id", "server").put("type", "device").put("kind", "server").put("units", 3).put("label", "服务器").put("at", new JSONArray().put(820).put(200)))))
                .put(new JSONObject().put("id", "b2").put("label", "拿到钥匙").put("say", "点一下应用，服务器发回一把只读钥匙。")
                        .put("draw", new JSONArray()
                                .put(new JSONObject().put("id", "tap").put("type", "tap_ring").put("on", "phone").put("pos", new JSONArray().put(0.3).put(0.2)))
                                .put(new JSONObject().put("id", "key").put("type", "token_key").put("style", "card").put("scope", "只读").put("back", "已作废").put("at", new JSONArray().put(820).put(420)))
                                .put(new JSONObject().put("id", "req").put("type", "packet").put("text", "请求").put("at", new JSONArray().put(360).put(260)))
                                .put(new JSONObject().put("id", "link").put("type", "arrow").put("from", "phone").put("to", "server").put("label", "HTTPS")))
                        .put("motions", new JSONArray()
                                .put(new JSONObject().put("id", "go").put("type", "move").put("target", "req").put("to", "server").put("durMs", 900).put("easing", "inOutCubic"))
                                .put(new JSONObject().put("type", "pulse").put("target", "key").put("with", "go"))))
                .put(new JSONObject().put("id", "b3").put("label", "作废").put("say", "退出登录时，这把钥匙被翻面作废。")
                        .put("draw", new JSONArray()
                                .put(new JSONObject().put("id", "mark").put("type", "circle_mark").put("target", "key").put("color", "accent"))
                                .put(new JSONObject().put("id", "why").put("type", "callout").put("text", "钥匙只在本机有效").put("target", "key").put("at", new JSONArray().put(420).put(480))))
                        .put("motions", new JSONArray().put(new JSONObject().put("type", "flip").put("target", "key")))
                        .put("gate", new JSONObject().put("id", "g1").put("prompt", "想再看哪一块？")
                                .put("choices", new JSONArray()
                                        .put(new JSONObject().put("id", "again").put("label", "再看钥匙").put("action", "focus").put("targets", new JSONArray().put("key")))
                                        .put(new JSONObject().put("id", "ask").put("label", "问 Taku").put("action", "ask").put("prompt", "钥匙过期后会怎样？"))
                                        .put(new JSONObject().put("id", "ok").put("label", "懂了")))));
        return new JSONObject().put("title", title).put("summary", "手机拿钥匙、用钥匙、作废钥匙的全过程").put("beats", beats);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-inkboard").toFile();
        try {
            lint();
            lifecycle();
            persistence(root);
            controlSurface();
        } finally {
            java.nio.file.Path start = root.toPath();
            try (var walk = Files.walk(start)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println("HaiproInkboardTest passed (" + checks + " checks)");
    }

    static JSONObject errorAt(JSONObject result, String path) {
        JSONArray errors = result.getJSONArray("errors");
        for (int i = 0; i < errors.length(); i++) if (errors.getJSONObject(i).getString("path").equals(path)) return errors.getJSONObject(i);
        return null;
    }

    static void lint() throws Exception {
        InkboardStore store = new InkboardStore(new Memory(), clock::get);
        JSONObject good = store.check(sample("钥匙怎么用"));
        check(good.getBoolean("valid") && good.getJSONArray("errors").length() == 0, "sample board is valid: " + good);
        check(good.getInt("beatCount") == 3 && good.getInt("elementCount") == 10, "check counts beats and props");

        JSONObject bad = sample("坏板");
        JSONArray draw = bad.getJSONArray("beats").getJSONObject(0).getJSONArray("draw");
        draw.put(new JSONObject().put("id", "x1").put("type", "hologram").put("at", new JSONArray().put(1).put(1)));
        draw.put(new JSONObject().put("id", "phone").put("type", "box").put("text", "dup").put("at", new JSONArray().put(1).put(1)));
        draw.put(new JSONObject().put("id", "x2").put("type", "box").put("colour", "ink").put("at", new JSONArray().put(1).put(1)));
        draw.put(new JSONObject().put("id", "x3").put("type", "box").put("color", "blue").put("at", new JSONArray().put(1).put(1)));
        draw.put(new JSONObject().put("id", "x4").put("type", "arrow").put("from", "phone").put("to", "later"));
        draw.put(new JSONObject().put("id", "x5").put("type", "box").put("text", "nowhere"));
        draw.put(new JSONObject().put("id", "x6").put("type", "app_icon").put("on", "title"));
        bad.getJSONArray("beats").getJSONObject(1).getJSONArray("motions").put(new JSONObject().put("type", "teleport").put("target", "ghost"));
        bad.getJSONArray("beats").getJSONObject(2).getJSONObject("gate").getJSONArray("choices")
                .put(new JSONObject().put("id", "f").put("label", "看看").put("action", "focus"));
        JSONObject result = store.check(bad);
        check(!result.getBoolean("valid"), "bad board is refused");
        check(errorAt(result, "beats[0].draw[4].type").getString("code").equals("INKBOARD_ELEMENT_TYPE_UNKNOWN"), "unknown type has its path");
        check(errorAt(result, "beats[0].draw[4].type").getString("id").equals("x1"), "error names the prop id");
        check(errorAt(result, "beats[0].draw[5].id").getString("code").equals("INKBOARD_ELEMENT_ID_DUPLICATE"), "duplicate id");
        check(errorAt(result, "beats[0].draw[6].colour").getString("code").equals("INKBOARD_FIELD_UNKNOWN"), "unknown field is refused, not dropped");
        check(errorAt(result, "beats[0].draw[7].color").getString("code").equals("INKBOARD_ELEMENT_INVALID"), "bad color");
        check(errorAt(result, "beats[0].draw[8].to").getString("code").equals("INKBOARD_REF_UNKNOWN"), "forward reference refused");
        check(errorAt(result, "beats[0].draw[9].at").getString("code").equals("INKBOARD_ELEMENT_INVALID"), "unplaced prop refused");
        check(errorAt(result, "beats[0].draw[10].on").getString("message").contains("device, window or table"), "on must be a container");
        check(errorAt(result, "beats[1].motions[2].type").getString("code").equals("INKBOARD_MOTION_INVALID"), "unknown motion");
        check(errorAt(result, "beats[1].motions[2].target").getString("code").equals("INKBOARD_REF_UNKNOWN"), "motion target must exist");
        check(errorAt(result, "beats[2].gate.choices[3].targets").getString("code").equals("INKBOARD_GATE_INVALID"), "focus choice needs targets");
        rejects("INKBOARD_ELEMENT_TYPE_UNKNOWN", () -> store.save(bad));
        check(store.count() == 0, "a refused save writes nothing");

        rejects("INKBOARD_TITLE_REQUIRED", () -> store.save(new JSONObject().put("beats", sample("t").getJSONArray("beats"))));
        rejects("INKBOARD_BEATS_INVALID", () -> store.save(new JSONObject().put("title", "空").put("beats", new JSONArray())));
        rejects("INKBOARD_FIELD_UNKNOWN", () -> store.save(new JSONObject(sample("t").toString()).put("theme", "dark")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.list(new JSONObject().put("status", "x")));
        rejects("INKBOARD_LIMIT_INVALID", () -> store.list(new JSONObject().put("limit", 0)));
        rejects("INKBOARD_FIELD_INVALID", () -> store.list(new JSONObject().put("includeArchived", "yes")));
        JSONObject forwardMotion = sample("t");
        forwardMotion.getJSONArray("beats").getJSONObject(0).put("motions", new JSONArray().put(new JSONObject().put("type", "fade").put("target", "key").put("to", 0.3)));
        check(errorAt(store.check(forwardMotion), "beats[0].motions[0].target") != null, "a motion cannot move a prop drawn later");
        JSONObject big = sample("t");
        JSONArray beats = big.getJSONArray("beats");
        for (int i = 3; i < 25; i++) beats.put(new JSONObject().put("id", "x" + i).put("say", "more"));
        rejects("INKBOARD_BEATS_INVALID", () -> store.save(big));
        JSONObject heavy = sample("t");
        for (int b = 0; b < 20; b++) {
            JSONArray many = new JSONArray();
            for (int i = 0; i < 11; i++) many.put(new JSONObject().put("id", "n" + b + "-" + i).put("type", "note").put("text", "字".repeat(160)).put("at", new JSONArray().put(i).put(b)));
            heavy.getJSONArray("beats").put(new JSONObject().put("id", "h" + b).put("draw", many));
        }
        JSONObject heavyResult = store.check(heavy);
        check(errorAt(heavyResult, "") != null && errorAt(heavyResult, "").getString("code").equals("INKBOARD_TOO_LARGE"), "a board over the request size is refused");
    }

    static void lifecycle() throws Exception {
        Memory memory = new Memory();
        InkboardStore store = new InkboardStore(memory, clock::get);
        JSONObject first = store.save(sample("钥匙怎么用"));
        check(first.getBoolean("created"), "created");
        JSONObject a = first.getJSONObject("board");
        String id = a.getString("id");
        check(id.matches(InkboardStore.BOARD_ID), "generated id is a valid board id");
        check(a.getString("schema").equals(InkboardStore.SCHEMA) && a.getJSONObject("canvas").getInt("width") == 1200, "defaults filled");
        clock.addAndGet(60_000);
        JSONObject second = store.save(new JSONObject(sample("复利为什么像滚雪球").toString()).put("id", "compound").put("summary", "利息也生利息"));
        check(second.getJSONObject("board").getString("id").equals("compound"), "caller-chosen id kept");

        JSONObject list = store.list(new JSONObject());
        check(list.getInt("total") == 2 && list.getJSONArray("boards").getJSONObject(0).getString("id").equals("compound"), "newest first");
        JSONObject row = list.getJSONArray("boards").getJSONObject(1);
        check(row.getInt("beatCount") == 3 && row.getInt("elementCount") == 10 && row.getInt("gateCount") == 1, "summary counts");
        check(row.getJSONArray("outline").getString(1).equals("拿到钥匙") && !row.has("beats"), "outline instead of beats");
        check(store.list(new JSONObject().put("query", "雪球")).getInt("total") == 1, "search the title");
        check(store.list(new JSONObject().put("query", "翻面 作废")).getInt("total") == 2, "search narration, every term");
        check(store.list(new JSONObject().put("query", "nothing-here")).getInt("total") == 0, "no match");
        check(store.list(new JSONObject().put("limit", 1)).getBoolean("truncated"), "truncated flag");

        JSONObject full = store.get(new JSONObject().put("id", id)).getJSONObject("board");
        check(full.getJSONArray("beats").length() == 3 && full.getJSONArray("beats").getJSONObject(1).getJSONArray("motions").length() == 2, "get returns full beats");
        check(full.getJSONArray("beats").getJSONObject(2).getJSONObject("gate").getJSONArray("choices").length() == 3, "gate kept");

        long version = full.getLong("updatedAt");
        clock.addAndGet(1000);
        JSONObject edit = new JSONObject(sample("钥匙怎么用（改）").toString()).put("id", id).put("expectedUpdatedAt", version);
        JSONObject edited = store.save(edit);
        check(!edited.getBoolean("created") && edited.getJSONObject("board").getLong("createdAt") == a.getLong("createdAt"), "replace keeps createdAt");
        rejects("INKBOARD_STALE", () -> store.save(new JSONObject(sample("x").toString()).put("id", id).put("expectedUpdatedAt", version)));
        check(store.list(new JSONObject()).getJSONArray("boards").getJSONObject(0).getString("id").equals(id), "edited board moves to the top");

        JSONObject archived = store.archive(new JSONObject().put("id", id), true);
        check(archived.getJSONObject("board").getBoolean("archived") && !archived.getBoolean("alreadyArchived"), "archived");
        check(store.archive(new JSONObject().put("id", id), true).getBoolean("alreadyArchived"), "archive is idempotent");
        check(store.list(new JSONObject()).getInt("total") == 1, "archived board leaves the list");
        check(store.list(new JSONObject().put("includeArchived", true)).getInt("total") == 2, "includeArchived shows it");
        check(!store.archive(new JSONObject().put("id", id), false).getJSONObject("board").getBoolean("archived"), "unarchived");

        rejects("INKBOARD_NOT_FOUND", () -> store.get(new JSONObject().put("id", "missing")));
        rejects("INKBOARD_ID_INVALID", () -> store.get(new JSONObject().put("id", "../etc")));
        rejects("INKBOARD_ID_INVALID", () -> store.delete(new JSONObject()));
        check(store.delete(new JSONObject().put("id", "compound")).getBoolean("deleted"), "deleted");
        rejects("INKBOARD_NOT_FOUND", () -> store.delete(new JSONObject().put("id", "compound")));
        check(store.count() == 1, "one left");

        memory.fail = true;
        rejects("INKBOARD_NOT_FOUND", () -> store.get(new JSONObject().put("id", "compound")));
        try { store.save(sample("disk")); throw new AssertionError("save must fail on a failed write"); }
        catch (java.io.IOException expected) { checks++; }
        check(store.count() == 1, "a failed write leaves the previous boards in force");
        memory.fail = false;

        InkboardStore full60 = new InkboardStore(new Memory(), clock::get);
        for (int i = 0; i < InkboardStore.MAX_BOARDS; i++) full60.save(new JSONObject(sample("b" + i).toString()).put("id", "b" + i));
        rejects("INKBOARD_CAPACITY", () -> full60.save(sample("one more")));
        check(full60.save(new JSONObject(sample("replace").toString()).put("id", "b0")).getJSONObject("board").getString("title").equals("replace"), "replacing still works at capacity");
    }

    static void persistence(File root) throws Exception {
        InkboardStore store = new InkboardStore(new HaiproStateFile(root, "inkboards", InkboardStore.VERSION), clock::get);
        store.save(new JSONObject(sample("持久化").toString()).put("id", "durable"));
        File file = new File(root, "inkboards.json");
        check(file.isFile(), "state file written");
        InkboardStore reopened = new InkboardStore(new HaiproStateFile(root, "inkboards", InkboardStore.VERSION), clock::get);
        check(reopened.get(new JSONObject().put("id", "durable")).getJSONObject("board").getString("title").equals("持久化"), "survives a restart");
        Files.writeString(file.toPath(), "{not json");
        InkboardStore recovered = new InkboardStore(new HaiproStateFile(root, "inkboards", InkboardStore.VERSION), clock::get);
        check(recovered.count() == 0, "a damaged file starts empty");
        File[] preserved = root.listFiles((dir, name) -> name.startsWith("inkboards.invalid-"));
        check(preserved != null && preserved.length == 1, "damaged file preserved beside the store");
    }

    static void controlSurface() throws Exception {
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(),
                (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject());
        for (String action : new String[]{"inkboard/list", "inkboard/get", "inkboard/check", "inkboard/save", "inkboard/archive", "inkboard/unarchive", "inkboard/delete"})
            check(HaiproControl.ACTIONS.contains(action), "registered " + action);
        rejects("INKBOARD_UNAVAILABLE", () -> control.control(new JSONObject().put("op", "haipro").put("action", "inkboard/list")));
        control.attachInkboards(new InkboardStore(new Memory(), clock::get));
        JSONObject saved = control.control(new JSONObject(sample("经 RPC").toString()).put("op", "haipro").put("action", "inkboard/save"));
        String id = saved.getJSONObject("board").getString("id");
        JSONObject listed = control.control(new JSONObject().put("op", "haipro").put("action", "inkboard/list"));
        check(listed.getJSONArray("boards").getJSONObject(0).getString("id").equals(id), "list through control");
        JSONObject checked = control.control(new JSONObject().put("op", "haipro").put("action", "inkboard/check").put("title", "x").put("beats", new JSONArray()));
        check(!checked.getBoolean("valid") && checked.getJSONArray("errors").getJSONObject(0).getString("path").equals("beats"), "check through control, op/action stripped");
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("op", "haipro").put("action", "inkboard/render")));
    }
}
