package org.agentos.lab;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.haipro.inkboard.core.Board;
import org.haipro.inkboard.core.Layout;
import org.haipro.inkboard.core.Timeline;
import org.haipro.suite.core.Envelope;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro InkBoard against the real broker: boards go in through {@code inkboard/save} the way the Agent writes
 * them, come back through the open-access mapping the app uses ({@code inkboard/list}, {@code inkboard/get},
 * archive, delete), and are read by the app's own parser, layout and clock. A field the broker renames or drops,
 * a prop type the app cannot place, or a failure that comes back as an empty list fails here, not on a phone.
 */
public final class HaiproInkboardContractTest {
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static int checks;
    static HaiproControl control;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static Envelope call(String method, JSONObject args) {
        String raw;
        try {
            JSONObject input = new JSONObject(args.toString());
            if (input.has("op") || input.has("action")) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
            JSONObject result = control.control(input.put("op", "haipro").put("action", method));
            raw = new JSONObject().put("ok", true).put("result", result).toString();
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (failure instanceof org.json.JSONException) code = "INVALID_ARGUMENT";
            if (code == null || !code.matches("[A-Z][A-Z_]{2,80}")) code = "SOURCE_UNAVAILABLE";
            raw = new JSONObject().put("ok", false).put("code", code).put("message", code).toString();
        }
        return Envelope.parse(raw);
    }

    static JSONObject ok(String method, JSONObject args) {
        Envelope reply = call(method, args);
        check(reply.ok, method + " failed: " + reply.code);
        return reply.result;
    }

    static JSONArray at(double x, double y) { return new JSONArray().put(x).put(y); }

    static JSONObject el(String id, String type) { return new JSONObject().put("id", id).put("type", type); }

    /** Every prop type the broker accepts, on one board. */
    static JSONObject everyProp() {
        JSONArray b1 = new JSONArray()
                .put(el("title", "text").put("text", "OAuth 一把钥匙的一生").put("size", 30).put("at", at(48, 20)))
                .put(el("phone", "device").put("kind", "iphone").put("grid", true).put("label", "手机").put("at", at(80, 110)))
                .put(el("app", "app_icon").put("glyph", "T").put("badge", "1").put("label", "Taku").put("on", "phone").put("pos", at(0.25, 0.15)))
                .put(el("mac", "device").put("kind", "mac").put("dock", 4).put("label", "Mac").put("at", at(420, 120)))
                .put(el("watch", "device").put("kind", "watch").put("at", at(420, 470)))
                .put(el("server", "device").put("kind", "server").put("units", 3).put("lit", "all").put("label", "服务器").put("at", at(960, 140)))
                .put(el("win", "window").put("title", "登录").put("lines", new JSONArray().put("用 Taku 账号继续").put("权限：只读")).put("button", "允许").put("on", "mac").put("pos", at(0.5, 0.5)));
        JSONArray b2 = new JSONArray()
                .put(el("tap", "tap_ring").put("label", "点按").put("on", "win").put("area", "button"))
                .put(el("key", "token_key").put("style", "card").put("scope", "只读").put("back", "已作废").put("at", at(980, 420)))
                .put(el("key2", "token_key").put("style", "key").put("scope", "备用").put("faceUp", false).put("at", at(1180, 420)))
                .put(el("req", "packet").put("text", "授权请求").put("at", at(300, 600)))
                .put(el("mail", "packet").put("style", "envelope").put("label", "回执").put("at", at(700, 600)))
                .put(el("link", "arrow").put("from", "mac").put("to", "server").put("label", "HTTPS").put("dashed", true))
                .put(el("back", "arrow").put("from", "server").put("to", at(300, 560)).put("bend", 0.3));
        JSONArray b3 = new JSONArray()
                .put(el("you", "person").put("pose", "point").put("label", "你").put("at", at(60, 640)))
                .put(el("desk", "table").put("shape", "rect").put("label", "柜台").put("w", 300).put("h", 140).put("at", at(1300, 120)))
                .put(el("stamp", "badge").put("text", "已授权").put("color", "accent").put("on", "desk").put("pos", at(0.5, 0.5)))
                .put(el("idea", "box").put("text", "钥匙 = 权限 + 期限").put("shape", "ellipse").put("at", at(1300, 330)))
                .put(el("memo", "note").put("text", "退出登录即作废").put("at", at(1300, 470)))
                .put(el("why", "callout").put("text", "只在本机有效").put("target", "key").put("at", at(760, 360)))
                .put(el("ring", "circle_mark").put("target", new JSONArray().put("key").put("key2")).put("pad", 12));
        JSONArray beats = new JSONArray()
                .put(new JSONObject().put("id", "b1").put("label", "三台设备").put("say", "手机、Mac、手表和服务器。").put("draw", b1))
                .put(new JSONObject().put("id", "b2").put("label", "拿到钥匙").put("say", "在 Mac 上点允许，请求飞到服务器，钥匙发回来。").put("draw", b2)
                        .put("motions", new JSONArray()
                                .put(new JSONObject().put("id", "fly").put("type", "move").put("target", "req").put("to", "server").put("durMs", 900))
                                .put(new JSONObject().put("type", "pulse").put("target", "key").put("with", "fly").put("amp", 0.2))
                                .put(new JSONObject().put("type", "move").put("target", "mail").put("dx", 200).put("dy", -40))))
                .put(new JSONObject().put("id", "b3").put("label", "作废").put("say", "退出登录，钥匙翻面作废，备用钥匙变淡。").put("draw", b3)
                        .put("motions", new JSONArray()
                                .put(new JSONObject().put("id", "flip").put("type", "flip").put("target", "key"))
                                .put(new JSONObject().put("type", "fade").put("target", "key2").put("to", 0.3).put("with", "flip"))
                                .put(new JSONObject().put("type", "rotate").put("target", "stamp").put("deg", -12))
                                .put(new JSONObject().put("type", "scale").put("target", "idea").put("to", 1.2).put("easing", "outBack")))
                        .put("gate", new JSONObject().put("prompt", "接下来？").put("choices", new JSONArray()
                                .put(new JSONObject().put("id", "see").put("label", "再看钥匙").put("targets", new JSONArray().put("key")))
                                .put(new JSONObject().put("id", "ask").put("label", "问 Taku").put("action", "ask").put("prompt", "过期后怎样？"))
                                .put(new JSONObject().put("id", "ok").put("label", "懂了")))));
        return new JSONObject().put("title", "OAuth 一把钥匙的一生").put("summary", "拿钥匙、用钥匙、作废钥匙").put("beats", beats);
    }

    public static void main(String[] args) throws Exception {
        WorkItemStore items = new WorkItemStore(new HaiproSuiteContractTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new HaiproSuiteContractTest.Memory(),
                (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject());
        check(call("inkboard/list", new JSONObject()).code.equals("INKBOARD_UNAVAILABLE"), "a broker without the store answers a clear code, never an empty list");
        control.attachInkboards(new InkboardStore(new HaiproSuiteContractTest.Memory(), clock::get));
        catalog();
        player();
        System.out.println("HaiproInkboardContractTest: " + checks + " checks passed");
    }

    static void catalog() throws Exception {
        check(Board.Summary.list(ok("inkboard/list", new JSONObject().put("limit", 200))).isEmpty(), "empty catalog");
        JSONObject check = ok("inkboard/check", everyProp());
        check(check.getBoolean("valid"), "every prop type is accepted: " + check.optJSONArray("errors"));
        ok("inkboard/save", new JSONObject(everyProp().toString()).put("id", "oauth"));
        clock.addAndGet(60_000);
        ok("inkboard/save", new JSONObject(everyProp().toString()).put("id", "second").put("title", "第二块").put("summary", "更新的那块"));
        List<Board.Summary> rows = Board.Summary.list(ok("inkboard/list", new JSONObject().put("limit", 200)));
        check(rows.size() == 2 && rows.get(0).id.equals("second"), "newest first, as the catalog shows");
        Board.Summary row = rows.get(1);
        check(row.title.equals("OAuth 一把钥匙的一生") && row.summary.equals("拿钥匙、用钥匙、作废钥匙"), "title and summary");
        check(row.beatCount == 3 && row.gateCount == 1 && row.elementCount == 21, "counts the card shows: " + row.elementCount);
        check(row.updatedAt > 0 && row.createdAt > 0 && row.outline.equals(List.of("三台设备", "拿到钥匙", "作废")), "time and outline");
        check(Board.Summary.list(ok("inkboard/list", new JSONObject().put("query", "第二").put("limit", 200))).size() == 1, "search as typed");
        ok("inkboard/archive", new JSONObject().put("id", "second"));
        check(Board.Summary.list(ok("inkboard/list", new JSONObject().put("limit", 200))).size() == 1, "archived leaves the catalog");
        List<Board.Summary> withArchived = Board.Summary.list(ok("inkboard/list", new JSONObject().put("limit", 200).put("includeArchived", true)));
        check(withArchived.size() == 2 && withArchived.stream().anyMatch(s -> s.archived), "archived view");
        ok("inkboard/unarchive", new JSONObject().put("id", "second"));
        ok("inkboard/delete", new JSONObject().put("id", "second"));
        check(call("inkboard/get", new JSONObject().put("id", "second")).code.equals("INKBOARD_NOT_FOUND"), "deleted board: clear code for the player");
        Envelope wrapped = call("inkboard/list", new JSONObject().put("params", new JSONObject()));
        check(!wrapped.ok && wrapped.code.equals("UNSUPPORTED_PARAMETER"), "arguments are flat");
        JSONObject broken = everyProp();
        broken.getJSONArray("beats").getJSONObject(0).getJSONArray("draw").getJSONObject(1).put("kind", "fridge");
        Envelope refused = call("inkboard/save", broken);
        check(!refused.ok && refused.code.equals("INKBOARD_ELEMENT_INVALID"), "a refused board is a visible code");
    }

    static void player() throws Exception {
        Board board = Board.parse(ok("inkboard/get", new JSONObject().put("id", "oauth")).getJSONObject("board"));
        check(board.beats.size() == 3 && board.elements.size() == 21, "parsed every beat and prop");
        check(board.beats.get(2).gate != null && board.beats.get(2).gate.choices.get(0).action.equals("focus"), "a choice with targets focuses by default");
        check(board.beats.get(2).gate.choices.get(1).action.equals("ask") && board.beats.get(2).gate.choices.get(2).action.equals("continue"), "ask and continue");
        Layout layout = new Layout(board);
        for (Board.Element el : board.elements.values()) {
            Layout.Box box = layout.boxes.get(el.id);
            check(box != null && box.w > 0 && box.h > 0, "placed with a size: " + el.id + " " + (box == null ? "" : box.w + "x" + box.h));
        }
        Layout.Box phone = layout.boxes.get("phone"), app = layout.boxes.get("app");
        double[] screen = phone.areas.get("screen");
        double ax = app.x + app.px, ay = app.y + app.py;
        check(Math.abs(ax - (phone.x + screen[0] + screen[2] * 0.25)) < 0.01 && Math.abs(ay - (phone.y + screen[1] + screen[3] * 0.15)) < 0.01, "on/pos lands on the phone's screen");
        Layout.Box win = layout.boxes.get("win"), tap = layout.boxes.get("tap");
        double[] button = win.areas.get("button");
        check(button != null && Math.abs(tap.x + tap.px - (win.x + button[0] + button[2] / 2)) < 0.01, "a tap ring centres on the window's button");
        check(Math.abs(layout.boxes.get("phone").h - (180 * 2.05 + Layout.LABEL_GAP + Layout.lineHeight(14))) < 0.01, "iPhone frame from Renma's ratio plus its label");

        Timeline clock = new Timeline(board, layout);
        Map<String, Timeline.State> start = clock.frame(0, 0);
        check(start.get("title").p == 0 && !start.containsKey("key"), "nothing drawn yet; later beats absent");
        Map<String, Timeline.State> b1 = clock.frame(0, clock.beatEnd(0));
        check(b1.values().stream().allMatch(s -> s.p == 1), "a settled beat shows every prop finished");
        Map<String, Timeline.State> mid = clock.frame(1, clock.drawEnd(1) / 2);
        check(mid.get("phone").p == 1 && mid.get("tap").p > 0 && mid.get("back").p == 0, "earlier beats finished, this beat's pen in progress");

        Map<String, Timeline.State> b2 = clock.frame(1, clock.beatEnd(1));
        Layout.Box req = layout.boxes.get("req"), server = layout.boxes.get("server");
        double rx = req.x + req.px + b2.get("req").tx, ry = req.y + req.py + b2.get("req").ty;
        check(Math.abs(rx - (server.x + server.px)) < 0.01 && Math.abs(ry - (server.y + server.py)) < 0.01, "move to: the packet lands on the server");
        check(Math.abs(b2.get("mail").tx - 200) < 0.01 && Math.abs(b2.get("mail").ty + 40) < 0.01, "move by dx/dy");
        check(b2.get("key").scaleX == 1, "a pulse comes back to rest");
        check(b2.get("key2").back, "faceUp:false starts on the back");

        Map<String, Timeline.State> b3 = clock.frame(2, clock.beatEnd(2));
        check(b3.get("key").back && Math.abs(Math.abs(b3.get("key").scaleX) - 1) < 1e-6, "a flip ends on the revoked face, full width");
        Map<String, Timeline.State> halfway = clock.frame(2, clock.drawEnd(2) + Timeline.ITEM_GAP_MS + 600 * Timeline.MOTION_PACE / 2);
        check(Math.abs(halfway.get("key").scaleX) < 0.05, "mid-flip the key is edge-on: " + halfway.get("key").scaleX);
        check(Math.abs(b3.get("key2").opacity - 0.3) < 1e-9, "fade to");
        check(Math.abs(b3.get("stamp").rotate + 12) < 1e-9 && Math.abs(b3.get("idea").scaleX - 1.2) < 1e-9, "rotate and scale");
        check(clock.frame(1, clock.beatEnd(1)).get("mail").opacity == 1 && clock.frame(2, 0).get("req").tx == b2.get("req").tx,
                "earlier motions stay applied on later beats");
        for (int i = 0; i < board.beats.size(); i++) {
            double[] f = clock.focus(i);
            check(f[2] >= 640 && f[3] >= 360, "focus is at least 640 × 360");
            check(clock.holdMs(i) >= clock.beatEnd(i) && clock.speechMs(i) >= Timeline.MIN_SPEECH_MS, "continuous play waits for the narration");
        }
        double[] ring = new double[]{layout.boxes.get("ring").x, layout.boxes.get("ring").y};
        double[] keys = layout.union(List.of("key", "key2"), null);
        check(Math.abs(ring[0] - (keys[0] - 12)) < 0.01 && Math.abs(ring[1] - (keys[1] - 12)) < 0.01, "circle mark hugs its targets with its pad");
    }
}
