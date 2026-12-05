package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro work-item board, heartbeat rules and their RPC surface on a fixed clock. */
public final class HaiproWorkItemsTest {
    private static int checks;
    static final String A = "aaaaaaaa-0000-4000-8000-000000000001", B = "bbbbbbbb-0000-4000-8000-000000000002";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved; boolean fail;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) throws Exception { if (fail) throw new java.io.IOException("disk full"); saved = new JSONObject(state.toString()); }
    }

    static WorkItemStore store(ProactiveEventBus.Persistence persistence) throws Exception { return new WorkItemStore(persistence, clock::get); }
    static JSONObject add(WorkItemStore store, String title, int priority) throws Exception {
        return store.add(new JSONObject().put("title", title).put("nextStep", "step for " + title).put("priority", priority));
    }
    static void tick(long ms) { clock.addAndGet(ms); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-workitems").toFile();
        try {
            persistence(root);
            transitions();
            heartbeatSilence();
            heartbeatPick();
            heartbeatStall();
            heartbeatCron();
            controlSurface();
        } finally {
            deleteTree(root);
        }
        System.out.println("HaiproWorkItemsTest passed (" + checks + " checks)");
    }

    static void persistence(File root) throws Exception {
        File dir = new File(root, "board");
        WorkItemStore first = store(new HaiproStateFile(dir, "workitems", WorkItemStore.VERSION));
        JSONObject item = first.add(new JSONObject().put("title", "Renew passport").put("nextStep", "Book an appointment")
                .put("priority", 5).put("notes", new JSONArray().put("Expires in March")));
        check(item.getString("id").equals("wi_1") && item.getString("status").equals("active") && item.getInt("stallCount") == 0, "New item defaults");
        first.update(new JSONObject().put("id", "wi_1").put("status", "waiting_user").put("note", "Need the user's photo"));
        File file = new File(dir, "workitems.json");
        check(file.isFile() && !new File(dir, "workitems.json.tmp").exists(), "Atomic rename leaves no temporary file");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())).equals("rw-------"), "Board file is owner-only");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())).equals("rwx------"), "Board directory is owner-only");
        // A broker restart resumes the committed board, including the sequence.
        WorkItemStore second = store(new HaiproStateFile(dir, "workitems", WorkItemStore.VERSION));
        JSONObject restored = second.get("wi_1");
        check(restored.getString("status").equals("waiting_user") && restored.getJSONArray("notes").length() == 2, "Restart restores status and notes");
        check(second.add(new JSONObject().put("title", "Second")).getString("id").equals("wi_2"), "Restart keeps the ID sequence");
        // A damaged file is preserved and the board starts empty instead of failing the broker.
        Files.write(file.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        WorkItemStore recovered = store(new HaiproStateFile(dir, "workitems", WorkItemStore.VERSION));
        check(recovered.list(null).length() == 0, "Damaged board starts empty");
        String[] preserved = dir.list((d, name) -> name.startsWith("workitems.invalid-"));
        check(preserved != null && preserved.length == 1, "Damaged board preserved beside the store");
        // A failed save leaves the previous board in force.
        Memory memory = new Memory();
        WorkItemStore guarded = store(memory);
        add(guarded, "Kept", 0);
        memory.fail = true;
        try { add(guarded, "Lost", 0); throw new AssertionError("Save failure must surface"); }
        catch (java.io.IOException expected) { check(true, "Save failure surfaces"); }
        check(guarded.list(null).length() == 1, "Failed save is not published");
    }

    static void transitions() throws Exception {
        WorkItemStore store = store(new Memory());
        JSONObject item = add(store, "Plan trip", 1);
        long created = item.getLong("lastProgressAt");
        tick(60_000);
        // Changing only the priority or title is not progress; a new next step is.
        JSONObject retitled = store.update(new JSONObject().put("id", "wi_1").put("title", "Plan the trip").put("priority", 3));
        check(retitled.getLong("lastProgressAt") == created && retitled.getLong("updatedAt") > created, "Title and priority are not progress");
        JSONObject stepped = store.update(new JSONObject().put("id", "wi_1").put("nextStep", "Compare flights"));
        check(stepped.getLong("lastProgressAt") == clock.get() && stepped.getInt("stallCount") == 0, "New next step is progress");
        store.update(new JSONObject().put("id", "wi_1").put("status", "blocked"));
        store.update(new JSONObject().put("id", "wi_1").put("status", "active").put("delegateRef", "subagent:42"));
        check(store.get("wi_1").getString("delegateRef").equals("subagent:42"), "Delegate attached");
        tick(1000);
        JSONArray closed = store.closeDelegate("subagent:42", "completed", "Found three options");
        check(closed.length() == 1 && store.get("wi_1").getString("delegateRef").isEmpty(), "Delegate closed on terminal outcome");
        JSONArray notes = store.get("wi_1").getJSONArray("notes");
        check(notes.getJSONObject(notes.length() - 1).getString("text").contains("Found three options"), "Delegate outcome recorded as a note");
        JSONObject done = store.done(new JSONObject().put("id", "wi_1").put("note", "Booked"));
        check(done.getString("status").equals("done") && done.getLong("doneAt") == clock.get(), "Done records the time");
        check(store.done(new JSONObject().put("id", "wi_1")).getBoolean("alreadyDone"), "Done is idempotent");
        check(store.counts().getInt("done") == 1 && store.counts().getInt("active") == 0, "Counts per status");
        check(store.list("done").length() == 1 && store.list("active").length() == 0, "List filters by status");
        // Validation.
        rejects("WORKITEM_TITLE_REQUIRED", () -> store.add(new JSONObject().put("title", "  ")));
        rejects("WORKITEM_STATUS_INVALID", () -> store.add(new JSONObject().put("title", "x").put("status", "done")));
        rejects("WORKITEM_STATUS_INVALID", () -> store.update(new JSONObject().put("id", "wi_1").put("status", "paused")));
        rejects("WORKITEM_USE_DONE", () -> store.update(new JSONObject().put("id", add(store, "y", 0).getString("id")).put("status", "done")));
        rejects("WORKITEM_NOT_FOUND", () -> store.update(new JSONObject().put("id", "wi_999").put("note", "x")));
        rejects("WORKITEM_ID_INVALID", () -> store.get("../etc"));
        rejects("WORKITEM_PRIORITY_INVALID", () -> store.add(new JSONObject().put("title", "x").put("priority", 1000)));
        rejects("WORKITEM_DELEGATE_INVALID", () -> store.add(new JSONObject().put("title", "x").put("delegateRef", "has space")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.add(new JSONObject().put("title", "x").put("owner", "someone")));
        rejects("WORKITEM_STALE", () -> store.update(new JSONObject().put("id", "wi_2").put("note", "x").put("expectedUpdatedAt", 1)));
    }

    static void heartbeatSilence() throws Exception {
        WorkItemStore store = store(new Memory());
        HeartbeatEvaluator heartbeat = new HeartbeatEvaluator(store, ZONE);
        check(heartbeat.evaluate("manual", false).getString("action").equals("idle"), "Empty board is idle");
        add(store, "Active work", 9);
        store.add(new JSONObject().put("title", "Delegated").put("delegateRef", "remote:mac-mini/rt_1"));
        JSONObject skipped = heartbeat.evaluate("manual", false);
        check(skipped.getString("action").equals("skip") && skipped.getString("reason").equals("delegate_open"), "Open delegate silences the round");
        check(!skipped.has("payload") && store.get("wi_1").getLong("lastNudgedAt") == 0, "Silent round nudges nothing");
        store.closeDelegate("remote:mac-mini/rt_1", "completed", "");
        store.add(new JSONObject().put("title", "Ask user").put("status", "waiting_user"));
        JSONObject waiting = heartbeat.evaluate("manual", false);
        check(waiting.getString("action").equals("skip") && waiting.getString("reason").equals("waiting_user")
                && waiting.getJSONArray("waitingUser").getString(0).equals("wi_3"), "Waiting-user item silences the round");
        store.done(new JSONObject().put("id", "wi_3"));
        check(heartbeat.evaluate("manual", false).getString("action").equals("advance"), "Rounds resume once nobody is waited for");
    }

    static void heartbeatPick() throws Exception {
        WorkItemStore store = store(new Memory());
        HeartbeatEvaluator heartbeat = new HeartbeatEvaluator(store, ZONE);
        add(store, "Low", 1);
        tick(1000);
        add(store, "High newer", 7);
        tick(1000);
        add(store, "High older", 7);
        store.update(new JSONObject().put("id", "wi_3").put("progress", true));
        store.add(new JSONObject().put("title", "Blocked high").put("status", "blocked").put("priority", 100));
        // Highest priority wins; among equals the item that waited longest for progress.
        JSONObject dry = heartbeat.evaluate("manual", true);
        check(dry.getBoolean("dryRun") && dry.getJSONObject("item").getString("id").equals("wi_2"), "Dry run picks the highest-priority, longest-waiting item");
        check(store.get("wi_2").getLong("lastNudgedAt") == 0 && store.snapshot().getJSONObject("heartbeat").optLong("round") == 0, "Dry run commits nothing");
        JSONObject round = heartbeat.evaluate("manual", false);
        JSONObject payload = round.getJSONObject("payload");
        check(round.getString("action").equals("advance") && payload.getString("kind").equals("advance") && payload.getString("itemId").equals("wi_2")
                && payload.getString("nextStep").equals("step for High newer") && !payload.getBoolean("needsUser"), "Advance payload names the item and next step");
        check(heartbeat.status().getJSONObject("lastResult").getString("itemId").equals("wi_2"), "Status reports the last round");
    }

    static void heartbeatStall() throws Exception {
        WorkItemStore store = store(new Memory());
        HeartbeatEvaluator heartbeat = new HeartbeatEvaluator(store, ZONE);
        add(store, "Stubborn", 5);
        add(store, "Next in line", 1);
        String[] reasons = new String[4];
        int[] stalls = new int[4];
        for (int i = 0; i < 4; i++) {
            tick(60_000);
            JSONObject round = heartbeat.evaluate("manual", false);
            reasons[i] = round.getString("action") + "/" + round.getString("reason");
            stalls[i] = round.getJSONObject("item").getInt("stallCount");
            check(round.getJSONObject("item").getString("id").equals("wi_1"), "Same item picked each round");
        }
        check(reasons[0].equals("advance/highest_priority") && stalls[0] == 0, "First nudge");
        check(reasons[1].equals("advance/retry_after_stall") && stalls[1] == 1, "First stalled round");
        check(reasons[2].equals("advance/retry_after_stall") && stalls[2] == 2, "Second stalled round");
        check(reasons[3].equals("blocked/stalled") && stalls[3] == 3, "Third stalled round blocks the item");
        JSONObject blocked = store.get("wi_1");
        check(blocked.getString("status").equals("blocked") && blocked.getLong("blockedAt") == clock.get(), "Item marked blocked");
        tick(60_000);
        check(heartbeat.evaluate("manual", false).getJSONObject("item").getString("id").equals("wi_2"), "A blocked item is no longer picked");
        // Real progress between rounds resets the counter.
        tick(60_000);
        store.update(new JSONObject().put("id", "wi_2").put("note", "Called the shop"));
        tick(60_000);
        JSONObject after = heartbeat.evaluate("manual", false);
        check(after.getString("reason").equals("highest_priority") && after.getJSONObject("item").getInt("stallCount") == 0, "Progress resets the stall counter");
        // The blocked attention payload asks for the user.
        WorkItemStore quick = store(new Memory());
        HeartbeatEvaluator strict = new HeartbeatEvaluator(quick, ZONE);
        strict.configure(new JSONObject().put("stallLimit", 1));
        add(quick, "Fast block", 0);
        tick(1000);
        strict.evaluate("manual", false);
        tick(1000);
        JSONObject attention = strict.evaluate("manual", false);
        check(attention.getString("action").equals("blocked") && attention.getJSONObject("payload").getBoolean("needsUser")
                && attention.getJSONObject("payload").getInt("stallLimit") == 1, "Custom stall limit and attention payload");
        rejects("HEARTBEAT_STALL_LIMIT_INVALID", () -> strict.configure(new JSONObject().put("stallLimit", 0)));
    }

    static void heartbeatCron() throws Exception {
        WorkItemStore store = store(new Memory());
        HeartbeatEvaluator heartbeat = new HeartbeatEvaluator(store, ZONE);
        add(store, "Cron item", 0);
        rejects("HEARTBEAT_CRON_REQUIRED", () -> heartbeat.configure(new JSONObject().put("enabled", true)));
        rejects("EVENT_CRON_INVALID", () -> heartbeat.configure(new JSONObject().put("cron", new JSONObject().put("expr", "every hour"))));
        JSONObject configured = heartbeat.configure(new JSONObject().put("enabled", true)
                .put("cron", new JSONObject().put("expr", "*/30 * * * *").put("timeZone", "Asia/Shanghai")));
        long nextFire = configured.getJSONObject("cron").getLong("nextFireAt");
        check(nextFire > clock.get() && nextFire - clock.get() <= 30 * 60_000L, "Next fire within the cron period");
        check(heartbeat.tick() == null, "Nothing due before the schedule");
        clock.set(nextFire + 1000);
        JSONObject round = heartbeat.tick();
        check(round != null && round.getString("trigger").equals("cron") && round.getString("action").equals("advance"), "Due cron round evaluates");
        long following = store.snapshot().getJSONObject("heartbeat").getJSONObject("cron").getLong("nextFireAt");
        check(following > clock.get(), "Schedule advanced past now");
        check(heartbeat.tick() == null, "A round runs once per slot");
        // After a long outage the schedule runs once, not once per missed slot.
        clock.addAndGet(5 * 3_600_000L);
        check(heartbeat.tick() != null && heartbeat.tick() == null, "Missed slots collapse into one round");
        heartbeat.configure(new JSONObject().put("enabled", false));
        clock.addAndGet(3_600_000L);
        check(heartbeat.tick() == null, "Disabled schedule never fires");
    }

    static ProactiveEventBus bus() throws Exception { return new ProactiveEventBus(new Memory(), clock::get, ZONE); }

    static void controlSurface() throws Exception {
        ProactiveEventBus bus = bus();
        WorkItemStore store = store(new Memory());
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(), (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, store);
        RemoteNodeBridge.Publisher publisher = (source, fields) -> ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        HaiproControl control = new HaiproControl(store, new HeartbeatEvaluator(store, ZONE), remote, publisher);
        // The heartbeat is a user grant: agents cannot bind it, and nobody but the broker can publish it.
        rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> bus.setBinding(ProactiveEventBus.Caller.agent(B),
                new JSONObject().put("source", "heartbeat").put("matchKey", "*")));
        rejects("EVENT_SOURCE_RESERVED", () -> bus.publish(ProactiveEventBus.Producer.system(), "heartbeat", "advance", "x", new JSONObject()));
        rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSources.publish(bus, "org.agentos.assistant", "heartbeat",
                new JSONObject().put("kind", "advance").put("itemId", "wi_1").put("round", 1), clock.get()));
        bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("threadId", A).put("source", "heartbeat").put("matchKey", "*"));
        JSONObject added = control.control(new JSONObject().put("op", "haipro").put("action", "workitems/add").put("title", "Write report").put("nextStep", "Outline"));
        check(added.getJSONObject("item").getString("id").equals("wi_1"), "workitems/add");
        JSONObject listed = control.control(new JSONObject().put("action", "workitems/list"));
        check(listed.getJSONArray("items").length() == 1 && listed.getJSONObject("counts").getInt("active") == 1, "workitems/list");
        control.control(new JSONObject().put("action", "workitems/update").put("id", "wi_1").put("priority", 4));
        check(control.control(new JSONObject().put("action", "workitems/get").put("id", "wi_1")).getJSONObject("item").getInt("priority") == 4, "workitems/update");
        JSONObject status = control.control(new JSONObject().put("action", "heartbeat/status"));
        check(status.getJSONObject("preview").getString("action").equals("advance") && status.getLong("round") == 0, "heartbeat/status previews without committing");
        JSONObject round = control.control(new JSONObject().put("action", "heartbeat/evaluate"));
        check(round.getJSONObject("event").getInt("deliveries") == 1, "Advance round delivered through the event bus");
        JSONObject logged = bus.log(10, true).getJSONObject(0);
        check(logged.getString("source").equals("heartbeat") && logged.getString("matchKey").equals("advance"), "Bus event keyed by round kind");
        // Same round published twice is deduplicated by the bus.
        JSONObject again = ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, "heartbeat", round.getJSONObject("payload"), clock.get());
        check(again.getBoolean("duplicate"), "Heartbeat event deduplicated by round and item");
        check(control.control(new JSONObject().put("action", "heartbeat/evaluate").put("dryRun", true)).getBoolean("dryRun"), "heartbeat/evaluate dryRun");
        control.control(new JSONObject().put("action", "workitems/done").put("id", "wi_1"));
        check(control.control(new JSONObject().put("action", "heartbeat/evaluate")).getString("action").equals("idle"), "No events when idle");
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "workitems/delete")));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "workitems/list").put("threadId", A)));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "heartbeat/evaluate").put("force", true)));
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
