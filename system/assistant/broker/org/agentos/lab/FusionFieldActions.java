// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion groups {@code field} and {@code tools} (FM-3, contract §3.4): in-place write-back. The model can only
 * <em>propose</em> a draft ({@code taku_phone.propose_field_text}); the text reaches the other app's field when the
 * user taps Insert on the draft card, and it is never sent.
 *
 * <ul>
 *   <li>{@code fusion/tools/list}: the {@code propose_field_text} definition. The list has no turn context, so the
 *       gate is at the call: a call is served only when the calling turn's request carries a writable field target
 *       ({@code invocationFusion}, written from Home's AssistStructure, never from the model or page text), or when
 *       the conversation already has a live draft (a rewrite). The tool's arguments cannot name a target.
 *   <li>{@code fusion/tools/call}: serves the tool; the answer always says {@code inserted:false, sent:false}.
 *   <li>{@code fusion/field/propose}: owner actions — {@code {rewrite: draftId}} asks the conversation for another
 *       wording; {@code {text, target}} registers a draft directly (demo and test scripts; refused from an Agent turn).
 *   <li>{@code fusion/field/get}, {@code insert}, {@code discard}, {@code probe}: what the card does. {@code insert}
 *       is refused from an Agent turn ({@code FIELD_INSERT_USER_ONLY}): only the user's tap (or a root script)
 *       writes.
 * </ul>
 *
 * The feed section {@code field} ({@link FusionFieldDrafts#snapshot}) carries the current draft, parked drafts and
 * the foreground package (watched only while a draft is live or parked, 1 Hz, an in-process binder call).
 */
final class FusionFieldActions implements FusionActions.Group {
    static final String TOOL = "propose_field_text";
    static final String NOT_WRITABLE_TURN = "FIELD_NO_WRITABLE_TARGET", USER_ONLY = "FIELD_INSERT_USER_ONLY",
            TOOL_ONLY = "FIELD_PROPOSE_TOOL_ONLY", INVALID = "FIELD_ARGUMENT_INVALID";
    static final String REWRITE_PROMPT = "把刚才的草稿换一种说法，意思不变，再用 propose_field_text 提一次。只是草稿，不要发送。";
    static final File TASKS = new File("/data/local/agentos/runtime/tasks");
    /** A turn's target is good for 10 minutes after the invocation (the card itself pops only within 5). */
    static final long TURN_WINDOW_MS = 10 * 60_000L;
    static final int TASK_SCAN = 200;
    static final long TICK_MS = 1_000, MAX_INSERT_WAIT_MS = 15_000;

    /** The app_process helper ({@link FusionFieldHelper#run}); host tests stand in a fake. */
    interface Helper { JSONObject run(String op, JSONObject request) throws Exception; }
    /** The package of the task in front on display 0 (null: unknown). */
    interface Foreground { String topPackage() throws Exception; }
    /** Queues a follow-up message in a conversation; returns the task id. */
    interface Rewriter { String queue(String conversationId, String prompt) throws Exception; }

    private final FusionFieldDrafts drafts;
    private final File tasks;
    private final Helper helper;
    private final Foreground foreground;
    private final Rewriter rewriter;
    private final LongSupplier clock;
    private final ExecutorService jobs = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fusion-field");
        t.setDaemon(true);
        return t;
    });
    private volatile FusionFeed feed;
    private volatile String foregroundPackage;
    private volatile long foregroundAt;
    private Thread ticker;

    FusionFieldActions(File haiproDirectory) throws Exception {
        this(haiproDirectory, TASKS, FusionFieldHelper::run, FusionFieldActions::systemForeground,
                FusionFieldActions::queueFollowUp, System::currentTimeMillis);
    }

    FusionFieldActions(File haiproDirectory, File tasks, Helper helper, Foreground foreground, Rewriter rewriter,
                       LongSupplier clock) throws Exception {
        this.drafts = new FusionFieldDrafts(haiproDirectory, clock);
        this.tasks = tasks;
        this.helper = helper;
        this.foreground = foreground;
        this.rewriter = rewriter;
        this.clock = clock;
    }

    @Override public void start(FusionFeed feed) {
        this.feed = feed;
        feed.register("field", () -> drafts.snapshot(foregroundPackage, foregroundAt));
        if (drafts.active()) ensureTicker();
    }

    @Override public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
        boolean agentTurn = caller != null && !caller.isEmpty();
        switch (action) {
            case "fusion/tools/list": return new JSONObject().put("tools", new JSONArray().put(definition()));
            case "fusion/tools/call": return toolCall(spec);
            case "fusion/field/propose":
                if (agentTurn) throw new IllegalStateException(TOOL_ONLY);
                return spec.has("rewrite") ? rewrite(string(spec, "rewrite")) : proposeDirect(spec);
            case "fusion/field/get": {
                if (!spec.has("draftId")) return new JSONObject().put("field", drafts.snapshot(foregroundPackage, foregroundAt)).put("drafts", drafts.all());
                JSONObject d = drafts.get(string(spec, "draftId"));
                if (d == null) throw new IllegalArgumentException(FusionFieldDrafts.UNKNOWN);
                return new JSONObject().put("draft", d);
            }
            case "fusion/field/insert":
                if (agentTurn) throw new IllegalStateException(USER_ONLY);
                return insert(string(spec, "draftId"), spec.optString("mode", "paste"), wait(spec));
            case "fusion/field/discard": {
                long minutes = spec.has("parkMinutes") ? whole(spec.get("parkMinutes"), 1440) : FusionFieldDrafts.DEFAULT_PARK_MS / 60_000L;
                drafts.discard(string(spec, "draftId"), spec.optBoolean("park", false), minutes * 60_000L);
                touch();
                return new JSONObject().put("draft", drafts.get(string(spec, "draftId")));
            }
            case "fusion/field/probe": return probe(string(spec, "draftId"));
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    // ---- the tool --------------------------------------------------------------------------------------------------

    static JSONObject definition() throws Exception {
        return new JSONObject().put("type", "function").put("name", TOOL)
                .put("description", "Propose a draft for the text field the user had focused when they invoked Taku "
                        + "(the invocation target marked writable). Call it only when the user asked you to write "
                        + "something for that field. It only registers a draft: nothing is typed into the field and "
                        + "nothing is sent. The user sees the draft above the field and taps Insert themselves, then "
                        + "sends with the app's own button. After calling it, tell the user in one sentence that the "
                        + "draft is ready; never say it was sent or inserted. Without a writable target it is refused.")
                .put("inputSchema", new JSONObject().put("type", "object").put("additionalProperties", false)
                        .put("required", new JSONArray().put("text"))
                        .put("properties", new JSONObject().put("text", new JSONObject().put("type", "string")
                                .put("minLength", 1).put("maxLength", FusionFieldTarget.MAX_TEXT)
                                .put("description", "The draft, exactly as it should appear in the field. Newlines allowed."))));
    }

    private JSONObject toolCall(JSONObject spec) throws Exception {
        if (!TOOL.equals(spec.opt("tool"))) throw new IllegalArgumentException("FUSION_TOOL_UNKNOWN");
        JSONObject args = spec.optJSONObject("arguments");
        String thread = spec.optString("threadId");
        try {
            if (args == null || !(args.opt("text") instanceof String) || args.length() != 1)
                throw FusionFieldTarget.refuse(FusionFieldTarget.TEXT_INVALID, "arguments");
            String text = args.getString("text");
            FusionFieldTarget.validateText(text);
            Turn turn = turnTarget(thread);
            FusionFieldDrafts.Target target;
            String taskId = "";
            long invocationAt;
            if (turn != null) {
                target = turn.target;
                taskId = turn.taskId;
                invocationAt = turn.invocationAt;
            } else {
                // A rewrite: the follow-up turn has no invocation of its own; it inherits its draft's target.
                JSONObject live = drafts.live(thread);
                if (live == null) throw FusionFieldTarget.refuse(NOT_WRITABLE_TURN, "no-target");
                target = FusionFieldDrafts.Target.from(live.getJSONObject("target"));
                invocationAt = live.optLong("invocationAt");
            }
            JSONObject draft = drafts.propose(thread, taskId, target, text, invocationAt);
            proposed(draft);
            return toolResult(true, new JSONObject().put("proposed", true).put("inserted", false).put("sent", false)
                    .put("draftId", draft.getString("draftId")).put("app", target.app())
                    .put("note", "Draft shown to the user above the field; they insert and send it themselves."));
        } catch (FusionFieldTarget.Refusal | IllegalStateException refused) {
            return toolResult(false, new JSONObject().put("proposed", false).put("inserted", false).put("sent", false)
                    .put("error", refused.getMessage()).put("message", NOT_WRITABLE_TURN.equals(refused.getMessage())
                            ? "This request has no writable field target. Give the user the text in the chat instead."
                            : "The draft was not proposed."));
        }
    }

    private static JSONObject toolResult(boolean success, JSONObject body) throws Exception {
        return new JSONObject().put("success", success).put("contentItems", new JSONArray()
                .put(new JSONObject().put("type", "inputText").put("text", body.toString())));
    }

    record Turn(String taskId, FusionFieldDrafts.Target target, long invocationAt) {}

    /**
     * The calling turn's writable field target: the newest running task of this conversation, its request's
     * {@code invocationFusion} of type {@code field} with {@code writable: true}, at most 10 minutes old. Null otherwise.
     */
    Turn turnTarget(String conversationId) {
        if (conversationId == null || conversationId.isEmpty()) return null;
        File[] all = tasks.listFiles(File::isDirectory);
        if (all == null) return null;
        Arrays.sort(all, Comparator.comparing(File::getName).reversed());
        long now = clock.getAsLong();
        for (int i = 0; i < Math.min(all.length, TASK_SCAN); i++) {
            JSONObject request = readJson(new File(all[i], "request.json"));
            if (request == null || !conversationId.equals(request.optString("conversationId"))) continue;
            JSONObject state = readJson(new File(all[i], "state.json"));
            if (state == null || !"running".equals(state.optString("state"))) continue;
            long createdAt = request.optLong("createdAt");
            if (now - createdAt > TURN_WINDOW_MS) return null;
            JSONObject fusion = invocationFusion(request.opt("invocationFusion"));
            if (fusion == null || !"field".equals(fusion.optString("type")) || !fusion.optBoolean("writable", false)) return null;
            String pkg = fusion.optString("pkg");
            try { FusionFieldTarget.validatePackage(pkg); } catch (FusionFieldTarget.Refusal invalid) { return null; }
            return new Turn(request.optString("id", all[i].getName()), new FusionFieldDrafts.Target(
                    fusion.optString("app"), pkg, fusion.optString("title"), fusion.optString("label")), createdAt);
        }
        return null;
    }

    /**
     * The same shape rule as {@code HarnessEnvironment.invocationFusion} (flat string / number / boolean fields, at
     * most 2048 bytes): a request the model saw no target in never gets a target here either. Kept local so the
     * group does not pull the harness (and TaskBroker) into its host test.
     */
    static JSONObject invocationFusion(Object value) {
        if (!(value instanceof JSONObject target)) return null;
        if (target.toString().getBytes(StandardCharsets.UTF_8).length > 2048) return null;
        java.util.Iterator<String> keys = target.keys();
        while (keys.hasNext()) {
            Object field = target.opt(keys.next());
            if (!(field instanceof String || field instanceof Boolean || field instanceof Integer || field instanceof Long)) return null;
        }
        return target;
    }

    private static JSONObject readJson(File file) {
        try {
            if (!file.isFile() || file.length() > 256 * 1024) return null;
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) { return null; }
    }

    // ---- owner actions ---------------------------------------------------------------------------------------------

    private JSONObject proposeDirect(JSONObject spec) throws Exception {
        String text = string(spec, "text");
        FusionFieldTarget.validateText(text);
        JSONObject t = spec.optJSONObject("target");
        if (t == null) throw new IllegalArgumentException(INVALID);
        FusionFieldDrafts.Target target = new FusionFieldDrafts.Target(clip(t.optString("app"), 120), t.optString("pkg"),
                clip(t.optString("title"), FusionFieldTarget.MAX_TITLE), clip(t.optString("label"), 120));
        FusionFieldTarget.validatePackage(target.packageName());
        String conversation = spec.optString("conversationId");
        JSONObject draft = drafts.propose(conversation, "", target, text, clock.getAsLong());
        proposed(draft);
        return new JSONObject().put("draft", draft);
    }

    private JSONObject rewrite(String draftId) throws Exception {
        JSONObject draft = drafts.rewriting(draftId);
        touch();
        try {
            String task = rewriter.queue(draft.getString("conversationId"), REWRITE_PROMPT);
            return new JSONObject().put("draft", drafts.get(draftId)).put("taskId", task);
        } catch (Exception notQueued) {
            drafts.failed(draftId, "FIELD_REWRITE_UNAVAILABLE", false);
            touch();
            throw new IllegalStateException("FIELD_REWRITE_UNAVAILABLE");
        }
    }

    private JSONObject insert(String draftId, String mode, long waitMs) throws Exception {
        if (!mode.equals("paste") && !mode.equals("setText")) throw new IllegalArgumentException(INVALID);
        JSONObject draft = drafts.beginInsert(draftId);
        touch();
        JSONObject target = draft.getJSONObject("target");
        JSONObject request = new JSONObject().put("pkg", target.optString("pkg")).put("title", target.optString("title"))
                .put("text", draft.getString("text")).put("mode", mode);
        jobs.execute(() -> {
            try {
                JSONObject result = helper.run("insert", request);
                drafts.inserted(draftId, result.optString("mode", mode));
            } catch (Exception failed) {
                String code = failed.getMessage() != null && failed.getMessage().matches("[A-Z_]+") ? failed.getMessage() : FusionFieldHelper.UNVERIFIED;
                try { drafts.failed(draftId, code, FusionFieldHelper.COPIED.equals(code)); } catch (Exception gone) { /* draft forgotten meanwhile */ }
            }
            touch();
        });
        if (waitMs > 0) {
            long deadline = System.nanoTime() + waitMs * 1_000_000L;
            while (System.nanoTime() < deadline) {
                JSONObject now = drafts.get(draftId);
                if (now == null || !FusionFieldDrafts.INSERTING.equals(now.optString("state"))) return new JSONObject().put("draft", now);
                Thread.sleep(50);
            }
        }
        return new JSONObject().put("accepted", true).put("draft", drafts.get(draftId));
    }

    private JSONObject probe(String draftId) throws Exception {
        JSONObject draft = drafts.get(draftId);
        if (draft == null) throw new IllegalArgumentException(FusionFieldDrafts.UNKNOWN);
        JSONObject anchor = runProbe(draft);
        touch();
        return new JSONObject().put("anchor", anchor);
    }

    /** Probes the draft's target and stores where the card goes (or why it should not pop). */
    private JSONObject runProbe(JSONObject draft) throws Exception {
        JSONObject target = draft.getJSONObject("target");
        JSONObject anchor;
        try {
            JSONObject p = helper.run("probe", new JSONObject().put("pkg", target.optString("pkg")).put("title", target.optString("title")));
            JSONObject field = p.optJSONObject("field");
            anchor = new JSONObject().put("fieldTop", field == null ? -1 : field.optInt("top", -1))
                    .put("fieldBottom", field == null ? -1 : field.optInt("bottom", -1))
                    .put("imeTop", p.optInt("imeTop", -1)).put("screenWidth", p.optInt("screenWidth"))
                    .put("screenHeight", p.optInt("screenHeight")).put("paste", p.optBoolean("paste"))
                    .put("setText", p.optBoolean("setText")).put("error", JSONObject.NULL).put("at", clock.getAsLong());
        } catch (IOException refused) {
            anchor = new JSONObject().put("error", refused.getMessage() == null ? FusionFieldHelper.UNVERIFIED : refused.getMessage())
                    .put("at", clock.getAsLong());
        }
        drafts.anchor(draft.getString("draftId"), anchor);
        return anchor;
    }

    /**
     * A new draft: publish it, find where the card goes, watch the foreground while it lives.
     * The foreground is read first: the watch is off while no draft lives, so {@code foregroundPackage} may name the
     * last app watched long ago, and Home parks a card whose app is not in front (the first draft after idle parked
     * within 42 ms on Pixel 9).
     */
    private void proposed(JSONObject draft) {
        refreshForeground();
        touch();
        ensureTicker();
        jobs.execute(() -> {
            try { runProbe(draft); } catch (Exception ignored) { /* the card falls back to its default spot */ }
            touch();
        });
    }

    // ---- ticker: foreground and expiry, only while a draft is live or parked -----------------------------------

    private synchronized void ensureTicker() {
        if (ticker != null && ticker.isAlive()) return;
        ticker = new Thread(this::tick, "fusion-field-ticker");
        ticker.setDaemon(true);
        ticker.start();
    }

    private void tick() {
        try {
            while (true) {
                Thread.sleep(TICK_MS);
                boolean changed;
                try { changed = drafts.expire(); } catch (Exception broken) { changed = false; }
                if (refreshForeground()) changed = true;
                if (changed) touch();
                synchronized (this) {
                    if (!drafts.active()) { ticker = null; return; }
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** Reads the front app now; true when it changed. An unreadable front app counts as unknown (null). */
    private synchronized boolean refreshForeground() {
        String top = null;
        try { top = foreground.topPackage(); } catch (Exception unknown) { /* keep null */ }
        if (Objects.equals(top, foregroundPackage)) return false;
        foregroundPackage = top;
        foregroundAt = clock.getAsLong();
        return true;
    }

    /** Host tests: one tick without the thread. */
    void tickOnceForTest() throws Exception {
        boolean changed = drafts.expire();
        if (refreshForeground()) changed = true;
        if (changed) touch();
    }

    /** Host tests: wait for queued helper jobs. */
    void drainForTest() throws Exception {
        jobs.submit(() -> {}).get();
    }

    FusionFieldDrafts draftsForTest() { return drafts; }

    private void touch() {
        FusionFeed f = feed;
        if (f != null) f.touch("field");
    }

    // ---- platform defaults -----------------------------------------------------------------------------------------

    /**
     * The front task's top package on display 0, skipping our own translucent assistant overlay (it sits on top of
     * the app the user invoked from). Reflection on IActivityTaskManager, as DiningPollInput does.
     */
    static String systemForeground() throws Exception {
        Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        Method tasks = Class.forName("android.app.IActivityTaskManager").getMethod("getTasks", int.class, boolean.class, boolean.class, int.class);
        Object raw = tasks.invoke(service, 4, false, false, 0);
        if (!(raw instanceof List<?> list)) return null;
        for (Object entry : list) {
            if (!(entry instanceof android.app.ActivityManager.RunningTaskInfo task) || task.topActivity == null) continue;
            if (task.topActivity.getClassName().endsWith(".AssistantOverlayActivity")) continue;
            return task.topActivity.getPackageName();
        }
        return null;
    }

    /** Queues the rewrite follow-up the way {@code sessions/send} does (BrokerSessionActuator), looked up by name. */
    static String queueFollowUp(String conversationId, String prompt) throws Exception {
        Class<?> type = Class.forName("org.agentos.lab.BrokerSessionActuator");
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object actuator = constructor.newInstance();
        Method queue = type.getDeclaredMethod("queue", String.class, String.class, String.class);
        queue.setAccessible(true);
        return (String) queue.invoke(actuator, conversationId, prompt, "");
    }

    // ---- argument helpers ------------------------------------------------------------------------------------------

    private static String string(JSONObject spec, String key) {
        Object v = spec.opt(key);
        if (!(v instanceof String s) || s.isEmpty() || s.length() > 64 * 1024) throw new IllegalArgumentException(INVALID);
        return s;
    }

    private static long wait(JSONObject spec) {
        if (!spec.has("waitMs")) return 0;
        return whole(spec.opt("waitMs"), MAX_INSERT_WAIT_MS);
    }

    private static long whole(Object v, long max) {
        if (!(v instanceof Integer || v instanceof Long)) throw new IllegalArgumentException(INVALID);
        long n = ((Number) v).longValue();
        if (n < 0 || n > max) throw new IllegalArgumentException(INVALID);
        return n;
    }

    private static String clip(String value, int max) {
        if (value.codePointCount(0, value.length()) <= max) return value;
        return value.substring(0, value.offsetByCodePoints(0, max));
    }
}
