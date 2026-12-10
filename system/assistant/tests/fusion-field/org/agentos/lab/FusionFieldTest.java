// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** FM-3 host test, see test-fusion-field-host.sh. */
public final class FusionFieldTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void refuses(String code, String reason, Body body) {
        try {
            body.run();
        } catch (FusionFieldTarget.Refusal r) {
            check(code.equals(r.getMessage()) && (reason == null || reason.equals(r.reason)),
                    "refused " + code + (reason == null ? "" : "/" + reason) + " (got " + r.getMessage() + "/" + r.reason + ")");
            return;
        } catch (Throwable t) {
            check(code.equals(t.getMessage()), "refused " + code + " (got " + t + ")");
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static File tempDir() throws Exception {
        File dir = Files.createTempDirectory("fusion-field").toFile();
        dir.deleteOnExit();
        return dir;
    }

    // ---- fixtures --------------------------------------------------------------------------------------------------

    static final FusionFieldTarget.Box SCREEN = new FusionFieldTarget.Box(0, 0, 1080, 2400);
    static final String LARK = "com.ss.android.lark";

    static FusionFieldTarget.Window app(int id, int layer, String pkg) {
        return new FusionFieldTarget.Window(id, 0, layer, true, false, pkg, "Ricky", SCREEN);
    }

    static FusionFieldTarget.Node editor(int key, boolean focused, String text) {
        return new FusionFieldTarget.Node(key, LARK, new FusionFieldTarget.Box(30, 2200, 870, 2310), true, true, true,
                focused, false, true, true, true, false, false, text, text.length(), text.length(), -1);
    }

    static FusionFieldTarget.Node header(int key, String text, boolean scrolling) {
        return new FusionFieldTarget.Node(key, LARK, new FusionFieldTarget.Box(300, 180, 780, 260), true, true, false,
                false, false, false, false, false, scrolling, false, text, -1, -1, -1);
    }

    static FusionFieldTarget.Node with(FusionFieldTarget.Node n, boolean password, boolean enabled, boolean paste, boolean setText) {
        return new FusionFieldTarget.Node(n.key(), n.packageName(), n.bounds(), n.visible(), enabled, n.editable(), n.focused(),
                password, paste, setText, n.setSelection(), n.inScrollable(), n.showingHint(), n.text(), n.selectionStart(),
                n.selectionEnd(), n.maxTextLength());
    }

    static final FusionFieldTarget.Expected EXPECTED = new FusionFieldTarget.Expected(LARK, "Ricky");

    // ---- target ----------------------------------------------------------------------------------------------------

    static void text() throws Exception {
        System.out.println("== draft text");
        refuses(FusionFieldTarget.TEXT_INVALID, "length", () -> FusionFieldTarget.validateText(""));
        refuses(FusionFieldTarget.TEXT_INVALID, "length", () -> FusionFieldTarget.validateText(" \n "));
        refuses(FusionFieldTarget.TEXT_INVALID, "length", () -> FusionFieldTarget.validateText("a".repeat(4001)));
        refuses(FusionFieldTarget.TEXT_INVALID, "control", () -> FusionFieldTarget.validateText("hi\u0007"));
        refuses(FusionFieldTarget.TEXT_INVALID, "surrogate", () -> FusionFieldTarget.validateText("x\uD83D"));
        refuses(FusionFieldTarget.TEXT_INVALID, "surrogate", () -> FusionFieldTarget.validateText("\uDE00x"));
        FusionFieldTarget.validateText("a".repeat(4000));
        FusionFieldTarget.validateText("周五前给，\n今晚先发初稿\t😀");
        check(true, "4000 units, newline, tab and an emoji pass");
        refuses(FusionFieldTarget.TARGET_CHANGED, "package-invalid", () -> FusionFieldTarget.validatePackage("not a package"));
        refuses(FusionFieldTarget.SENSITIVE, "sensitive", () -> FusionFieldTarget.validatePackage("com.eg.android.AlipayGphone"));
    }

    static void windows() throws Exception {
        System.out.println("== window");
        List<String> own = FusionFieldHelper.OWN;
        refuses(FusionFieldTarget.NO_WINDOW, "none", () -> FusionFieldTarget.selectWindow(List.of(), own));
        refuses(FusionFieldTarget.NO_WINDOW, "none", () -> FusionFieldTarget.selectWindow(List.of(
                app(1, 5, "org.agentos.agent"),
                new FusionFieldTarget.Window(2, 0, 9, false, true, "com.google.android.inputmethod", "", SCREEN),
                new FusionFieldTarget.Window(3, 2, 7, true, false, LARK, "", SCREEN)), own));
        refuses(FusionFieldTarget.WINDOW_AMBIGUOUS, "same-layer", () -> FusionFieldTarget.selectWindow(List.of(app(1, 4, LARK), app(2, 4, "com.tencent.mm")), own));
        refuses(FusionFieldTarget.NO_WINDOW, "bounds", () -> FusionFieldTarget.selectWindow(List.of(
                new FusionFieldTarget.Window(1, 0, 4, true, false, LARK, "", new FusionFieldTarget.Box(0, 0, 0, 0))), own));
        FusionFieldTarget.Window w = FusionFieldTarget.selectWindow(List.of(app(1, 2, "com.tencent.mm"), app(2, 6, LARK),
                app(3, 9, "org.agentos.agent")), own);
        check(w.id() == 2, "topmost foreign application window wins; our own card window above it is skipped");
        check(FusionFieldTarget.imeTop(List.of(app(1, 2, LARK))) == -1, "no keyboard: imeTop -1");
        check(FusionFieldTarget.imeTop(List.of(new FusionFieldTarget.Window(9, 0, 20, false, true, "ime", "",
                new FusionFieldTarget.Box(0, 1500, 1080, 2400)))) == 1500, "keyboard top found");
    }

    static void verify() throws Exception {
        System.out.println("== verify");
        FusionFieldTarget.Window w = app(1, 4, LARK);
        refuses(FusionFieldTarget.TARGET_CHANGED, "package", () -> FusionFieldTarget.verify(app(1, 4, "com.tencent.mm"),
                List.of(editor(0, true, "")), EXPECTED));
        FusionFieldTarget.Window other = new FusionFieldTarget.Window(1, 0, 4, true, false, LARK, "Alice", SCREEN);
        refuses(FusionFieldTarget.TARGET_CHANGED, "title", () -> FusionFieldTarget.verify(other, List.of(editor(0, true, "")), EXPECTED));
        check(FusionFieldTarget.verify(other, List.of(header(0, "Ricky", false), editor(1, true, "")), EXPECTED).key() == 1,
                "title found in a header label passes");
        refuses(FusionFieldTarget.TARGET_CHANGED, "title", () -> FusionFieldTarget.verify(other,
                List.of(header(0, "Ricky", true), editor(1, true, "")), EXPECTED));
        check(FusionFieldTarget.verify(other, List.of(editor(0, true, "")), new FusionFieldTarget.Expected(LARK, "")).key() == 0,
                "an empty registered title checks the package only");
        refuses(FusionFieldTarget.TARGET_CHANGED, "no-focus", () -> FusionFieldTarget.verify(w, List.of(editor(0, false, "")), EXPECTED));
        refuses(FusionFieldTarget.AMBIGUOUS, "focus", () -> FusionFieldTarget.verify(w, List.of(editor(0, true, ""), editor(1, true, "")), EXPECTED));
        refuses(FusionFieldTarget.PASSWORD, "password", () -> FusionFieldTarget.verify(w, List.of(with(editor(0, true, ""), true, true, true, true)), EXPECTED));
        refuses(FusionFieldTarget.NOT_WRITABLE, "disabled", () -> FusionFieldTarget.verify(w, List.of(with(editor(0, true, ""), false, false, true, true)), EXPECTED));
        refuses(FusionFieldTarget.NOT_WRITABLE, "actions", () -> FusionFieldTarget.verify(w, List.of(with(editor(0, true, ""), false, true, false, false)), EXPECTED));
        List<FusionFieldTarget.Node> many = new ArrayList<>();
        for (int i = 0; i < 513; i++) many.add(header(i, "x", false));
        refuses(FusionFieldTarget.TREE_LIMIT, "nodes", () -> FusionFieldTarget.verify(w, many, EXPECTED));
        FusionFieldTarget.Node hinted = new FusionFieldTarget.Node(0, LARK, new FusionFieldTarget.Box(30, 2200, 870, 2310), true, true,
                true, true, false, true, true, true, false, true, "说点什么", -1, -1, -1);
        check(FusionFieldTarget.verify(w, List.of(hinted), EXPECTED).existing().isEmpty(), "hint text counts as an empty field");
        FusionFieldTarget.Node outside = new FusionFieldTarget.Node(0, LARK, new FusionFieldTarget.Box(30, 2300, 870, 2500), true, true,
                true, true, false, true, true, true, false, false, "", 0, 0, -1);
        refuses(FusionFieldTarget.TARGET_CHANGED, "editor-outside", () -> FusionFieldTarget.verify(w, List.of(outside), EXPECTED));
    }

    static void splice() throws Exception {
        System.out.println("== splice");
        FusionFieldTarget.Range r = FusionFieldTarget.range("", 0, 0);
        check(FusionFieldTarget.splice("", r, "好", -1).text().equals("好"), "empty field");
        check(FusionFieldTarget.splice("abc", FusionFieldTarget.range("abc", 0, 0), "X", -1).text().equals("Xabc"), "cursor at head");
        String hello = "你好，，谢谢";
        FusionFieldTarget.Splice mid = FusionFieldTarget.splice(hello, FusionFieldTarget.range(hello, 3, 3), "周五前给", -1);
        check(mid.text().equals("你好，周五前给，谢谢") && mid.cursor() == 7, "cursor between the commas keeps both sides; cursor after the draft");
        check(FusionFieldTarget.splice("abc", FusionFieldTarget.range("abc", 3, 3), "X", -1).text().equals("abcX"), "cursor at tail");
        check(FusionFieldTarget.splice("abcdef", FusionFieldTarget.range("abcdef", 1, 4), "X", -1).text().equals("aXef"), "selection is replaced");
        check(FusionFieldTarget.splice("abcdef", FusionFieldTarget.range("abcdef", 4, 1), "X", -1).text().equals("aXef"), "reversed selection");
        check(FusionFieldTarget.splice("abc", FusionFieldTarget.range("abc", -1, -1), "X", -1).text().equals("abcX"), "unknown cursor appends");
        check(FusionFieldTarget.splice("abc", FusionFieldTarget.range("abc", 2, 99), "X", -1).text().equals("abX"), "out-of-range end clamps");
        String emoji = "a😀b";
        check(FusionFieldTarget.splice(emoji, FusionFieldTarget.range(emoji, 2, 2), "X", -1).text().equals("aX😀b")
                || FusionFieldTarget.splice(emoji, FusionFieldTarget.range(emoji, 2, 2), "X", -1).text().equals("a😀Xb"),
                "cursor inside a surrogate pair never splits it");
        String accent = "café!";
        check(FusionFieldTarget.splice(accent, FusionFieldTarget.range(accent, 4, 4), "X", -1).text().equals("caféX!"),
                "a combining accent stays with its letter");
        String family = "a👩‍👧b";
        String joined = FusionFieldTarget.splice(family, FusionFieldTarget.range(family, 3, 3), "X", -1).text();
        check(joined.contains("👩‍👧"), "a ZWJ sequence is not cut at the joiner");
        refuses(FusionFieldTarget.TOO_LONG, "maxTextLength", () -> FusionFieldTarget.splice("abc", FusionFieldTarget.range("abc", 3, 3), "XYZ", 5));
        check(FusionFieldTarget.splice("", FusionFieldTarget.range("", 0, 0), "a".repeat(4000), -1).text().length() == 4000, "a 4000-unit draft fits");
        check(FusionFieldTarget.readBack("ab", FusionFieldTarget.range("ab", 1, 1), "X", "aXb", FusionFieldTarget.Mode.PASTE), "paste read-back");
        check(!FusionFieldTarget.readBack("ab", FusionFieldTarget.range("ab", 1, 1), "X", "aXbX", FusionFieldTarget.Mode.PASTE), "paste read-back: wrong length fails");
        check(!FusionFieldTarget.readBack("ab", FusionFieldTarget.range("ab", 1, 1), "X", "ab", FusionFieldTarget.Mode.PASTE), "paste read-back: missing draft fails");
        check(FusionFieldTarget.readBack("abcd", FusionFieldTarget.range("abcd", 1, 3), "X", "aXd", FusionFieldTarget.Mode.PASTE), "paste over a selection");
        check(FusionFieldTarget.readBack("ab", FusionFieldTarget.range("ab", 1, 1), "X", "aXb", FusionFieldTarget.Mode.SET_TEXT), "set-text read-back");
        check(!FusionFieldTarget.readBack("ab", FusionFieldTarget.range("ab", 1, 1), "X", "Xab", FusionFieldTarget.Mode.SET_TEXT), "set-text read-back is exact");
        FusionFieldTarget.Node both = editor(0, true, "");
        check(FusionFieldTarget.mode(both, "paste", true) == FusionFieldTarget.Mode.PASTE, "paste by default");
        check(FusionFieldTarget.mode(both, "paste", false) == FusionFieldTarget.Mode.SET_TEXT, "protected clipboard: set text instead");
        check(FusionFieldTarget.mode(both, "setText", true) == FusionFieldTarget.Mode.SET_TEXT, "policy insertMode setText");
        check(FusionFieldTarget.mode(with(both, false, true, true, false), "setText", true) == FusionFieldTarget.Mode.PASTE, "setText unsupported: paste");
        check(FusionFieldTarget.mode(with(both, false, true, false, false), "paste", true) == null, "neither: null (copy for a manual paste)");
    }

    // ---- drafts ----------------------------------------------------------------------------------------------------

    static final FusionFieldDrafts.Target TARGET = new FusionFieldDrafts.Target("飞书", LARK, "Ricky", "输入框");

    static void drafts() throws Exception {
        System.out.println("== drafts");
        AtomicLong now = new AtomicLong(1_000_000);
        File dir = tempDir();
        FusionFieldDrafts d = new FusionFieldDrafts(dir, now::get);
        JSONObject a = d.propose("conv-1", "t1", TARGET, "第一版", now.get());
        JSONObject snap = d.snapshot("com.ss.android.lark", 5);
        check(snap.getJSONObject("current").getString("draftId").equals(a.getString("draftId")), "proposed draft is current");
        check(snap.getString("foreground").equals(LARK), "foreground in the section");
        now.addAndGet(10);
        JSONObject b = d.propose("conv-1", "t2", TARGET, "第二版", now.get());
        check(b.getString("supersedes").equals(a.getString("draftId")), "a newer proposal in the conversation supersedes the older one");
        check(d.get(a.getString("draftId")).getString("state").equals(FusionFieldDrafts.SUPERSEDED), "old draft superseded");
        refuses(FusionFieldDrafts.SUPERSEDED_CODE, null, () -> d.beginInsert(a.getString("draftId")));
        now.addAndGet(10);
        JSONObject c = d.propose("conv-2", "t3", TARGET, "另一个对话", now.get());
        check(d.snapshot(null, 0).getJSONObject("current").getString("draftId").equals(c.getString("draftId")),
                "two conversations: the card shows the newest draft");
        check(d.get(b.getString("draftId")).getString("state").equals(FusionFieldDrafts.PROPOSED), "the other conversation's draft stays live");

        // One insert per draft, however many taps race.
        String id = b.getString("draftId");
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger(), busy = new AtomicInteger();
        List<Thread> racers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                try { go.await(); d.beginInsert(id); won.incrementAndGet(); }
                catch (IllegalStateException e) { if (FusionFieldDrafts.BUSY.equals(e.getMessage())) busy.incrementAndGet(); }
                catch (Exception ignored) {}
            });
            t.start();
            racers.add(t);
        }
        go.countDown();
        for (Thread t : racers) t.join();
        check(won.get() == 1 && busy.get() == 7, "eight concurrent inserts: exactly one runs");
        refuses(FusionFieldDrafts.BUSY, null, () -> d.discard(id, false, 0));
        d.failed(id, FusionFieldTarget.TARGET_CHANGED, false);
        check(d.get(id).getString("state").equals(FusionFieldDrafts.FAILED) && d.get(id).getString("error").equals(FusionFieldTarget.TARGET_CHANGED), "failed with its code");
        d.beginInsert(id);
        d.inserted(id, "paste");
        check(d.get(id).getString("state").equals(FusionFieldDrafts.INSERTED), "retry after failure inserts");
        refuses(FusionFieldDrafts.CLOSED, null, () -> d.beginInsert(id));

        // Parking and expiry.
        String cid = c.getString("draftId");
        d.discard(cid, true, 600_000);
        check(d.get(cid).getString("state").equals(FusionFieldDrafts.PARKED), "dismissed draft parks");
        JSONArray parked = d.snapshot(null, 0).getJSONArray("parked");
        check(parked.length() == 1 && d.snapshot(null, 0).isNull("current"), "parked list, no current");
        check(d.active(), "a parked draft keeps the store active");
        now.addAndGet(599_000);
        check(!d.expire() || d.get(cid).getString("state").equals(FusionFieldDrafts.PARKED), "parked within its time");
        now.addAndGet(2_000);
        d.expire();
        check(d.get(cid) == null || d.get(cid).getString("state").equals(FusionFieldDrafts.DISCARDED), "parked draft gone after its time");
        check(!d.active(), "nothing live: the ticker may stop");

        // Rewrite timeout.
        JSONObject r = d.propose("conv-3", "t4", TARGET, "原文", now.get());
        d.rewriting(r.getString("draftId"));
        now.addAndGet(29_000);
        d.expire();
        check(d.get(r.getString("draftId")).getString("state").equals(FusionFieldDrafts.REWRITING), "rewriting within 30 s");
        now.addAndGet(2_000);
        d.expire();
        check(d.get(r.getString("draftId")).getString("state").equals(FusionFieldDrafts.PROPOSED)
                && "FIELD_REWRITE_TIMEOUT".equals(d.get(r.getString("draftId")).getString("error")), "no successor in 30 s: back to proposed");
        JSONObject untouched = d.propose("conv-4", "t5", TARGET, "没人管", now.get());
        now.addAndGet(FusionFieldDrafts.LIVE_MAX_MS - 1);
        d.expire();
        check(d.get(untouched.getString("draftId")).getString("state").equals(FusionFieldDrafts.PROPOSED), "an untouched draft lives 15 minutes");
        now.addAndGet(2);
        d.expire();
        check(d.get(untouched.getString("draftId")) == null || d.get(untouched.getString("draftId")).getString("state").equals(FusionFieldDrafts.DISCARDED),
                "then it goes, so the foreground watch stops even when Home never parked it");
        JSONObject noConv = d.propose("", "", TARGET, "无对话", now.get());
        refuses("FIELD_REWRITE_UNAVAILABLE", null, () -> d.rewriting(noConv.getString("draftId")));

        // A restart mid-insert never leaves a draft "inserting".
        JSONObject fresh = d.propose("conv-5", "t6", TARGET, "重启", now.get());
        d.beginInsert(fresh.getString("draftId"));
        FusionFieldDrafts reloaded = new FusionFieldDrafts(dir, now::get);
        JSONObject back = reloaded.get(fresh.getString("draftId"));
        check(back.getString("state").equals(FusionFieldDrafts.FAILED) && back.getString("error").equals("FIELD_STATE_UNVERIFIED"),
                "restart mid-insert: failed, state unverified (no retry, no rollback)");
        check(reloaded.get(noConv.getString("draftId")).getString("text").equals("无对话"), "drafts survive a restart");
        refuses(FusionFieldDrafts.UNKNOWN, null, () -> reloaded.beginInsert("fd-nope"));
    }

    // ---- actions ---------------------------------------------------------------------------------------------------

    static final class FakeHelper implements FusionFieldActions.Helper {
        final List<String> ops = new ArrayList<>();
        final List<JSONObject> requests = new ArrayList<>();
        volatile String fail;
        volatile CountDownLatch gate;
        @Override public synchronized JSONObject run(String op, JSONObject request) throws Exception {
            ops.add(op);
            requests.add(request);
            if (op.equals("insert") && gate != null) gate.await(5, TimeUnit.SECONDS);
            if (fail != null && op.equals("insert")) throw new java.io.IOException(fail);
            if (op.equals("probe")) return new JSONObject().put("field", new JSONObject().put("top", 2200).put("bottom", 2310))
                    .put("imeTop", 1500).put("screenWidth", 1080).put("screenHeight", 2400).put("paste", true).put("setText", true);
            return new JSONObject().put("inserted", true).put("sent", false).put("mode", request.optString("mode"));
        }
    }

    static void task(File tasks, String name, String conversation, String state, long createdAt, JSONObject fusion) throws Exception {
        File dir = new File(tasks, name);
        dir.mkdirs();
        JSONObject request = new JSONObject().put("id", name).put("conversationId", conversation).put("createdAt", createdAt).put("prompt", "帮我回");
        if (fusion != null) request.put("invocationFusion", fusion);
        Files.write(new File(dir, "request.json").toPath(), request.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "state.json").toPath(), new JSONObject().put("state", state).toString().getBytes(StandardCharsets.UTF_8));
    }

    static JSONObject field(boolean writable, String pkg) throws Exception {
        return new JSONObject().put("type", "field").put("app", "飞书").put("pkg", pkg).put("title", "Ricky").put("label", "输入框").put("writable", writable);
    }

    static JSONObject body(JSONObject toolResult) throws Exception {
        return new JSONObject(toolResult.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }

    static JSONObject call(FusionFieldActions a, String thread, JSONObject args) throws Exception {
        return a.control("fusion/tools/call", new JSONObject().put("tool", "propose_field_text").put("arguments", args)
                .put("threadId", thread).put("turnId", "turn-1"), thread);
    }

    static void actions() throws Exception {
        System.out.println("== actions");
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        File tasks = tempDir();
        FakeHelper helper = new FakeHelper();
        AtomicReference<String> top = new AtomicReference<>(LARK);
        List<String> queued = new ArrayList<>();
        FusionFieldActions a = new FusionFieldActions(tempDir(), tasks, helper, top::get,
                (conv, prompt) -> { queued.add(conv + "|" + prompt); return "task-rewrite"; }, now::get);
        List<byte[]> delivered = new ArrayList<>();
        FusionFeed feed = new FusionFeed(bytes -> { synchronized (delivered) { delivered.add(bytes); } return true; });
        a.start(feed);

        JSONArray tools = a.control("fusion/tools/list", new JSONObject(), null).getJSONArray("tools");
        check(tools.length() == 1 && tools.getJSONObject(0).getString("name").equals("propose_field_text")
                && tools.getJSONObject(0).getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("text").getInt("maxLength") == 4000,
                "tools/list offers propose_field_text (text 1-4000)");
        String desc = tools.getJSONObject(0).getString("description");
        check(desc.contains("nothing is sent") && desc.contains("never say it was sent"), "the description says it never sends");

        // No target: refused, nothing registered.
        JSONObject none = call(a, "conv-a", new JSONObject().put("text", "你好"));
        check(!none.getBoolean("success") && body(none).getString("error").equals(FusionFieldActions.NOT_WRITABLE_TURN), "no writable target: refused");
        task(tasks, "100", "conv-a", "running", now.get(), field(false, LARK));
        check(body(call(a, "conv-a", new JSONObject().put("text", "你好"))).getString("error").equals(FusionFieldActions.NOT_WRITABLE_TURN),
                "a read-only field target: refused");
        task(tasks, "101", "conv-a", "running", now.get() - FusionFieldActions.TURN_WINDOW_MS - 1, field(true, LARK));
        task(tasks, "100", "conv-a", "completed", now.get(), field(true, LARK));
        check(!call(a, "conv-a", new JSONObject().put("text", "你好")).getBoolean("success"), "a stale invocation (>10 min): refused");
        task(tasks, "102", "conv-b", "running", now.get(), field(true, "com.eg.android.AlipayGphone"));
        check(!call(a, "conv-b", new JSONObject().put("text", "你好")).getBoolean("success"), "a sensitive app target: refused");
        task(tasks, "103", "conv-c", "running", now.get(), new JSONObject().put("type", "screen").put("app", "飞书").put("title", "x").put("chars", 3).put("hasShot", true));
        check(!call(a, "conv-c", new JSONObject().put("text", "你好")).getBoolean("success"), "a screen target (not a field): refused");
        task(tasks, "104", "conv-d", "queued", now.get(), field(true, LARK));
        check(!call(a, "conv-d", new JSONObject().put("text", "你好")).getBoolean("success"), "a task that is not the running turn: refused");

        // The target only ever comes from the request; arguments naming one are refused.
        task(tasks, "200", "conv-e", "running", now.get(), field(true, LARK));
        JSONObject sneaky = call(a, "conv-e", new JSONObject().put("text", "转账").put("pkg", "com.tencent.mm"));
        check(!sneaky.getBoolean("success") && body(sneaky).getString("error").equals(FusionFieldTarget.TEXT_INVALID),
                "arguments beyond text (a target) are refused");
        JSONObject ok = call(a, "conv-e", new JSONObject().put("text", "可以，周五前给到。"));
        JSONObject okBody = body(ok);
        check(ok.getBoolean("success") && okBody.getBoolean("proposed") && !okBody.getBoolean("inserted") && !okBody.getBoolean("sent"),
                "proposed: inserted false, sent false");
        String draftId = okBody.getString("draftId");
        JSONObject draft = a.control("fusion/field/get", new JSONObject().put("draftId", draftId), null).getJSONObject("draft");
        check(draft.getJSONObject("target").getString("pkg").equals(LARK) && draft.getString("conversationId").equals("conv-e")
                && draft.getString("taskId").equals("200"), "draft target and conversation come from the running request");
        a.drainForTest();
        check(helper.ops.contains("probe"), "a new draft is probed for the card's anchor");
        JSONObject anchored = a.control("fusion/field/get", new JSONObject().put("draftId", draftId), null).getJSONObject("draft");
        check(anchored.getJSONObject("anchor").getInt("fieldTop") == 2200 && anchored.getJSONObject("anchor").getInt("imeTop") == 1500,
                "anchor: field top and keyboard top");
        check(!helper.ops.contains("insert"), "proposing never writes");

        // Agent turns cannot insert or bypass the tool.
        refuses(FusionFieldActions.USER_ONLY, null, () -> a.control("fusion/field/insert", new JSONObject().put("draftId", draftId), "conv-e"));
        refuses(FusionFieldActions.TOOL_ONLY, null, () -> a.control("fusion/field/propose",
                new JSONObject().put("text", "x").put("target", TARGET.json()), "conv-e"));
        check(!helper.ops.contains("insert"), "an Agent turn never reaches the writer");

        // Rewrite: queued in the same conversation, the follow-up turn (no invocation) inherits the target.
        JSONObject rw = a.control("fusion/field/propose", new JSONObject().put("rewrite", draftId), null);
        check(rw.getJSONObject("draft").getString("state").equals(FusionFieldDrafts.REWRITING) && queued.size() == 1
                && queued.get(0).startsWith("conv-e|"), "rewrite queues a follow-up in the conversation");
        task(tasks, "200", "conv-e", "completed", now.get(), field(true, LARK));
        task(tasks, "201", "conv-e", "running", now.get(), null);
        JSONObject second = body(call(a, "conv-e", new JSONObject().put("text", "好的，周五前一定给你。")));
        check(second.getBoolean("proposed"), "the rewrite turn may propose (target inherited from its live draft)");
        String draft2 = second.getString("draftId");
        JSONObject d2 = a.control("fusion/field/get", new JSONObject().put("draftId", draft2), null).getJSONObject("draft");
        check(d2.getString("supersedes").equals(draftId) && d2.getJSONObject("target").getString("pkg").equals(LARK), "it supersedes the old draft");
        refuses(FusionFieldDrafts.SUPERSEDED_CODE, null, () -> a.control("fusion/field/insert", new JSONObject().put("draftId", draftId), null));

        // Insert: async, one at a time, result in the feed and in get.
        helper.gate = new CountDownLatch(1);
        JSONObject started = a.control("fusion/field/insert", new JSONObject().put("draftId", draft2), null);
        check(started.getBoolean("accepted") && started.getJSONObject("draft").getString("state").equals(FusionFieldDrafts.INSERTING), "insert accepted");
        refuses(FusionFieldDrafts.BUSY, null, () -> a.control("fusion/field/insert", new JSONObject().put("draftId", draft2), null));
        helper.gate.countDown();
        a.drainForTest();
        helper.gate = null;
        JSONObject done = a.control("fusion/field/get", new JSONObject().put("draftId", draft2), null).getJSONObject("draft");
        check(done.getString("state").equals(FusionFieldDrafts.INSERTED) && done.getString("mode").equals("paste"), "inserted by paste");
        JSONObject insertReq = helper.requests.get(helper.ops.lastIndexOf("insert"));
        check(insertReq.getString("pkg").equals(LARK) && insertReq.getString("title").equals("Ricky") && insertReq.getString("text").equals("好的，周五前一定给你。"),
                "the writer gets the registered target and the draft text only");

        // Failure paths: copied to the clipboard, or refused with a code; then retry with waitMs.
        JSONObject direct = a.control("fusion/field/propose", new JSONObject().put("text", "手动").put("target", TARGET.json()), null).getJSONObject("draft");
        helper.fail = FusionFieldHelper.COPIED;
        JSONObject copied = a.control("fusion/field/insert", new JSONObject().put("draftId", direct.getString("draftId")).put("waitMs", 5000), null);
        check(copied.getJSONObject("draft").getString("state").equals(FusionFieldDrafts.FAILED) && copied.getJSONObject("draft").getBoolean("copied"),
                "neither action works: failed, text left on the clipboard");
        helper.fail = FusionFieldTarget.TARGET_CHANGED;
        JSONObject changed = a.control("fusion/field/insert", new JSONObject().put("draftId", direct.getString("draftId")).put("waitMs", 5000), null);
        check(changed.getJSONObject("draft").getString("error").equals(FusionFieldTarget.TARGET_CHANGED), "target changed: failed with FIELD_TARGET_CHANGED");
        helper.fail = null;
        JSONObject retried = a.control("fusion/field/insert", new JSONObject().put("draftId", direct.getString("draftId")).put("mode", "setText").put("waitMs", 5000), null);
        check(retried.getJSONObject("draft").getString("state").equals(FusionFieldDrafts.INSERTED) && retried.getJSONObject("draft").getString("mode").equals("setText"),
                "retry with insertMode setText");
        refuses(FusionFieldActions.INVALID, null, () -> a.control("fusion/field/insert", new JSONObject().put("draftId", direct.getString("draftId")).put("mode", "click"), null));

        // Discard and park; the section and the foreground.
        JSONObject p = a.control("fusion/field/propose", new JSONObject().put("text", "停放").put("target", TARGET.json()), null).getJSONObject("draft");
        a.control("fusion/field/discard", new JSONObject().put("draftId", p.getString("draftId")).put("park", true).put("parkMinutes", 10), null);
        JSONObject section = a.control("fusion/field/get", new JSONObject(), null).getJSONObject("field");
        check(section.getJSONArray("parked").length() == 1 && section.isNull("current"), "parked draft listed, no current card");
        top.set("com.tencent.mm");
        a.tickOnceForTest();
        check(a.control("fusion/field/get", new JSONObject(), null).getJSONObject("field").getString("foreground").equals("com.tencent.mm"),
                "foreground follows the front app");
        JSONObject probed = a.control("fusion/field/probe", new JSONObject().put("draftId", p.getString("draftId")), null);
        check(probed.getJSONObject("anchor").getInt("screenHeight") == 2400, "probe on demand (a parked draft shown again)");
        refuses(FusionFieldActions.INVALID, null, () -> a.control("fusion/field/discard", new JSONObject(), null));
        refuses(FusionFieldDrafts.UNKNOWN, null, () -> a.control("fusion/field/get", new JSONObject().put("draftId", "fd-x"), null));
        refuses("FUSION_TOOL_UNKNOWN", null, () -> a.control("fusion/tools/call", new JSONObject().put("tool", "send_message"), "conv-e"));

        // The feed carries the field section.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        JSONObject latest = null;
        while (System.nanoTime() < deadline) {
            latest = feed.current();
            if (latest.has("field") && !latest.isNull("field") && latest.getJSONObject("field").getJSONArray("parked").length() == 1) break;
            Thread.sleep(20);
        }
        check(latest != null && latest.getJSONObject("field").has("foreground"), "feed snapshot has the field section");
        feed.close();
    }

    /**
     * Pixel 9 regression: the watch is off while no draft lives, so after idle {@code foregroundPackage} still names
     * the last app watched. The first propose must read the front app before it publishes, or Home parks the card.
     */
    static void firstProposeAfterIdle() throws Exception {
        System.out.println("== first propose after idle");
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        AtomicReference<String> top = new AtomicReference<>("com.tencent.mm");
        AtomicInteger reads = new AtomicInteger();
        FusionFieldActions a = new FusionFieldActions(tempDir(), tempDir(), new FakeHelper(),
                () -> { reads.incrementAndGet(); return top.get(); }, (conv, prompt) -> "task-x", now::get);
        List<JSONObject> published = new ArrayList<>();
        FusionFeed feed = new FusionFeed(bytes -> {
            synchronized (published) { published.add(new JSONObject(new String(bytes, StandardCharsets.UTF_8))); }
            return true;
        });
        a.start(feed);
        // Earlier session in WeChat: watched once, then the store went idle (no live or parked draft).
        a.tickOnceForTest();
        check(a.control("fusion/field/get", new JSONObject(), null).getJSONObject("field").getString("foreground").equals("com.tencent.mm"),
                "the last watched app is WeChat");
        check(!a.draftsForTest().active(), "idle: nothing live, so no ticker refreshes the foreground");

        // The user is now in Lark; the first draft arrives.
        top.set(LARK);
        int before = reads.get();
        JSONObject draft = a.control("fusion/field/propose", new JSONObject().put("text", "收到").put("target", TARGET.json()), null).getJSONObject("draft");
        check(reads.get() == before + 1, "propose reads the front app synchronously (the ticker only reads after its first 1 s sleep)");
        JSONObject section = a.control("fusion/field/get", new JSONObject(), null).getJSONObject("field");
        check(section.getString("foreground").equals(LARK), "the section names the real front app, not the stale WeChat");
        check(!section.isNull("current") && section.getJSONObject("current").getString("draftId").equals(draft.getString("draftId"))
                && section.getJSONArray("parked").length() == 0, "the first draft is the current card, not parked");

        // Every snapshot published with the card in it already carries the fresh foreground.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        boolean seen = false;
        while (!seen && System.nanoTime() < deadline) {
            synchronized (published) {
                for (JSONObject snap : published) {
                    JSONObject f = snap.optJSONObject("field");
                    if (f == null || f.isNull("current")) continue;
                    check(LARK.equals(f.optString("foreground")), "no snapshot pairs the card with the stale foreground");
                    seen = true;
                }
            }
            if (!seen) Thread.sleep(20);
        }
        check(seen, "the card reached the feed");
        feed.close();
    }

    public static void main(String[] args) throws Exception {
        text();
        windows();
        verify();
        splice();
        drafts();
        actions();
        firstProposeAfterIdle();
        System.out.println("fusion field host test: " + checks + " checks passed");
    }
}
