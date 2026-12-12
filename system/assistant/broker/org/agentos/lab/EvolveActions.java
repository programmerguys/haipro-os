// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code evolve/*} (spec §4.5, §4.6): the evolve ledger as a {@code haipro} action family.
 *
 * <table>
 *   <tr><td>{@code evolve/status}</td><td>—</td><td>HEAD, refs, read-only reason, per-lane availability and drift</td></tr>
 *   <tr><td>{@code evolve/log}</td><td>{@code limit?}</td><td>commits newest first: seq, time, actor, kind, message, outcome</td></tr>
 *   <tr><td>{@code evolve/show}</td><td>{@code commit}</td><td>one commit with each change's before / after content</td></tr>
 *   <tr><td>{@code evolve/commit}</td><td>{@code message, changes:[{lane, unit, content | path}], waitMs?, actor?}</td><td>materialize all-or-nothing</td></tr>
 *   <tr><td>{@code evolve/undo}</td><td>{@code n?} (1)</td><td>a new commit whose state is the one before the last n changes</td></tr>
 *   <tr><td>{@code evolve/checkout}</td><td>{@code commit}</td><td>a new commit whose state is that commit's</td></tr>
 *   <tr><td>{@code evolve/clean}</td><td>—</td><td>checkout {@code refs/clean}</td></tr>
 *   <tr><td>{@code evolve/diff}</td><td>{@code a, b?} (HEAD)</td><td>unit-level differences between two commits' states</td></tr>
 * </table>
 *
 * <p>Commit refs accept a full id, a 7+ digit prefix, {@code HEAD}, {@code HEAD~n}, {@code clean}, {@code good} or a
 * sequence number. A change's {@code content} is a policy table (object or JSON text), a module source (text), a
 * rule bundle (object or JSON text), or null for "back to built in / golden"; {@code path} names a file on the phone
 * instead (required for a shell APK).
 *
 * <p>Three ways in that do not need the chat UI (spec §4.6): the native rescue tile
 * ({@code EvolveRescueTileService}: tap = undo, long-press = clean) drops {@code req-<id>.json} into TakuAgent's own
 * {@code files/evolve_rescue/} and reads {@code res-<id>.json} back; adb drops {@code {id, action, spec}} files into
 * {@code <ledger>/inbox/} and reads {@code <ledger>/outbox/<id>.json} ({@code haipro live evolve}); and the boot
 * guard's {@code /data/haipro/shell/evolve-clean-requested} marker (three failed boots) makes the next broker start run
 * {@code evolve/clean}. The tile's and adb's directories are polled twice a second, each on its own daemon thread.
 *
 * <p>Every mutation runs under the ledger lock, reconciles first (so an undo after an auto-revert walks from the
 * truth), and reconciles again after materializing. The constructor only starts the boot thread; until the ledger is
 * open (normally well under a second) calls wait for it, up to 15 s, then answer {@code EVOLVE_LEDGER_STARTING}.
 */
final class EvolveActions implements LiveOsFamilies.Family {
    static final String DEFAULT_ROOT = "/data/haipro/evolve";
    static final String DEFAULT_RESCUE = "/data/user/0/org.agentos.agent/files/evolve_rescue";
    static final String DEFAULT_SHELL_ROOT = "/data/haipro/shell";
    static final String CLEAN_MARKER = "evolve-clean-requested";
    static final long DEFAULT_WAIT_MS = 5000, MAX_WAIT_MS = 120_000;
    static final long RESCUE_TTL_MS = 60_000, RESCUE_KEEP_MS = 10 * 60_000;
    static final String RESCUE_REQUEST = "req-", RESCUE_RESULT = "res-";
    static final int MAX_CHANGES = 64, MAX_SHOW_BYTES = 16 * 1024, OUTBOX_KEEP = 64;
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9._:@-]{1,64}");

    /** Wiring, so host tests can stand in lanes, directories and a clock. */
    static final class Setup {
        File root, haipro, rescue, shellRoot;
        Map<String, EvolveLane> lanes;
        ShellLaneActions shell;
        LongSupplier clock = System::currentTimeMillis;
        long pollMs = 500;
        boolean background = true;
    }

    final EvolveLedger ledger;
    final Map<String, EvolveLane> lanes;
    final EvolveMaterializer materializer;
    final EvolveReconciler reconciler;
    final File rescueDir, inboxDir, outboxDir, shellRoot;
    final ShellLaneActions shell;
    final LongSupplier clock;
    final long pollMs;
    private final CountDownLatch opened = new CountDownLatch(1);
    private volatile boolean stopped;

    /** The broker's constructor ({@link LiveOsFamilies} loads this class by name). */
    EvolveActions(File haiproDirectory) { this(production(haiproDirectory)); }

    EvolveActions(Setup setup) {
        this.clock = setup.clock;
        this.ledger = new EvolveLedger(setup.root, clock);
        this.lanes = setup.lanes;
        this.materializer = new EvolveMaterializer(lanes);
        this.reconciler = new EvolveReconciler(ledger, lanes);
        this.rescueDir = setup.rescue;
        this.inboxDir = new File(setup.root, "inbox");
        this.outboxDir = new File(setup.root, "outbox");
        this.shellRoot = setup.shellRoot;
        this.shell = setup.shell;
        this.pollMs = setup.pollMs;
        if (setup.background) {
            Thread boot = new Thread(this::bootAndPoll, "haipro-evolve");
            boot.setDaemon(true);
            boot.start();
        }
    }

    static Setup production(File haiproDirectory) {
        Setup setup = new Setup();
        setup.root = new File(System.getProperty("haipro.evolve.dir", DEFAULT_ROOT));
        setup.haipro = haiproDirectory;
        setup.rescue = new File(System.getProperty("haipro.evolve.rescue", DEFAULT_RESCUE));
        setup.shellRoot = new File(System.getProperty("haipro.shell.root", DEFAULT_SHELL_ROOT));
        ShellLaneActions.Guard guard = ShellLaneActions.Guard.binary(new File(System.getProperty("haipro.shell.guard", ShellLaneActions.DEFAULT_GUARD)));
        setup.shell = new ShellLaneActions(guard);
        EvolveObjects objects = new EvolveObjects(new File(setup.root, "objects"));
        Map<String, EvolveLane> lanes = new LinkedHashMap<>();
        lanes.put(EvolveLane.RULES, new EvolveLane.RulesLane(new File(haiproDirectory, "bundles"), objects, EvolveLane.live(EvolveLane.RULES)));
        lanes.put(EvolveLane.POLICY, new EvolveLane.PolicyLane(objects, EvolveLane.live(EvolveLane.POLICY)));
        lanes.put(EvolveLane.OVERLAY, new EvolveLane.OverlayLane(objects, EvolveLane.live(EvolveLane.OVERLAY)));
        lanes.put(EvolveLane.SHELL, new EvolveLane.ShellLane(objects, guard));
        setup.lanes = lanes;
        return setup;
    }

    // ------------------------------------------------------------------ boot

    /**
     * Boot, then two pollers on their own threads: a long adb request (a 15 s shell cut) must not keep the tile's
     * request unclaimed past the tile's 3 s "is anyone there" window.
     */
    private void bootAndPoll() {
        boot();
        Thread inbox = new Thread(() -> poll(this::serveInbox), "haipro-evolve-inbox");
        inbox.setDaemon(true);
        inbox.start();
        Thread recovery = new Thread(() -> poll(this::recoverPending), "haipro-evolve-recovery");
        recovery.setDaemon(true);
        recovery.start();
        poll(this::serveTile);
    }

    private interface Pass { void run() throws Exception; }

    private void poll(Pass pass) {
        while (!stopped) {
            try { Thread.sleep(pollMs); } catch (InterruptedException stop) { return; }
            try { pass.run(); } catch (Exception failed) { System.err.println("HaiPro evolve poll: " + failed); }
        }
    }

    /** Opens the ledger, honours the boot guard's clean marker, reconciles. Never throws. */
    void boot() {
        ledger.lock.lock();
        try {
            ledger.open(this::genesisState);
            if (ledger.readOnly()) System.err.println("HaiPro evolve ledger read-only: " + ledger.readOnlyReason());
            File marker = shellRoot == null ? null : new File(shellRoot, CLEAN_MARKER);
            if (marker != null && marker.exists()) {
                // Rescue wins over resuming a pre-crash operation. A pending clean is already checkpointed.
                JSONObject done = clean("boot-guard", "three boots did not finish: back to clean");
                ledger.journal(new JSONObject().put("op", "boot-clean").put("result", done));
                marker.delete();
            } else recoverPending();
            reconciler.reconcile("boot");
        } catch (Exception failed) {
            System.err.println("HaiPro evolve boot recovery: " + failed);
        } finally {
            ledger.lock.unlock();
            opened.countDown();
        }
    }

    /** Called by a background poller, and by host tests without a background thread. */
    void recoverPending() throws Exception {
        if (ledger.readOnly() || !ledger.pending() || !ledger.lock.tryLock()) return;
        try {
            JSONObject tx = ledger.intent();
            if (tx == null) return;
            if (tx.optBoolean("cleanRequested")) {
                clean(tx.getString("cleanActor"), "finish the requested clean");
                return;
            }
            if (!ledger.head().equals(tx.getString("parent"))) {
                // Crash after HEAD was published and before the intent was removed.
                if (!tx.getString("operationId").equals(ledger.headCommit().optString("operationId")))
                    throw new IllegalStateException("EVOLVE_PENDING_STALE");
                ledger.clearIntent();
                return;
            }
            drive(tx);
        } finally { ledger.lock.unlock(); }
    }

    private void resolveBeforeWrite() throws Exception {
        recoverPending();
        if (ledger.pending()) throw new IllegalStateException("EVOLVE_PENDING");
    }

    /** The clean state: every table built in, no overlay, every shell golden; rule bundles as they are at birth. */
    JSONObject genesisState() throws Exception {
        JSONObject state = EvolveLedger.normalize(null);
        EvolveLane rules = lanes.get(EvolveLane.RULES);
        if (rules != null) {
            try { state.put(EvolveLane.RULES, rules.current()); } catch (Exception unreadable) { /* none */ }
        }
        EvolveLane overlay = lanes.get(EvolveLane.OVERLAY);
        if (overlay != null) {
            try { state.getJSONObject(EvolveLane.OVERLAY).put("baseBuildId", overlay.current().opt("baseBuildId")); } catch (Exception unreadable) { /* null */ }
        }
        JSONObject shells = new JSONObject().put("systemui", JSONObject.NULL).put("launcher", JSONObject.NULL);
        EvolveLane shellLane = lanes.get(EvolveLane.SHELL);
        if (shellLane != null) {
            try {
                for (Iterator<String> it = shellLane.current().keys(); it.hasNext(); ) shells.put(it.next(), JSONObject.NULL);
            } catch (Exception unreadable) { /* defaults */ }
        }
        return state.put(EvolveLane.SHELL, shells);
    }

    void stop() { stopped = true; }

    private void awaitOpen() throws Exception {
        if (!opened.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("EVOLVE_LEDGER_STARTING");
    }

    // ------------------------------------------------------------------ actions

    @Override
    public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
        awaitOpen();
        JSONObject request = spec == null ? new JSONObject() : spec;
        String actor = actor(request, caller);
        switch (action) {
            case "evolve/status": return status();
            case "evolve/log": return log(request.optInt("limit", 20));
            case "evolve/show": return show(request.optString("commit", "HEAD"));
            case "evolve/diff": return diff(request.optString("a", ""), request.optString("b", "HEAD"));
            case "evolve/commit": return commit(request, actor);
            case "evolve/undo": return undo(request.optInt("n", 1), actor, waitMs(request));
            case "evolve/checkout": return checkout(request.optString("commit", ""), actor, waitMs(request));
            case "evolve/clean": return clean(actor, "back to clean");
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private static String actor(JSONObject request, String caller) {
        String given = request.optString("actor", "");
        if (!given.isEmpty()) {
            if (!ACTOR.matcher(given).matches()) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:actor");
            return given;
        }
        if (caller == null || caller.isEmpty()) return "unknown";
        String id = caller.length() > 8 ? caller.substring(0, 8) : caller;
        return ACTOR.matcher("agent:" + id).matches() ? "agent:" + id : "agent";
    }

    private static long waitMs(JSONObject request) {
        long wait = request.optLong("waitMs", DEFAULT_WAIT_MS);
        return Math.max(0, Math.min(MAX_WAIT_MS, wait));
    }

    JSONObject status() throws Exception {
        JSONObject out = new JSONObject().put("readonly", ledger.readOnly());
        if (ledger.readOnly()) out.put("readonlyReason", ledger.readOnlyReason());
        out.put("clean", nullable(ledger.refOrNull("clean"))).put("good", nullable(ledger.refOrNull("good")));
        if (ledger.head() == null) return out.put("head", JSONObject.NULL);
        JSONObject tx = ledger.intent();
        if (tx != null) {
            out.put("pending", new JSONObject().put("operationId", tx.getString("operationId"))
                    .put("kind", tx.getString("kind")).put("health", tx.optJSONObject("health"))
                    .put("cleanRequested", tx.optBoolean("cleanRequested")));
        }
        JSONObject head = ledger.headCommit();
        JSONObject report = reconciler.compare(head.getJSONObject("state"));
        out.put("head", head.getString("id")).put("seq", head.optLong("seq")).put("message", head.optString("message"))
                .put("inSync", tx == null && report.getBoolean("inSync")).put("lanes", report.getJSONObject("lanes"))
                .put("state", summary(head.getJSONObject("state")));
        return out;
    }

    /** Per lane: how many units differ from clean, and their names (no blob ids). */
    private JSONObject summary(JSONObject state) throws Exception {
        JSONObject out = new JSONObject();
        for (String lane : EvolveLane.ORDER) {
            JSONObject units = EvolveLane.units(lane, EvolveLane.builtinAsNull(lanes.get(lane), state.optJSONObject(lane)));
            JSONArray names = new JSONArray();
            for (Iterator<String> it = units.keys(); it.hasNext(); ) {
                String unit = it.next();
                if (EvolveLane.value(units, unit) != null) names.put(unit);
            }
            out.put(lane, names);
        }
        return out;
    }

    JSONObject log(int limit) throws Exception {
        if (ledger.head() == null) throw new IllegalStateException(EvolveLedger.READONLY + ":" + ledger.readOnlyReason());
        int n = Math.max(1, Math.min(200, limit));
        JSONArray rows = new JSONArray();
        for (JSONObject commit : ledger.log(n)) {
            if (commit.has("truncated")) { rows.put(commit); continue; }
            Set<String> touched = new java.util.TreeSet<>();
            JSONArray changes = commit.optJSONArray("changes");
            for (int i = 0; changes != null && i < changes.length(); i++) touched.add(changes.getJSONObject(i).optString("lane"));
            JSONObject row = new JSONObject().put("id", commit.getString("id")).put("seq", commit.optLong("seq"))
                    .put("atMs", commit.optLong("atMs")).put("actor", commit.optString("actor")).put("kind", commit.optString("kind"))
                    .put("operationId", commit.opt("operationId"))
                    .put("message", commit.optString("message")).put("outcome", commit.optString("outcome"))
                    .put("changes", changes == null ? 0 : changes.length()).put("lanes", new JSONArray(touched));
            rows.put(row);
        }
        return new JSONObject().put("head", ledger.head()).put("commits", rows);
    }

    JSONObject show(String ref) throws Exception {
        JSONObject commit = ledger.commit(ledger.resolve(ref));
        JSONArray changes = commit.optJSONArray("changes");
        JSONArray detailed = new JSONArray();
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject change = new JSONObject(changes.getJSONObject(i).toString());
            String lane = change.optString("lane");
            change.put("beforeContent", content(lane, change.opt("before"))).put("afterContent", content(lane, change.opt("after")));
            detailed.put(change);
        }
        return commit.put("changes", detailed);
    }

    /** A blob's content for display: text up to 16 KB, else size only. */
    private Object content(String lane, Object value) throws Exception {
        if (!(value instanceof String id) || !EvolveObjects.isId(id)) return JSONObject.NULL;
        JSONObject out = new JSONObject().put("size", ledger.objects.size(id));
        if (EvolveLane.SHELL.equals(lane)) return out.put("kind", "apk");
        if (!ledger.objects.has(id)) return out.put("missing", true);
        try {
            byte[] bytes = ledger.objects.get(id);
            if (bytes.length > MAX_SHOW_BYTES) return out.put("text", new String(bytes, 0, MAX_SHOW_BYTES, StandardCharsets.UTF_8)).put("truncated", true);
            return out.put("text", new String(bytes, StandardCharsets.UTF_8));
        } catch (java.io.IOException damaged) {
            return out.put("error", EvolveLane.codeOf(damaged, EvolveObjects.CORRUPT));
        }
    }

    JSONObject diff(String a, String b) throws Exception {
        if (a.isEmpty()) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:a");
        JSONObject left = ledger.commit(ledger.resolve(a)), right = ledger.commit(ledger.resolve(b));
        JSONArray changes = EvolveLedger.changes(left.getJSONObject("state"), right.getJSONObject("state"));
        return new JSONObject().put("a", left.getString("id")).put("b", right.getString("id")).put("same", changes.length() == 0).put("changes", changes);
    }

    // ------------------------------------------------------------------ mutations

    JSONObject commit(JSONObject request, String actor) throws Exception {
        String message = request.optString("message", "").trim();
        if (message.isEmpty() || message.length() > 500) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:message");
        JSONArray changes = request.optJSONArray("changes");
        if (changes == null || changes.length() == 0 || changes.length() > MAX_CHANGES) throw new IllegalArgumentException("EVOLVE_ARGS_INVALID:changes");
        requireWritable();
        // Store every content first (outside the lock: hashing an APK can take a second).
        Map<String, Map<String, Object>> values = new LinkedHashMap<>();
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            if (change == null) throw new IllegalArgumentException("EVOLVE_CHANGE_INVALID:" + i);
            String lane = change.optString("lane", "");
            if (!EvolveLane.ORDER.contains(lane)) throw new IllegalArgumentException("EVOLVE_CHANGE_INVALID:" + i + ":lane");
            String unit = normalizeUnit(lane, change.optString("unit", ""));
            if (!EvolveLane.validUnit(lane, unit)) throw new IllegalArgumentException("EVOLVE_CHANGE_INVALID:" + i + ":unit");
            Map<String, Object> laneValues = values.computeIfAbsent(lane, k -> new LinkedHashMap<>());
            if (laneValues.containsKey(unit)) throw new IllegalArgumentException("EVOLVE_CHANGE_INVALID:" + i + ":duplicate");
            laneValues.put(unit, store(lane, unit, change, i));
        }
        ledger.lock.lock();
        try {
            requireWritable();
            resolveBeforeWrite();
            reconciler.reconcile("pre-commit");
            JSONObject from = ledger.headCommit().getJSONObject("state");
            JSONObject to = EvolveLedger.normalize(from);
            for (Map.Entry<String, Map<String, Object>> lane : values.entrySet()) {
                JSONObject units = new JSONObject(EvolveLane.units(lane.getKey(), to.getJSONObject(lane.getKey())).toString());
                for (Map.Entry<String, Object> unit : lane.getValue().entrySet()) units.put(unit.getKey(), unit.getValue());
                to.put(lane.getKey(), EvolveLane.withUnits(lane.getKey(), to.getJSONObject(lane.getKey()), units));
            }
            if (values.containsKey(EvolveLane.OVERLAY)) refreshBase(to);
            return transition("commit", actor, message, from, to, null, EvolveMaterializer.Mode.ATOMIC, waitMs(request));
        } finally {
            ledger.lock.unlock();
        }
    }

    JSONObject undo(int n, String actor, long waitMs) throws Exception {
        requireWritable();
        ledger.lock.lock();
        try {
            requireWritable();
            resolveBeforeWrite();
            reconciler.reconcile("pre-undo");
            String target = ledger.undoTarget(n);
            JSONObject from = ledger.headCommit().getJSONObject("state");
            JSONObject to = ledger.commit(target).getJSONObject("state");
            String message = n == 1 ? "undo the last change" : "undo the last " + n + " changes";
            return transition("undo", actor, message, from, to, target, EvolveMaterializer.Mode.BEST_EFFORT, waitMs);
        } finally {
            ledger.lock.unlock();
        }
    }

    JSONObject checkout(String ref, String actor, long waitMs) throws Exception {
        requireWritable();
        ledger.lock.lock();
        try {
            requireWritable();
            resolveBeforeWrite();
            reconciler.reconcile("pre-checkout");
            String target = ledger.resolve(ref);
            JSONObject to = ledger.commit(target);
            JSONObject from = ledger.headCommit().getJSONObject("state");
            return transition("checkout", actor, "checkout seq " + to.optLong("seq") + ": " + to.optString("message"),
                    from, to.getJSONObject("state"), target, EvolveMaterializer.Mode.BEST_EFFORT, waitMs);
        } finally {
            ledger.lock.unlock();
        }
    }

    /**
     * Back to the clean state. Works on a read-only (damaged) ledger too: it then materializes the clean state it can
     * still read ({@code refs/clean}, else the built-in constant without the rules lane) and writes no commit.
     */
    JSONObject clean(String actor, String message) throws Exception {
        ledger.lock.lock();
        try {
            LiveOsFamilies.cleanCapabilities();
            if (ledger.readOnly()) {
                ledger.clearIntent();
                return cleanWithoutHistory();
            }
            JSONObject old;
            try { old = ledger.intent(); }
            catch (Exception corrupt) {
                // An explicit rescue may discard a damaged continuation, but no other writer may.
                ledger.journal(new JSONObject().put("op", "clean-corrupt-pending"));
                old = null;
                ledger.clearIntent();
            }
            if (old != null) {
                // A late answer can only allow a clean. It cannot authorize running later lanes of the old plan.
                if (!old.optBoolean("cleanRequested")) ledger.checkpoint(old.put("cleanRequested", true).put("cleanActor", actor));
                JSONObject health = old.getJSONObject("health");
                for (String id : EvolveLane.ORDER) {
                    JSONObject row = health.optJSONObject(id);
                    if (row == null) continue;
                    boolean back = row.has("compensation");
                    if (back) row = row.getJSONObject("compensation");
                    if (!"pending".equals(row.optString("status"))) continue;
                    EvolveLane lane = lanes.get(id);
                    JSONObject desired = old.getJSONObject(back ? "from" : "to").getJSONObject(id);
                    if (lane != null && lane.settle(desired, row).status == EvolveLane.Outcome.Status.PENDING)
                        return new JSONObject().put("outcome", "pending").put("code", "EVOLVE_CLEAN_PENDING")
                                .put("operationId", old.getString("operationId")).put("head", ledger.head());
                }
            } else reconciler.reconcile("pre-clean");
            String target = ledger.refOrNull("clean");
            JSONObject from = ledger.headCommit().getJSONObject("state");
            if (old != null) from = reconciler.compare(from).getJSONObject("actual");
            JSONObject to = ledger.commit(target).getJSONObject("state");
            if (old != null && EvolveLedger.sameState(from, to)) {
                ledger.clearIntent();
                reconciler.reconcile("clean");
            }
            return transition("clean", actor, message, from, to, target, EvolveMaterializer.Mode.BEST_EFFORT, DEFAULT_WAIT_MS);
        } finally {
            ledger.lock.unlock();
        }
    }

    private JSONObject cleanWithoutHistory() throws Exception {
        JSONObject to = null;
        String clean = ledger.refOrNull("clean");
        if (clean != null) {
            try { to = ledger.commit(clean).getJSONObject("state"); } catch (java.io.IOException damaged) { to = null; }
        }
        boolean keepRules = to == null;
        if (to == null) to = genesisState();
        JSONObject from = reconciler.compare(EvolveLedger.normalize(to)).getJSONObject("actual");
        if (keepRules) to.put(EvolveLane.RULES, from.getJSONObject(EvolveLane.RULES)); // no record of the original bundles: leave them
        EvolveMaterializer.Result result = materializer.materialize(from, to, EvolveMaterializer.Mode.BEST_EFFORT, DEFAULT_WAIT_MS);
        ledger.journal(new JSONObject().put("op", "clean-readonly").put("reason", ledger.readOnlyReason()).put("result", result.json()));
        return result.json().put("readonly", true).put("readonlyReason", ledger.readOnlyReason()).put("recorded", false);
    }

    private JSONObject transition(String kind, String actor, String message, JSONObject from, JSONObject to, String target,
                                  EvolveMaterializer.Mode mode, long waitMs) throws Exception {
        if (EvolveLedger.sameState(from, to)) {
            ledger.journal(new JSONObject().put("op", kind).put("actor", actor).put("outcome", "noop"));
            return new JSONObject().put("noop", true).put("outcome", "noop").put("head", ledger.head());
        }
        JSONObject tx = new JSONObject().put("operationId", UUID.randomUUID().toString()).put("parent", ledger.head())
                .put("kind", kind).put("actor", actor).put("message", message).put("from", from).put("to", to)
                .put("target", target).put("mode", mode.name()).put("waitMs", waitMs);
        return drive(tx);
    }

    private JSONObject drive(JSONObject tx) throws Exception {
        long started = System.nanoTime();
        String kind = tx.getString("kind"), actor = tx.getString("actor"), operation = tx.getString("operationId");
        JSONObject from = tx.getJSONObject("from"), to = tx.getJSONObject("to");
        EvolveMaterializer.Mode mode = EvolveMaterializer.Mode.valueOf(tx.getString("mode"));
        EvolveMaterializer.Result result;
        try {
            result = materializer.materialize(from, to, mode, tx.getLong("waitMs"), tx.optJSONObject("health"),
                    health -> ledger.checkpoint(tx.put("health", health)));
        } catch (IllegalStateException refused) {
            ledger.journal(new JSONObject().put("op", kind).put("actor", actor).put("outcome", "refused").put("code", refused.getMessage()));
            throw refused;
        }
        if ("pending".equals(result.outcome))
            return result.json().put("operationId", operation).put("head", ledger.head());
        if ("failed".equals(result.outcome) && EvolveLedger.sameState(result.state, from)) {
            ledger.clearIntent();
            ledger.journal(new JSONObject().put("op", kind).put("actor", actor).put("outcome", "failed").put("result", result.json()));
            throw new IllegalStateException(result.code != null ? result.code
                    : !result.unavailable.isEmpty() ? EvolveLane.UNAVAILABLE + ":" + String.join(",", result.unavailable) : "EVOLVE_APPLY_FAILED");
        }
        JSONObject fields = new JSONObject().put("kind", kind).put("actor", actor).put("message", tx.getString("message"))
                .put("operationId", operation).put("state", result.state).put("outcome", result.outcome).put("health", result.health);
        if (tx.has("target")) fields.put("target", tx.getString("target"));
        if (!"committed".equals(result.outcome)) {
            fields.put("attempted", EvolveLedger.normalize(to));
            if (result.code != null) fields.put("code", result.code);
        }
        JSONObject commit = ledger.append(fields);
        ledger.clearIntent();
        JSONObject adopted = null;
        try { adopted = reconciler.reconcile("post-" + kind); }
        catch (Exception unreadable) { System.err.println("HaiPro evolve reconcile: " + unreadable); }
        long micros = (System.nanoTime() - started) / 1000;
        ledger.journal(new JSONObject().put("op", kind).put("actor", actor).put("commit", commit.getString("id"))
                .put("outcome", result.outcome).put("micros", micros).put("lanes", new JSONArray(result.changed)));
        JSONObject out = result.json().put("commit", commit.getString("id")).put("seq", commit.getLong("seq")).put("operationId", operation)
                .put("changes", commit.getJSONArray("changes")).put("micros", micros).put("head", ledger.head());
        if (adopted != null) out.put("reconciled", new JSONObject().put("commit", adopted.getString("id")).put("actor", adopted.getString("actor")));
        return out;
    }

    private void requireWritable() {
        if (ledger.readOnly()) throw new IllegalStateException(EvolveLedger.READONLY + ":" + ledger.readOnlyReason());
    }

    private void refreshBase(JSONObject to) throws Exception {
        EvolveLane overlay = lanes.get(EvolveLane.OVERLAY);
        if (overlay == null) return;
        try {
            Object base = overlay.current().opt("baseBuildId");
            if (base instanceof String) to.getJSONObject(EvolveLane.OVERLAY).put("baseBuildId", base);
        } catch (Exception unreadable) { /* the materializer reports it */ }
    }

    static String normalizeUnit(String lane, String unit) {
        if (EvolveLane.RULES.equals(lane) && !unit.isEmpty() && !unit.endsWith(".json")) return unit + ".json";
        return unit;
    }

    /** Stores one change's content; returns its blob id, or {@link JSONObject#NULL} for built in / golden. */
    private Object store(String lane, String unit, JSONObject change, int index) throws Exception {
        String where = "EVOLVE_CHANGE_INVALID:" + index;
        if (change.has("path")) {
            String path = change.optString("path", "");
            File file = new File(path);
            if (!path.startsWith("/") || path.contains("/../") || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("EVOLVE_PATH_MISSING:" + path);
            }
            if (EvolveLane.SHELL.equals(lane)) return ledger.objects.putFile(file);
            if (file.length() > EvolveObjects.MAX_INLINE) throw new IllegalArgumentException(where + ":too-large");
            byte[] bytes = Files.readAllBytes(file.toPath());
            return storeContent(lane, unit, EvolveLane.OVERLAY.equals(lane) ? new String(bytes, StandardCharsets.UTF_8) : parseObject(bytes, where), where);
        }
        if (!change.has("content")) throw new IllegalArgumentException(where + ":content");
        Object content = change.get("content");
        if (content == JSONObject.NULL) return JSONObject.NULL;
        if (EvolveLane.SHELL.equals(lane)) throw new IllegalArgumentException(where + ":shell-needs-path");
        return storeContent(lane, unit, content, where);
    }

    private Object storeContent(String lane, String unit, Object content, String where) throws Exception {
        if (EvolveLane.OVERLAY.equals(lane)) {
            if (!(content instanceof String source) || source.isEmpty()) throw new IllegalArgumentException(where + ":source");
            byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > EvolveObjects.MAX_INLINE) throw new IllegalArgumentException(where + ":too-large");
            return ledger.objects.put(bytes);
        }
        JSONObject object = content instanceof JSONObject o ? o
                : content instanceof String text ? parseObject(text.getBytes(StandardCharsets.UTF_8), where) : null;
        if (object == null) throw new IllegalArgumentException(where + ":content");
        if (EvolveLane.POLICY.equals(lane)) {
            object = EvolveLane.PolicyLane.strip(object);
            if (object.has("id") && !unit.equals(object.optString("id"))) throw new IllegalArgumentException(where + ":id-mismatch");
        }
        String canonical = EvolveObjects.canonical(object);
        if (canonical.length() > EvolveObjects.MAX_INLINE) throw new IllegalArgumentException(where + ":too-large");
        return ledger.objects.put(canonical.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject parseObject(byte[] bytes, String where) {
        try { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (Exception notJson) { throw new IllegalArgumentException(where + ":json"); }
    }

    private static Object nullable(String value) { return value == null ? JSONObject.NULL : value; }

    // ------------------------------------------------------------------ rescue tile and adb inboxes

    /** One pass over the tile's and adb's inboxes. Never throws. */
    void pollOnce() {
        try { recoverPending(); } catch (Exception failed) { System.err.println("HaiPro evolve recovery: " + failed); }
        try { serveTile(); } catch (Exception failed) { System.err.println("HaiPro evolve rescue: " + failed); }
        try { serveInbox(); } catch (Exception failed) { System.err.println("HaiPro evolve inbox: " + failed); }
    }

    /**
     * The tile's protocol, in TakuAgent's own files dir (the app cannot reach the broker's socket; the broker, root,
     * can reach the app's dir). Every request has its own files, so two at once (a tap and a long-press, or two
     * long-presses) never overwrite or withdraw each other: {@code req-<id>.json} {@code {id, action: undo|clean,
     * atMs}} → claimed by renaming it to {@code .req-<id>.claimed} (so the tile, which deletes its own unclaimed
     * request when it gives up, and the broker never both act) → executed → {@code res-<id>.json} {@code {id, ok,
     * action, outcome?, code?, seq?, atMs}}, written with the directory's owner and SELinux label so the app can read
     * it. A pass claims every waiting request first and then runs them oldest first, so a long undo does not leave the
     * next request unclaimed past the tile's 3 s window. A request older than {@link #RESCUE_TTL_MS} is answered
     * {@code expired}, not executed: a tap from minutes ago, delivered when the broker comes back, must not undo
     * something newer. Answers nobody collected and claims a crash left behind are removed after {@link #RESCUE_KEEP_MS}.
     */
    void serveTile() throws Exception {
        if (rescueDir == null) return;
        File[] waiting = rescueDir.listFiles((dir, name) -> name.startsWith(RESCUE_REQUEST) && name.endsWith(".json"));
        if (waiting != null && waiting.length > 0) {
            Arrays.sort(waiting, (x, y) -> {
                int byTime = Long.compare(x.lastModified(), y.lastModified());
                return byTime != 0 ? byTime : x.getName().compareTo(y.getName());
            });
            List<String> ids = new ArrayList<>();
            for (File request : waiting) {
                String name = request.getName();
                String id = name.substring(RESCUE_REQUEST.length(), name.length() - ".json".length());
                if (!REQUEST_ID.matcher(id).matches()) { request.delete(); continue; } // no answer file can be named for it
                if (request.renameTo(rescueClaim(id))) ids.add(id);
            }
            for (String id : ids) {
                try { serveTileRequest(id); } // one unwritable answer must not strand the requests claimed after it
                catch (Exception failed) { System.err.println("HaiPro evolve rescue " + id + ": " + failed); }
            }
        }
        trimRescue();
    }

    private File rescueClaim(String id) { return new File(rescueDir, "." + RESCUE_REQUEST + id + ".claimed"); }

    private void serveTileRequest(String id) throws Exception {
        File claimed = rescueClaim(id);
        JSONObject result = new JSONObject().put("id", id);
        try {
            JSONObject asked = new JSONObject(new String(Files.readAllBytes(claimed.toPath()), StandardCharsets.UTF_8));
            String action = asked.optString("action", "");
            result.put("action", action);
            long age = clock.getAsLong() - asked.optLong("atMs", 0);
            if (!id.equals(asked.optString("id", "")) || !("undo".equals(action) || "clean".equals(action))) {
                result.put("ok", false).put("code", "EVOLVE_RESCUE_INVALID");
            } else if (age > RESCUE_TTL_MS || age < -RESCUE_TTL_MS) {
                result.put("ok", false).put("code", "EVOLVE_RESCUE_EXPIRED");
            } else {
                awaitOpen();
                JSONObject done = "undo".equals(action) ? undo(1, "tile", DEFAULT_WAIT_MS) : clean("tile", "rescue tile: back to clean");
                result.put("ok", true).put("outcome", done.optString("outcome")).put("seq", done.opt("seq"));
                if (done.has("code")) result.put("code", done.getString("code"));
            }
        } catch (Exception failed) {
            result.put("ok", false).put("code", EvolveLane.codeOf(failed, "EVOLVE_RESCUE_FAILED"));
        } finally {
            claimed.delete();
        }
        result.put("atMs", clock.getAsLong());
        File out = new File(rescueDir, RESCUE_RESULT + id + ".json");
        File tmp = new File(rescueDir, "." + RESCUE_RESULT + id + ".json.tmp");
        Files.write(tmp.toPath(), result.toString().getBytes(StandardCharsets.UTF_8));
        Platform.likeDirectory(tmp, rescueDir);
        if (!tmp.renameTo(out)) { tmp.delete(); throw new java.io.IOException("EVOLVE_RESCUE_RESULT_UNWRITABLE"); }
        ledger.journal(new JSONObject().put("op", "rescue").put("request", id).put("result", result));
    }

    /** Answers the tile stopped waiting for, and claims a broker crash left behind. Never touches a waiting request. */
    private void trimRescue() {
        long cutoff = System.currentTimeMillis() - RESCUE_KEEP_MS; // file times are wall-clock, whatever clock the ledger uses
        File[] old = rescueDir.listFiles((dir, name) ->
            (name.startsWith(RESCUE_RESULT) && name.endsWith(".json")) || (name.startsWith("." + RESCUE_REQUEST) && name.endsWith(".claimed")));
        if (old == null) return;
        for (File file : old) if (file.lastModified() < cutoff) file.delete();
    }

    /** adb's protocol: {@code <ledger>/inbox/<id>.json} {@code {id, action, spec}} → {@code <ledger>/outbox/<id>.json}. */
    void serveInbox() throws Exception {
        File[] requests = inboxDir.listFiles((dir, name) -> name.endsWith(".json") && !name.startsWith("."));
        if (requests == null || requests.length == 0) return;
        Arrays.sort(requests);
        for (File request : requests) {
            String name = request.getName();
            String id = name.substring(0, name.length() - 5);
            File claimed = new File(inboxDir, "." + name + ".claimed");
            if (!request.renameTo(claimed)) continue;
            JSONObject answer = new JSONObject().put("id", id);
            try {
                if (!REQUEST_ID.matcher(id).matches()) throw new IllegalArgumentException("EVOLVE_INBOX_INVALID:id");
                JSONObject asked = new JSONObject(new String(Files.readAllBytes(claimed.toPath()), StandardCharsets.UTF_8));
                String action = asked.optString("action", "");
                JSONObject spec = asked.optJSONObject("spec") == null ? new JSONObject() : asked.getJSONObject("spec");
                if (!spec.has("actor")) spec.put("actor", "adb");
                JSONObject result;
                if (action.startsWith("evolve/") && LiveOsFamilies.ACTIONS.contains(action)) result = control(action, spec, "adb");
                else if (action.startsWith("shell/") && LiveOsFamilies.ACTIONS.contains(action) && shell != null) {
                    spec.remove("actor");
                    result = shell.control(action, spec, "adb");
                } else throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
                answer.put("ok", true).put("result", result);
            } catch (Exception failed) {
                String message = failed.getMessage() == null ? failed.getClass().getSimpleName() : failed.getMessage();
                answer.put("ok", false).put("code", EvolveLane.codeOf(failed, "EVOLVE_INBOX_FAILED")).put("message", message);
            } finally {
                claimed.delete();
            }
            EvolveObjects.writeAtomic(new File(outboxDir, id + ".json"), answer.toString().getBytes(StandardCharsets.UTF_8));
        }
        trimOutbox();
    }

    private void trimOutbox() {
        File[] answers = outboxDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (answers == null || answers.length <= OUTBOX_KEEP) return;
        Arrays.sort(answers, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        for (int i = OUTBOX_KEEP; i < answers.length; i++) answers[i].delete();
    }

    /** Gives a file the owner and SELinux label of a directory, via {@code android.system.Os} (absent on a host JVM). */
    static final class Platform {
        private Platform() {}
        static void likeDirectory(File file, File directory) {
            try {
                Class<?> os = Class.forName("android.system.Os");
                Object st = os.getMethod("stat", String.class).invoke(null, directory.getPath());
                int uid = st.getClass().getField("st_uid").getInt(st), gid = st.getClass().getField("st_gid").getInt(st);
                os.getMethod("chown", String.class, int.class, int.class).invoke(null, file.getPath(), uid, gid);
                os.getMethod("chmod", String.class, int.class).invoke(null, file.getPath(), 0640);
                Method get = os.getMethod("getxattr", String.class, String.class);
                byte[] label = (byte[]) get.invoke(null, directory.getPath(), "security.selinux");
                os.getMethod("setxattr", String.class, String.class, byte[].class, int.class).invoke(null, file.getPath(), "security.selinux", label, 0);
            } catch (ClassNotFoundException hostJvm) {
                // Host tests: plain files are fine.
            } catch (Exception failed) {
                System.err.println("HaiPro evolve: could not hand " + file + " to its directory's owner: " + failed);
            }
        }
    }
}
