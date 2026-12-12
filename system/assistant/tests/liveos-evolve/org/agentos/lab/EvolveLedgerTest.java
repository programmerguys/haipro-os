// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PR B4 host test (spec §5.9 local DoD) with fake lanes: the object store's content addressing and damage detection,
 * full-state commits, undo as a new commit (twice → the third commit's state), LIFO compensation when one lane of a
 * multi-lane commit self-heals, the reconciler recording auto-reverts and outside changes without ever overwriting
 * them, clean = the genesis state, read-only degraded start on a half-deleted ledger, the rescue tile and adb inbox
 * protocols, the boot guard's clean marker, the shell/* family over a fake guard, the APK certificate check, and
 * the real lane adapters (policy, overlay, rules, shell) over fake families.
 */
public final class EvolveLedgerTest {
    private static int checks;
    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }
    interface Action { void run() throws Exception; }
    static String rejects(String codePrefix, Action action) throws Exception {
        try { action.run(); }
        catch (Exception expected) {
            String message = String.valueOf(expected.getMessage());
            check(message.startsWith(codePrefix), "expected " + codePrefix + " but got " + expected);
            return message;
        }
        throw new AssertionError("expected " + codePrefix);
    }

    static final AtomicLong now = new AtomicLong(1_800_000_000_000L);

    /** A lane whose device state is a field; scriptable failures; records every call. */
    static final class FakeLane implements EvolveLane {
        final String id;
        JSONObject actual;
        final List<String> calls;
        boolean unavailable;
        int revertNext, failNext, failCompensation;
        FakeLane(String id, List<String> calls) throws Exception { this.id = id; this.calls = calls; this.actual = EvolveLane.emptyState(id); }
        public String id() { return id; }
        public JSONObject current() throws Exception {
            if (unavailable) throw new Unavailable(id, "fake");
            return new JSONObject(actual.toString());
        }
        public Outcome apply(JSONObject desired, long waitMs) throws Exception {
            if (unavailable) throw new Unavailable(id, "fake");
            calls.add("apply:" + id + ":" + EvolveLane.units(id, desired).length());
            if (revertNext > 0) { revertNext--; return Outcome.reverted("FAKE_REVERTED:" + id, new JSONObject()); }
            if (failNext > 0) {
                failNext--;
                actual = new JSONObject(desired.toString()); // applied half, then failed
                return Outcome.failed("FAKE_FAILED:" + id, new JSONObject());
            }
            if (failCompensation > 0 && calls.stream().filter(c -> c.startsWith("apply:" + id)).count() > 1) {
                failCompensation--;
                return Outcome.failed("FAKE_COMPENSATION:" + id, new JSONObject());
            }
            actual = new JSONObject(desired.toString());
            return Outcome.applied(new JSONObject().put("fake", true));
        }
        String unit(String unit) { return EvolveLane.value(EvolveLane.units(id, actual), unit); }
    }

    static final class World {
        final File dir;
        final List<String> calls = new ArrayList<>();
        final Map<String, EvolveLane> lanes = new LinkedHashMap<>();
        final FakeLane rules, policy, overlay, shell;
        EvolveActions actions;
        World(String name) throws Exception {
            dir = Files.createTempDirectory("evolve-" + name).toFile();
            rules = new FakeLane(EvolveLane.RULES, calls); policy = new FakeLane(EvolveLane.POLICY, calls);
            overlay = new FakeLane(EvolveLane.OVERLAY, calls); shell = new FakeLane(EvolveLane.SHELL, calls);
            shell.actual = new JSONObject().put("systemui", JSONObject.NULL).put("launcher", JSONObject.NULL);
            overlay.actual.put("baseBuildId", "base-1");
            lanes.put(EvolveLane.RULES, rules); lanes.put(EvolveLane.POLICY, policy);
            lanes.put(EvolveLane.OVERLAY, overlay); lanes.put(EvolveLane.SHELL, shell);
            start();
        }
        EvolveActions.Setup setup() {
            EvolveActions.Setup setup = new EvolveActions.Setup();
            setup.root = new File(dir, "evolve");
            setup.haipro = new File(dir, "haipro");
            setup.rescue = new File(dir, "app/files/evolve_rescue");
            setup.shellRoot = new File(dir, "shell");
            setup.lanes = lanes;
            setup.clock = now::get;
            setup.background = false;
            return setup;
        }
        void start() { actions = new EvolveActions(setup()); actions.boot(); }
        JSONObject call(String action, JSONObject spec) throws Exception { now.addAndGet(1000); return actions.control(action, spec, "aea713fe-1111-2222-3333-444455556666"); }
        JSONObject commit(String message, JSONObject... changes) throws Exception {
            return call("evolve/commit", new JSONObject().put("message", message).put("changes", new JSONArray(List.of(changes))));
        }
        JSONObject head() throws Exception { return actions.ledger.headCommit(); }
    }

    static JSONObject change(String lane, String unit, Object content) throws Exception {
        return new JSONObject().put("lane", lane).put("unit", unit).put("content", content == null ? JSONObject.NULL : content);
    }

    static JSONObject table(String id, double value) throws Exception {
        return new JSONObject().put("schema", "haipro.policy/1").put("id", id).put("kind", "params")
                .put("params", new JSONObject().put("slopScale", value));
    }

    public static void main(String[] args) throws Exception {
        objectStore();
        commitsCarryFullStateAndUndoAppends();
        fiveCommitsTwoUndosCleanScenario();
        compensationWhenOneLaneSelfHeals();
        compensationFailureIsPartial();
        laneUnavailable();
        reconcilerRecordsAndNeverOverwrites();
        undoAfterAutoRevert();
        readOnlyDegradedStart();
        rescueTileProtocol();
        rescueTileConcurrentRequests();
        adbInboxAndBootMarker();
        shellFamilyOverFakeGuard();
        guardBinaryAndShellLane();
        apkCertificates();
        policyAndOverlayAdapters();
        overlayReceiptsAndRecovery();
        pendingOverlayClean();
        interruptedWriteIsNotRetried();
        policyAckMustMatch();
        builtinPolicyIsClean();
        rulesAdapter();
        liveBindingThroughFamilies();
        System.out.println("EvolveLedgerTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ object store

    static void objectStore() throws Exception {
        File root = Files.createTempDirectory("evolve-objects").toFile();
        EvolveObjects objects = new EvolveObjects(root);
        String id = objects.put("hello".getBytes(StandardCharsets.UTF_8));
        check(id.equals(EvolveObjects.sha256("hello")), "content addressed");
        check(objects.path(id).getParentFile().getName().equals(id.substring(0, 2)), "fan-out dir");
        check(objects.put("hello".getBytes(StandardCharsets.UTF_8)).equals(id), "idempotent put");
        check(new String(objects.get(id), StandardCharsets.UTF_8).equals("hello"), "read back");
        // Canonical JSON: key order and number spelling do not change the id.
        String a = objects.putJson(new JSONObject("{\"b\":1.0,\"a\":[true,null,\"x/y\"]}"));
        String b = objects.putJson(new JSONObject("{\"a\":[true,null,\"x/y\"],\"b\":1}"));
        check(a.equals(b), "canonical JSON ids match");
        check(EvolveObjects.canonical(new JSONObject("{\"z\":\"\\u0001\\n\",\"a\":0.5}")).equals("{\"a\":0.5,\"z\":\"\\u0001\\n\"}"), "canonical text");
        // Truncation and bit flips are detected; missing is its own code.
        File file = objects.path(id);
        Files.write(file.toPath(), "hell".getBytes(StandardCharsets.UTF_8));
        rejects(EvolveObjects.CORRUPT, () -> objects.get(id));
        Files.write(file.toPath(), "jello".getBytes(StandardCharsets.UTF_8));
        rejects(EvolveObjects.CORRUPT, () -> objects.get(id));
        check(objects.put("hello".getBytes(StandardCharsets.UTF_8)).equals(id), "corrupt object rewritten by put");
        check(new String(objects.get(id), StandardCharsets.UTF_8).equals("hello"), "self-repaired");
        rejects(EvolveObjects.MISSING, () -> objects.get(EvolveObjects.sha256("nope")));
        rejects("EVOLVE_OBJECT_ID_INVALID", () -> objects.get("../../etc/passwd"));
        // A large file streams in and verifies.
        File big = new File(root, "big.apk");
        byte[] payload = new byte[300_000];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31);
        Files.write(big.toPath(), payload);
        String bigId = objects.putFile(big);
        check(bigId.equals(EvolveObjects.sha256(payload)), "putFile id = sha256");
        check(objects.verifiedFile(bigId).length() == payload.length, "verified file");
        try (RandomAccessFile raf = new RandomAccessFile(objects.path(bigId), "rw")) { raf.setLength(1000); }
        rejects(EvolveObjects.CORRUPT, () -> objects.verifiedFile(bigId));
        String[] stray = root.list((d, n) -> n.startsWith(".tmp-"));
        check(stray != null && stray.length == 0, "no temp files left");
    }

    // ------------------------------------------------------------------ commits, undo, clean

    static void commitsCarryFullStateAndUndoAppends() throws Exception {
        World w = new World("commit");
        JSONObject genesis = w.head();
        check(genesis.optString("kind").equals("genesis") && genesis.optLong("seq") == 0, "genesis");
        check(w.actions.ledger.refOrNull("clean").equals(genesis.getString("id")), "refs/clean = genesis");
        JSONObject first = w.commit("orange title",
                change("overlay", "src/minusone/MinusOneFeedRoot.tsx", "__d(function(){ /* orange */ })"),
                change("policy", "home.minusone.ime-focus", table("home.minusone.ime-focus", 1.5)));
        check(first.optString("outcome").equals("committed"), "committed: " + first);
        JSONObject head = w.head();
        check(head.optString("actor").equals("agent:aea713fe"), "actor from caller");
        JSONObject state = head.getJSONObject("state");
        for (String lane : EvolveLane.ORDER) check(state.has(lane), "full state has " + lane);
        check(state.getJSONObject("overlay").optString("baseBuildId").equals("base-1"), "overlay base recorded");
        check(head.getJSONArray("changes").length() == 2, "two changes");
        String overlayBlob = w.overlay.unit("src/minusone/MinusOneFeedRoot.tsx");
        check(EvolveObjects.isId(overlayBlob), "overlay lane got a blob id");
        check(w.actions.ledger.objects.getText(overlayBlob).contains("orange"), "blob holds the source");
        // A table's bus stamp is not part of its content; its id must match its unit.
        JSONObject stamped = table("home.minusone.ime-focus", 1.5).put("bus", new JSONObject().put("seq", 9));
        JSONObject noop = w.commit("same again", change("policy", "home.minusone.ime-focus", stamped));
        check(noop.optBoolean("noop"), "bus stamp ignored → noop");
        rejects("EVOLVE_CHANGE_INVALID:0:id-mismatch", () -> w.commit("bad", change("policy", "home.other", table("home.minusone.ime-focus", 2))));
        rejects("EVOLVE_CHANGE_INVALID:0:unit", () -> w.commit("bad", change("overlay", "../etc/x", "s")));
        rejects("EVOLVE_CHANGE_INVALID:0:lane", () -> w.commit("bad", change("kernel", "x", "s")));
        rejects("EVOLVE_CHANGE_INVALID:1:duplicate", () -> w.commit("bad", change("rules", "a", new JSONObject()), change("rules", "a.json", new JSONObject())));
        rejects("EVOLVE_CHANGE_INVALID:0:shell-needs-path", () -> w.commit("bad", change("shell", "systemui", "apk bytes")));
        rejects("EVOLVE_ARGS_INVALID:message", () -> w.call("evolve/commit", new JSONObject().put("changes", new JSONArray().put(change("rules", "a", new JSONObject())))));
        // undo: a new commit, history intact, objects untouched.
        String firstId = head.getString("id");
        byte[] before = Files.readAllBytes(w.actions.ledger.objects.path(firstId).toPath());
        JSONObject undone = w.call("evolve/undo", new JSONObject());
        check(undone.optString("outcome").equals("committed") && undone.optLong("seq") == 2, "undo is commit 2: " + undone);
        JSONObject undoCommit = w.head();
        check(undoCommit.optString("kind").equals("undo") && undoCommit.optString("target").equals(genesis.getString("id")), "undo targets genesis");
        check(EvolveLedger.sameState(undoCommit.getJSONObject("state"), genesis.getJSONObject("state")), "undo state = genesis state");
        check(java.util.Arrays.equals(before, Files.readAllBytes(w.actions.ledger.objects.path(firstId).toPath())), "history not rewritten");
        check(w.overlay.unit("src/minusone/MinusOneFeedRoot.tsx") == null, "overlay back to base");
        check(w.call("evolve/log", new JSONObject()).getJSONArray("commits").length() == 3, "log keeps all three");
        rejects("EVOLVE_NOTHING_TO_UNDO", () -> w.call("evolve/undo", new JSONObject()));
        // checkout an old commit: no replay, straight to its state.
        JSONObject back = w.call("evolve/checkout", new JSONObject().put("commit", firstId.substring(0, 9)));
        check(back.optString("outcome").equals("committed"), "checkout by prefix");
        check(EvolveLedger.sameState(w.head().getJSONObject("state"), state), "checkout = first commit's state");
        check(w.call("evolve/checkout", new JSONObject().put("commit", "1")).optBoolean("noop"), "checkout by seq (already there)");
        JSONObject shown = w.call("evolve/show", new JSONObject().put("commit", firstId));
        JSONObject overlayChange = null;
        for (int i = 0; i < shown.getJSONArray("changes").length(); i++) {
            JSONObject c = shown.getJSONArray("changes").getJSONObject(i);
            if (c.getString("lane").equals("overlay")) overlayChange = c;
        }
        check(overlayChange != null && overlayChange.getJSONObject("afterContent").getString("text").contains("orange"), "show has content");
        check(overlayChange.get("beforeContent") == JSONObject.NULL, "show before = built in");
        JSONObject diff = w.call("evolve/diff", new JSONObject().put("a", "clean"));
        check(diff.getJSONArray("changes").length() == 2 && !diff.getBoolean("same"), "diff clean..HEAD");
        rejects(EvolveLedger.NOT_FOUND, () -> w.call("evolve/show", new JSONObject().put("commit", "deadbeef00")));
        rejects("EVOLVE_ARGS_INVALID", () -> w.call("evolve/show", new JSONObject().put("commit", "seq:x")));
        JSONObject status = w.call("evolve/status", new JSONObject());
        check(status.getBoolean("inSync") && !status.getBoolean("readonly"), "status in sync");
        check(status.getJSONObject("state").getJSONArray("policy").length() == 1, "status summary");
    }

    static void fiveCommitsTwoUndosCleanScenario() throws Exception {
        World w = new World("five");
        String ime = "home.minusone.ime-focus", slop = "home.minusone.slop";
        w.commit("1 policy params", change("policy", slop, table(slop, 1.25)));
        w.commit("2 overlay", change("overlay", "src/minusone/Feed.tsx", "__d(1)"));
        w.commit("3 ime table", change("policy", ime, table(ime, 2)));
        JSONObject third = w.head();
        w.commit("4 rules", change("rules", "triggers", new JSONObject().put("schema", "haipro.bundle/1").put("id", "triggers")));
        w.commit("5 overlay again", change("overlay", "src/minusone/Feed.tsx", "__d(2)"));
        check(w.call("evolve/log", new JSONObject().put("limit", 5)).getJSONArray("commits").length() == 5, "five rows");
        w.call("evolve/undo", new JSONObject());
        w.call("evolve/undo", new JSONObject());
        check(EvolveLedger.sameState(w.head().getJSONObject("state"), third.getJSONObject("state")), "two undos = commit 3's state");
        check(w.policy.unit(ime) != null && w.policy.unit(slop) != null, "policy tables of commit 3 on the device");
        check(w.overlay.unit("src/minusone/Feed.tsx").equals(EvolveObjects.sha256("__d(1)")), "overlay of commit 3 on the device");
        check(w.rules.unit("triggers.json") == null, "rules of commit 3 (none)");
        // undo n=2 in one step from the same point equals two single undos
        World v = new World("five-n");
        v.commit("1", change("policy", slop, table(slop, 1.25)));
        v.commit("2", change("overlay", "src/a.tsx", "__d(1)"));
        v.commit("3", change("policy", ime, table(ime, 2)));
        JSONObject vThird = v.head();
        v.commit("4", change("rules", "r", new JSONObject().put("x", 1)));
        v.commit("5", change("overlay", "src/a.tsx", "__d(2)"));
        v.call("evolve/undo", new JSONObject().put("n", 2));
        check(EvolveLedger.sameState(v.head().getJSONObject("state"), vThird.getJSONObject("state")), "undo n=2 = commit 3");
        // clean = genesis; undo after clean comes back.
        JSONObject beforeClean = w.head();
        JSONObject cleaned = w.call("evolve/clean", new JSONObject());
        check(cleaned.optString("outcome").equals("committed"), "clean committed");
        JSONObject genesis = w.actions.ledger.commit(w.actions.ledger.refOrNull("clean"));
        check(EvolveLedger.sameState(w.head().getJSONObject("state"), genesis.getJSONObject("state")), "clean = genesis state");
        check(w.policy.actual.length() == 0 && EvolveLane.units("overlay", w.overlay.actual).length() == 0, "lanes back to built in");
        check(w.head().optString("kind").equals("clean"), "kind clean");
        w.call("evolve/undo", new JSONObject());
        check(EvolveLedger.sameState(w.head().getJSONObject("state"), beforeClean.getJSONObject("state")), "undo after clean restores");
        check(w.actions.ledger.journalTail(50).size() >= 10, "journal kept");
    }

    static void compensationWhenOneLaneSelfHeals() throws Exception {
        World w = new World("compensate");
        JSONObject parent = w.head();
        w.calls.clear();
        w.overlay.revertNext = 1;
        JSONObject result = w.commit("three lanes, overlay self-heals",
                change("rules", "triggers", new JSONObject().put("a", 1)),
                change("policy", "p.one", table("p.one", 2)),
                change("overlay", "src/x.tsx", "__d(broken)"),
                change("shell", "systemui", null));
        check(result.optString("outcome").equals("reverted"), "outcome reverted: " + result);
        check(result.optString("code").startsWith("FAKE_REVERTED:overlay"), "code names the lane");
        // Applied rules, policy; overlay reverted; shell (no change) untouched; unwind: overlay, policy, rules.
        check(w.calls.equals(List.of("apply:rules:1", "apply:policy:1", "apply:overlay:1", "apply:overlay:0", "apply:policy:0", "apply:rules:0")),
                "LIFO compensation: " + w.calls);
        JSONObject head = w.head();
        check(EvolveLedger.sameState(head.getJSONObject("state"), parent.getJSONObject("state")), "state = parent after compensation");
        check(head.optString("outcome").equals("reverted") && head.has("attempted"), "recorded with attempted state");
        check(w.policy.actual.length() == 0 && w.rules.actual.length() == 0, "device back");
        check(!w.actions.ledger.refOrNull("good").equals(head.getString("id")), "refs/good not moved by a reverted commit");
        rejects("EVOLVE_NOTHING_TO_UNDO", () -> w.call("evolve/undo", new JSONObject()));
    }

    static void compensationFailureIsPartial() throws Exception {
        World w = new World("partial");
        w.policy.failCompensation = 1;
        w.overlay.failNext = 1;
        JSONObject result = w.commit("policy cannot go back", change("policy", "p.one", table("p.one", 2)), change("overlay", "src/x.tsx", "__d(1)"));
        check(result.optString("outcome").equals("partial"), "partial: " + result);
        JSONObject head = w.head();
        // the ledger reflects reality: policy still carries the new table (its compensation failed), overlay was put back
        JSONObject state = head.getJSONObject("state");
        check(EvolveObjects.isId(EvolveLane.value(state.getJSONObject("policy"), "p.one")), "partial state keeps the unrecovered lane's actual");
        check(EvolveLane.units("overlay", state.getJSONObject("overlay")).length() == 0, "overlay compensated (failed lane first)");
        check(w.call("evolve/status", new JSONObject()).getBoolean("inSync"), "ledger true to the device");
    }

    static void laneUnavailable() throws Exception {
        World w = new World("unavailable");
        w.shell.unavailable = true;
        w.calls.clear();
        File apk = new File(w.dir, "SystemUI.apk");
        Files.write(apk.toPath(), new byte[] {1, 2, 3});
        rejects(EvolveLane.UNAVAILABLE + ":shell", () -> w.commit("needs shell",
                change("policy", "p.one", table("p.one", 2)),
                new JSONObject().put("lane", "shell").put("unit", "systemui").put("path", apk.getPath())));
        check(w.calls.isEmpty(), "nothing applied when a lane is missing");
        check(w.head().optLong("seq") == 0, "no commit");
        // Rescue paths are best effort: the other lanes still move.
        w.shell.unavailable = false;
        w.commit("two lanes", change("policy", "p.one", table("p.one", 2)), new JSONObject().put("lane", "shell").put("unit", "systemui").put("path", apk.getPath()));
        check(w.shell.unit("systemui").equals(EvolveObjects.sha256(new byte[] {1, 2, 3})), "shell value = APK sha256");
        w.shell.unavailable = true;
        JSONObject undone = w.call("evolve/undo", new JSONObject());
        check(undone.optString("outcome").equals("partial"), "undo partial with a lane away: " + undone);
        check(undone.getJSONArray("unavailable").toString().contains("shell"), "reports the missing lane");
        check(w.policy.actual.length() == 0, "policy undone anyway");
        JSONObject state = w.head().getJSONObject("state");
        check(EvolveLane.value(state.getJSONObject("shell"), "systemui") != null, "ledger keeps shell's last known value (not pretend-undone)");
        JSONObject status = w.call("evolve/status", new JSONObject());
        check(!status.getJSONObject("lanes").getJSONObject("shell").getBoolean("available"), "status shows the lane away");
    }

    // ------------------------------------------------------------------ reconciler

    static void reconcilerRecordsAndNeverOverwrites() throws Exception {
        World w = new World("reconcile");
        w.commit("table", change("policy", "p.one", table("p.one", 2)));
        String applied = w.policy.unit("p.one");
        w.commit("table v2", change("policy", "p.one", table("p.one", 3)));
        // The host's watchdog rolled v2 back to v1 without telling the ledger.
        w.policy.actual.put("p.one", applied);
        w.calls.clear();
        JSONObject status = w.call("evolve/status", new JSONObject());
        check(!status.getBoolean("inSync"), "status sees the drift");
        check(status.getJSONObject("lanes").getJSONObject("policy").getJSONArray("drift").toString().contains("p.one"), "drift names the unit");
        w.actions.ledger.lock.lock();
        JSONObject auto;
        try { auto = w.actions.reconciler.reconcile("test"); } finally { w.actions.ledger.lock.unlock(); }
        check(auto != null && auto.optString("actor").equals("auto-revert") && auto.optString("kind").equals("auto"), "auto-revert recorded: " + auto);
        check(w.calls.isEmpty(), "reconcile never applies anything");
        check(EvolveLane.value(w.head().getJSONObject("state").getJSONObject("policy"), "p.one").equals(applied), "HEAD adopts reality");
        w.actions.ledger.lock.lock();
        try { check(w.actions.reconciler.reconcile("again") == null, "idempotent: nothing new"); } finally { w.actions.ledger.lock.unlock(); }
        // The owner pushes a table straight onto the device: recorded once as external, never fought.
        String foreign = w.actions.ledger.objects.putJson(table("p.two", 9));
        w.policy.actual.put("p.two", foreign);
        long seqBefore = w.head().optLong("seq");
        JSONObject next = w.commit("another lane", change("rules", "r", new JSONObject().put("x", 1)));
        check(next.optString("outcome").equals("committed"), "commit after drift");
        check(w.policy.unit("p.two").equals(foreign), "owner's table kept on the device");
        List<JSONObject> log = w.actions.ledger.log(3);
        check(log.get(1).optString("actor").equals("external") && log.get(1).optLong("seq") == seqBefore + 1, "external drift recorded before the commit");
        check(!w.calls.contains("apply:policy:2") && !w.calls.contains("apply:policy:1"), "policy never re-applied: " + w.calls);
        // ...and it is undoable like any change.
        w.call("evolve/undo", new JSONObject()); // undo the rules commit
        w.call("evolve/undo", new JSONObject()); // undo the owner's table
        check(w.policy.unit("p.two") == null, "external change undone on request");
    }

    static void undoAfterAutoRevert() throws Exception {
        World w = new World("autorevert");
        w.commit("1", change("policy", "p.one", table("p.one", 2)));
        String one = w.policy.unit("p.one");
        w.commit("2 broken overlay", change("overlay", "src/x.tsx", "__d(bad)"));
        // The overlay watchdog rolled commit 2 back; the reconciler records it.
        w.overlay.actual.put("modules", new JSONObject());
        w.actions.ledger.lock.lock();
        try { check(w.actions.reconciler.reconcile("t").optString("actor").equals("auto-revert"), "auto-revert"); } finally { w.actions.ledger.lock.unlock(); }
        // "undo that" must not re-apply the broken overlay: it walks past the auto-revert and commit 2 (already gone).
        w.call("evolve/undo", new JSONObject());
        check(EvolveLane.units("overlay", w.overlay.actual).length() == 0, "broken overlay not re-applied");
        check(w.policy.unit("p.one") == null, "the change before it is undone instead");
        check(one != null, "sanity");
    }

    // ------------------------------------------------------------------ damage

    static void readOnlyDegradedStart() throws Exception {
        World w = new World("damaged");
        w.commit("1", change("policy", "p.one", table("p.one", 2)), change("overlay", "src/x.tsx", "__d(1)"));
        w.commit("2", change("rules", "r", new JSONObject().put("x", 1)));
        File objects = new File(w.dir, "evolve/objects");
        File[] fans = objects.listFiles();
        java.util.Arrays.sort(fans, Comparator.comparing(File::getName));
        for (int i = 0; i < fans.length; i += 2) deleteTree(fans[i]); // half the store gone
        w.start(); // a fresh broker start on the damaged ledger
        check(w.actions.ledger.readOnly(), "read-only after damage");
        JSONObject status = w.call("evolve/status", new JSONObject());
        check(status.getBoolean("readonly") && status.getString("readonlyReason").length() > 0, "status explains: " + status);
        rejects(EvolveLedger.READONLY, () -> w.commit("x", change("rules", "z", new JSONObject())));
        rejects(EvolveLedger.READONLY, () -> w.call("evolve/undo", new JSONObject()));
        // Rescue still works without history.
        JSONObject cleaned = w.call("evolve/clean", new JSONObject());
        check(cleaned.getBoolean("readonly") && !cleaned.getBoolean("recorded"), "clean on a read-only ledger: " + cleaned);
        check(w.policy.actual.length() == 0 && EvolveLane.units("overlay", w.overlay.actual).length() == 0, "lanes cleaned anyway");
        // HEAD deleted, refs intact → read-only, not a silent re-init.
        World v = new World("headless");
        v.commit("1", change("policy", "p.one", table("p.one", 2)));
        new File(v.dir, "evolve/HEAD").delete();
        v.start();
        check(v.actions.ledger.readOnly() && v.actions.ledger.readOnlyReason().equals("HEAD_MISSING"), "HEAD missing → read-only");
        // A torn journal line is skipped.
        Files.write(new File(v.dir, "evolve/journal.ndjson").toPath(), "{\"op\":\"x\"}\n{\"op\":".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        check(v.actions.ledger.journalTail(100).stream().noneMatch(j -> !j.has("op")), "torn journal line skipped");
        // A corrupt HEAD commit → read-only with the reason.
        World u = new World("corrupt-head");
        u.commit("1", change("policy", "p.one", table("p.one", 2)));
        String head = u.head().getString("id");
        Files.write(u.actions.ledger.objects.path(head).toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        u.start();
        check(u.actions.ledger.readOnlyReason().startsWith("HEAD_COMMIT:" + EvolveObjects.CORRUPT), "corrupt head: " + u.actions.ledger.readOnlyReason());
    }

    static void deleteTree(File file) {
        File[] inside = file.listFiles();
        if (inside != null) for (File f : inside) deleteTree(f);
        file.delete();
    }

    // ------------------------------------------------------------------ rescue paths

    static void tileAsk(File dir, String id, String action, long atMs) throws Exception {
        Files.write(new File(dir, "req-" + id + ".json").toPath(), new JSONObject().put("id", id).put("action", action).put("atMs", atMs).toString().getBytes(StandardCharsets.UTF_8));
    }

    static JSONObject tileAnswer(File dir, String id) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File(dir, "res-" + id + ".json").toPath()), StandardCharsets.UTF_8));
    }

    static void rescueTileProtocol() throws Exception {
        World w = new World("tile");
        w.commit("1", change("policy", "p.one", table("p.one", 2)));
        File dir = new File(w.dir, "app/files/evolve_rescue");
        dir.mkdirs();
        // tap = undo
        tileAsk(dir, "t1", "undo", now.get());
        w.actions.pollOnce();
        JSONObject result = tileAnswer(dir, "t1");
        check(result.getString("id").equals("t1") && result.getBoolean("ok") && result.getString("outcome").equals("committed"), "tile undo: " + result);
        check(!new File(dir, "req-t1.json").exists() && !new File(dir, ".req-t1.claimed").exists(), "request consumed");
        check(w.policy.actual.length() == 0 && w.head().optString("actor").equals("tile"), "undo by tile");
        // tap with nothing left to undo
        tileAsk(dir, "t2", "undo", now.get());
        w.actions.pollOnce();
        result = tileAnswer(dir, "t2");
        check(!result.getBoolean("ok") && result.getString("code").equals("EVOLVE_NOTHING_TO_UNDO"), "nothing to undo: " + result);
        // long-press = clean
        w.commit("2", change("overlay", "src/x.tsx", "__d(1)"));
        tileAsk(dir, "t3", "clean", now.get());
        w.actions.pollOnce();
        result = tileAnswer(dir, "t3");
        check(result.getBoolean("ok") && w.head().optString("kind").equals("clean"), "tile clean");
        // a stale tap (broker was down for minutes) is not executed
        w.commit("3", change("overlay", "src/x.tsx", "__d(3)"));
        tileAsk(dir, "t4", "undo", now.get() - 5 * 60_000);
        w.actions.pollOnce();
        result = tileAnswer(dir, "t4");
        check(result.getString("code").equals("EVOLVE_RESCUE_EXPIRED") && EvolveLane.units("overlay", w.overlay.actual).length() == 1, "stale tap ignored");
        // anything but undo/clean is refused
        tileAsk(dir, "t5", "commit", now.get());
        w.actions.pollOnce();
        result = tileAnswer(dir, "t5");
        check(result.getString("code").equals("EVOLVE_RESCUE_INVALID"), "only undo/clean from the tile");
        // the body must name the file's request: a file cannot speak for another id
        Files.write(new File(dir, "req-t6.json").toPath(), new JSONObject().put("id", "t1").put("action", "undo").put("atMs", now.get()).toString().getBytes(StandardCharsets.UTF_8));
        w.actions.pollOnce();
        result = tileAnswer(dir, "t6");
        check(result.getString("id").equals("t6") && result.getString("code").equals("EVOLVE_RESCUE_INVALID"), "body id must match its file: " + result);
        check(tileAnswer(dir, "t1").getBoolean("ok"), "t1's own answer untouched");
        Files.write(new File(dir, "req-t7.json").toPath(), "not json".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "req-bad id!.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        w.actions.pollOnce();
        check(!new File(dir, "req-t7.json").exists() && !tileAnswer(dir, "t7").getBoolean("ok"), "garbage request answered, broker alive");
        check(!new File(dir, "req-bad id!.json").exists() && !new File(dir, "res-bad id!.json").exists(), "an unnameable id is dropped, not answered");
        // a legacy single-file request is not ours to run
        Files.write(new File(dir, "request.json").toPath(), new JSONObject().put("id", "old").put("action", "clean").put("atMs", now.get()).toString().getBytes(StandardCharsets.UTF_8));
        long before = w.head().optLong("seq");
        w.actions.pollOnce();
        check(w.head().optLong("seq") == before, "legacy request.json ignored");
        new File(dir, "request.json").delete();
        // no request → nothing happens; no rescue dir → nothing happens
        long seq = w.head().optLong("seq");
        w.actions.pollOnce();
        check(w.head().optLong("seq") == seq, "idle poll");
    }

    /**
     * G2's race: a tap (undo) and a long-press (clean) both waiting before the broker looks. Neither request may
     * replace or withdraw the other; one pass claims both, runs them oldest first, and answers each in its own file.
     * Old answers nobody collected are trimmed; waiting requests never are.
     */
    static void rescueTileConcurrentRequests() throws Exception {
        World w = new World("tile-race");
        w.commit("1", change("policy", "p.one", table("p.one", 2)));
        w.commit("2", change("overlay", "src/x.tsx", "__d(2)"));
        File dir = new File(w.dir, "app/files/evolve_rescue");
        dir.mkdirs();
        tileAsk(dir, "tap", "undo", now.get());
        new File(dir, "req-tap.json").setLastModified(System.currentTimeMillis() - 2_000);
        tileAsk(dir, "press", "clean", now.get());
        long seq = w.head().optLong("seq");
        w.actions.pollOnce();
        JSONObject tap = tileAnswer(dir, "tap"), press = tileAnswer(dir, "press");
        check(tap.getString("id").equals("tap") && tap.getString("action").equals("undo") && tap.getBoolean("ok"), "tap answered: " + tap);
        check(press.getString("id").equals("press") && press.getString("action").equals("clean") && press.getBoolean("ok"), "press answered: " + press);
        check(w.head().optLong("seq") == seq + 2 && w.head().optString("kind").equals("clean"), "both ran, undo first then clean: " + w.head());
        check(tap.getLong("seq") < press.getLong("seq"), "oldest request first");
        String[] waiting = dir.list((d, n) -> n.startsWith("req-") || n.endsWith(".claimed"));
        check(waiting != null && waiting.length == 0, "no request or claim left behind");
        // trimming: an uncollected answer and a crash-orphaned claim go after ten minutes
        File oldAnswer = new File(dir, "res-gone.json"), orphan = new File(dir, ".req-crash.claimed");
        Files.write(oldAnswer.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        Files.write(orphan.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        long old = System.currentTimeMillis() - EvolveActions.RESCUE_KEEP_MS - 60_000;
        oldAnswer.setLastModified(old);
        orphan.setLastModified(old);
        new File(dir, "res-tap.json").delete();
        new File(dir, "res-press.json").delete();
        w.actions.pollOnce();
        check(!oldAnswer.exists() && !orphan.exists(), "old answer and orphaned claim trimmed");
    }

    static void adbInboxAndBootMarker() throws Exception {
        World w = new World("inbox");
        File inbox = new File(w.dir, "evolve/inbox");
        inbox.mkdirs();
        JSONObject req = new JSONObject().put("action", "evolve/commit").put("spec", new JSONObject().put("message", "from adb")
                .put("changes", new JSONArray().put(change("policy", "p.one", table("p.one", 2)))));
        Files.write(new File(inbox, "a1.json").toPath(), req.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(inbox, "a2.json").toPath(), new JSONObject().put("action", "evolve/log").toString().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(inbox, "a3.json").toPath(), new JSONObject().put("action", "bundles/reload").toString().getBytes(StandardCharsets.UTF_8));
        w.actions.pollOnce();
        JSONObject a1 = new JSONObject(new String(Files.readAllBytes(new File(w.dir, "evolve/outbox/a1.json").toPath()), StandardCharsets.UTF_8));
        check(a1.getBoolean("ok") && a1.getJSONObject("result").getString("outcome").equals("committed"), "adb commit: " + a1);
        check(w.head().optString("actor").equals("adb"), "actor adb");
        JSONObject a2 = new JSONObject(new String(Files.readAllBytes(new File(w.dir, "evolve/outbox/a2.json").toPath()), StandardCharsets.UTF_8));
        check(a2.getJSONObject("result").getJSONArray("commits").length() == 2, "adb log");
        JSONObject a3 = new JSONObject(new String(Files.readAllBytes(new File(w.dir, "evolve/outbox/a3.json").toPath()), StandardCharsets.UTF_8));
        check(!a3.getBoolean("ok") && a3.getString("code").equals("HAIPRO_ACTION_INVALID"), "inbox only serves evolve/* and shell/*");
        check(inbox.list().length == 0, "inbox drained");
        // The boot guard asked for clean (three failed boots): the next broker start does it once.
        File shellRoot = new File(w.dir, "shell");
        shellRoot.mkdirs();
        File marker = new File(shellRoot, EvolveActions.CLEAN_MARKER);
        Files.write(marker.toPath(), new byte[0]);
        w.start();
        check(w.head().optString("kind").equals("clean") && w.head().optString("actor").equals("boot-guard"), "boot clean");
        check(!marker.exists() && w.policy.actual.length() == 0, "marker consumed, lanes clean");
        long seq = w.head().optLong("seq");
        w.start();
        check(w.head().optLong("seq") == seq, "second start does nothing");
    }

    // ------------------------------------------------------------------ shell/*

    static final class FakeGuard implements ShellLaneActions.Guard {
        boolean installed = true;
        final List<String> runs = new ArrayList<>();
        String active = "golden", golden = "a".repeat(64), prev = "", target = "";
        String refuse;
        int cutExit;
        public boolean installed() { return installed; }
        public Result run(long timeoutMs, String... args) throws Exception {
            runs.add(String.join(" ", args));
            String cmd = args[0];
            if (refuse != null && !cmd.equals("status")) return new Result(20, new JSONObject().put("ok", false).put("code", refuse).put("detail", "x"));
            switch (cmd) {
                case "status": {
                    JSONObject state = new JSONObject().put("unit", "systemui").put("package", "com.android.systemui").put("active", active)
                            .put("goldenSha", golden).put("prevSha", prev).put("target", target);
                    if (args.length > 1) return new Result(0, new JSONObject().put("ok", true).put("unit", state));
                    return new Result(0, new JSONObject().put("ok", true).put("bootAttempts", 0).put("evolveCleanRequested", false)
                            .put("units", new JSONObject().put("systemui", new JSONObject().put("state", state).put("pending", JSONObject.NULL))));
                }
                case "stage": staged = args[3]; return new Result(0, new JSONObject().put("ok", true).put("staged", args[2]).put("sha256", args[3]));
                case "cut":
                    if (cutExit == 0) { prev = active.equals("golden") ? golden : active; active = staged; }
                    return new Result(cutExit, new JSONObject().put("id", "c1").put("outcome", cutExit == 0 ? "committed" : "rolled_back_golden"));
                case "rollback":
                    if (args[2].equals("golden")) active = "golden"; else active = prev;
                    return new Result(args[2].equals("golden") ? 11 : 10, new JSONObject().put("outcome", "rolled_back_" + args[2]));
                default: return new Result(20, new JSONObject().put("ok", false).put("code", "BAD_ARGS"));
            }
        }
        String staged = "";
    }

    static void shellFamilyOverFakeGuard() throws Exception {
        FakeGuard guard = new FakeGuard();
        ShellLaneActions shell = new ShellLaneActions(guard);
        JSONObject units = shell.control("shell/units", new JSONObject(), "c");
        check(units.getJSONArray("units").getJSONObject(0).getString("unit").equals("systemui"), "units");
        check(units.getJSONArray("units").getJSONObject(0).getBoolean("captured"), "golden captured");
        File apk = Files.createTempFile("cand", ".apk").toFile();
        Files.write(apk.toPath(), new byte[] {9, 9, 9});
        JSONObject staged = shell.control("shell/stage", new JSONObject().put("unit", "systemui").put("path", apk.getPath()), "c");
        check(staged.getString("sha256").equals(EvolveObjects.sha256(new byte[] {9, 9, 9})) && staged.getString("cert").equals("unchecked"), "stage computes sha: " + staged);
        JSONObject cut = shell.control("shell/cut", new JSONObject().put("unit", "systemui").put("class", "res-drift"), "c");
        check(cut.getString("outcome").equals("committed") && cut.getInt("exit") == 0, "cut");
        check(guard.runs.get(guard.runs.size() - 1).equals("cut systemui --pusher broker --class res-drift"), "cut args: " + guard.runs);
        shell.control("shell/cut", new JSONObject().put("unit", "systemui").put("detach", true), "c");
        check(guard.runs.get(guard.runs.size() - 1).endsWith("--detach"), "detach passed");
        JSONObject back = shell.control("shell/rollback", new JSONObject().put("unit", "systemui").put("to", "golden"), "c");
        check(back.getString("outcome").equals("rolled_back_golden") && back.getInt("exit") == 11, "rollback exit 11 is an answer");
        check(shell.control("shell/status", new JSONObject().put("unit", "systemui").put("id", "c1"), "c").has("unit"), "status with id");
        rejects("SHELL_ARGS_INVALID:unit", () -> shell.control("shell/cut", new JSONObject().put("unit", "System UI"), "c"));
        rejects("SHELL_ARGS_INVALID:class", () -> shell.control("shell/cut", new JSONObject().put("unit", "systemui").put("class", "all"), "c"));
        rejects("SHELL_ARGS_INVALID:to", () -> shell.control("shell/rollback", new JSONObject().put("unit", "systemui").put("to", "rom"), "c"));
        rejects("SHELL_ARGS_INVALID:path", () -> shell.control("shell/stage", new JSONObject().put("unit", "systemui").put("path", "rel/x.apk"), "c"));
        rejects("SHELL_ARGS_INVALID:path", () -> shell.control("shell/stage", new JSONObject().put("unit", "systemui").put("path", "/data/../x.apk"), "c"));
        rejects("SHELL_STAGE_MISSING", () -> shell.control("shell/stage", new JSONObject().put("unit", "systemui").put("path", "/nonexistent/x.apk"), "c"));
        rejects("SHELL_ARGS_INVALID:id", () -> shell.control("shell/status", new JSONObject().put("id", "c1"), "c"));
        guard.refuse = "QUARANTINED";
        rejects("SHELL_QUARANTINED:x", () -> shell.control("shell/cut", new JSONObject().put("unit", "systemui"), "c"));
        guard.refuse = null;
        guard.installed = false;
        rejects(ShellLaneActions.UNAVAILABLE, () -> shell.control("shell/units", new JSONObject(), "c"));
        check(ShellLaneActions.lastJsonLine("noise\n{\"ok\":true,\"a\":1}\n\n").getInt("a") == 1, "last JSON line");
        check(ShellLaneActions.lastJsonLine("nothing").getString("code").equals("GUARD_NO_ANSWER"), "no answer");
    }

    static void guardBinaryAndShellLane() throws Exception {
        // Guard.binary runs a script and reads its last JSON line and exit code.
        File script = Files.createTempFile("guard", ".sh").toFile();
        Files.write(script.toPath(), ("#!/bin/sh\necho 'log line'\nif [ \"$1\" = cut ]; then echo '{\"outcome\":\"rolled_back_prev\"}'; exit 10; fi\n"
                + "if [ \"$1\" = slow ]; then sleep 5; fi\necho '{\"ok\":true,\"args\":\"'\"$*\"'\"}'\n").getBytes(StandardCharsets.UTF_8));
        ShellLaneActions.Guard guard = ShellLaneActions.Guard.binary(script);
        ShellLaneActions.Guard.Result r = guard.run(5000, "status", "systemui");
        check(r.exit == 0 && r.json.getString("args").equals("status systemui"), "binary status: " + r.json);
        r = guard.run(5000, "cut", "systemui");
        check(r.exit == 10 && r.json.getString("outcome").equals("rolled_back_prev"), "binary exit code");
        rejects("SHELL_GUARD_TIMEOUT", () -> guard.run(300, "slow"));
        check(!ShellLaneActions.Guard.binary(new File("/nonexistent/guard")).installed(), "absent guard");
        // The shell lane over the fake guard: cut a stored APK, self-heal reverted, back to golden.
        World w = new World("shell-lane");
        FakeGuard fake = new FakeGuard();
        EvolveLane.ShellLane lane = new EvolveLane.ShellLane(w.actions.ledger.objects, fake);
        check(lane.current().get("systemui") == JSONObject.NULL, "golden = null");
        File apk = new File(w.dir, "c.apk");
        Files.write(apk.toPath(), new byte[] {4, 5, 6});
        String sha = w.actions.ledger.objects.putFile(apk);
        EvolveLane.Outcome o = lane.apply(new JSONObject().put("systemui", sha), 1000);
        check(o.ok() && lane.current().getString("systemui").equals(sha), "cut to stored APK");
        check(fake.runs.stream().anyMatch(s -> s.startsWith("stage systemui " + w.actions.ledger.objects.path(sha).getPath() + " " + sha)), "staged from the object store");
        o = lane.apply(new JSONObject().put("systemui", JSONObject.NULL), 1000);
        check(o.ok() && lane.current().get("systemui") == JSONObject.NULL, "back to golden");
        fake.cutExit = 11;
        o = lane.apply(new JSONObject().put("systemui", sha), 1000);
        check(o.status == EvolveLane.Outcome.Status.REVERTED, "guard rollback = reverted");
        o = lane.apply(new JSONObject().put("systemui", "b".repeat(64)), 1000);
        check(o.status == EvolveLane.Outcome.Status.FAILED && o.code.startsWith(EvolveObjects.MISSING), "unknown APK cannot be restored");
        fake.installed = false;
        try { lane.current(); throw new AssertionError("expected unavailable"); }
        catch (EvolveLane.Unavailable expected) { check(expected.getMessage().startsWith(EvolveLane.UNAVAILABLE + ":shell"), "lane unavailable"); }
    }

    // ------------------------------------------------------------------ APK certificate check

    static void apkCertificates() throws Exception {
        File dir = Files.createTempDirectory("apk").toFile();
        File a = fakeApk(new File(dir, "a.apk"), new byte[] {1, 2, 3, 4}, 0x7109871a);
        File a3 = fakeApk(new File(dir, "a3.apk"), new byte[] {1, 2, 3, 4}, 0xf05368c0);
        File b = fakeApk(new File(dir, "b.apk"), new byte[] {9, 9}, 0x7109871a);
        File none = new File(dir, "none.apk");
        Files.write(none.toPath(), new byte[100]);
        check(ShellLaneActions.certificate(a).equals(EvolveObjects.sha256(new byte[] {1, 2, 3, 4})), "v2 cert digest");
        check(ShellLaneActions.certificate(a3).equals(ShellLaneActions.certificate(a)), "v3 cert digest");
        check(ShellLaneActions.certificate(none) == null, "no signing block");
        check(ShellLaneActions.certificateMismatch(a, a3.getPath()) == null, "same cert");
        check(ShellLaneActions.certificateMismatch(b, a.getPath()).startsWith("SHELL_CERT_MISMATCH"), "mismatch caught");
        check(ShellLaneActions.certificateMismatch(none, a.getPath()) == null, "unverifiable is not refused");
        check(ShellLaneActions.certificateMismatch(b, "") == null, "unknown installed path");
        // shell/stage refuses a candidate signed by someone else.
        FakeGuard guard = new FakeGuard();
        guard.target = a.getPath();
        rejects("SHELL_CERT_MISMATCH", () -> new ShellLaneActions(guard).control("shell/stage", new JSONObject().put("unit", "systemui").put("path", b.getPath()), "c"));
        check(new ShellLaneActions(guard).control("shell/stage", new JSONObject().put("unit", "systemui").put("path", a3.getPath()), "c").getString("cert").equals("match"), "match staged");
    }

    /** zip-ish bytes: [entries][APK Signing Block with one scheme][central directory][EOCD]. */
    static File fakeApk(File file, byte[] cert, int schemeId) throws Exception {
        ByteArrayOutputStream signedData = new ByteArrayOutputStream();
        writePrefixed(signedData, new byte[0]); // digests
        writePrefixed(signedData, prefixed(cert)); // certificates: one cert
        byte[] signer = prefixed(signedData.toByteArray()); // signer: signed data first
        byte[] signers = prefixed(prefixed(signer)); // sequence of signers
        byte[] value = signers;
        ByteBuffer pair = ByteBuffer.allocate(8 + 4 + value.length).order(ByteOrder.LITTLE_ENDIAN);
        pair.putLong(4 + value.length).putInt(schemeId).put(value);
        long blockSize = pair.capacity() + 8 + 16;
        ByteBuffer block = ByteBuffer.allocate((int) blockSize + 8).order(ByteOrder.LITTLE_ENDIAN);
        block.putLong(blockSize).put(pair.array()).putLong(blockSize).put("APK Sig Block 42".getBytes(StandardCharsets.US_ASCII));
        byte[] entries = new byte[64];
        byte[] cd = new byte[46];
        int cdOffset = entries.length + block.capacity();
        ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(0x06054b50).putShort((short) 0).putShort((short) 0).putShort((short) 1).putShort((short) 1)
                .putInt(cd.length).putInt(cdOffset).putShort((short) 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(entries); out.write(block.array()); out.write(cd); out.write(eocd.array());
        Files.write(file.toPath(), out.toByteArray());
        return file;
    }

    static byte[] prefixed(byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(4 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(body.length).put(body);
        return b.array();
    }

    static void writePrefixed(ByteArrayOutputStream out, byte[] body) throws Exception { out.write(prefixed(body)); }

    // ------------------------------------------------------------------ real adapters over fake families

    /** In-memory policy/* and hotpatch/* families with the shapes of spec §1.6 and §4.3. */
    static final class FakeFamilies implements EvolveLane.Broker {
        final Map<String, JSONObject> tables = new LinkedHashMap<>();
        /** Ports' built-in tables (compiled into the broker); a port with no bus table runs this. */
        final Map<String, JSONObject> builtins = new LinkedHashMap<>();
        int statusReads;
        final Map<String, String> modules = new LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();
        String hostState = "applied";
        String hotpatchOutcome = "committed";
        long index;
        String effectiveId = "base-9", offeredId, verdict;
        boolean busy, resetReceipt;
        final Map<String,String> candidate = new LinkedHashMap<>();
        String hostDigest, receiptState;
        Long hostSeq;
        long seq = 1;

        String digest(String id) {
            JSONObject table = tables.getOrDefault(id, builtins.get(id));
            return table == null ? "builtin" : EvolveObjects.sha256(EvolveObjects.canonical(table));
        }

        JSONObject host(String id) throws Exception {
            String actual = hostDigest == null ? digest(id) : hostDigest;
            return new JSONObject().put("state", receiptState == null ? hostState : receiptState)
                    .put("seq", hostSeq == null ? (tables.containsKey(id) ? seq : 0L) : hostSeq)
                    .put("digest", actual).put("inSync", actual.equals(digest(id)))
                    .put("lastOffer", resetReceipt ? new JSONObject().put("atMs", System.currentTimeMillis()).put("seq", 0)
                            .put("result", "reset") : null);
        }

        void finish(String outcome) {
            verdict = outcome;
            if ("committed".equals(outcome)) {
                modules.clear();
                modules.putAll(candidate);
                effectiveId = offeredId;
                index++;
            }
        }
        boolean policyAbsent;
        public JSONObject call(String action, JSONObject spec) throws Exception {
            calls.add(action);
            if (policyAbsent && action.startsWith("policy/")) throw new EvolveLane.Unavailable("policy", action);
            switch (action) {
                case "policy/list": {
                    // Like the real bus: every port, a port without a bus table under its built-in digest.
                    JSONArray rows = new JSONArray();
                    java.util.Set<String> ids = new java.util.LinkedHashSet<>(builtins.keySet());
                    ids.addAll(tables.keySet());
                    for (String id : ids) {
                        String digest = EvolveObjects.sha256(EvolveObjects.canonical(tables.containsKey(id) ? tables.get(id) : builtins.get(id)));
                        rows.put(new JSONObject().put("id", id).put("digest", digest).put("seq", tables.containsKey(id) ? seq : 0)
                                .put("hosts", new JSONObject().put("agent", host(id))));
                    }
                    return new JSONObject().put("tables", rows);
                }
                case "policy/get": {
                    String id = spec.getString("id");
                    boolean onBus = tables.containsKey(id);
                    JSONObject t = onBus ? tables.get(id) : builtins.get(id);
                    return new JSONObject().put("id", id).put("source", onBus ? "bus" : "builtin").put("seq", onBus ? seq : 0)
                            .put("digest", EvolveObjects.sha256(EvolveObjects.canonical(t)))
                            .put("table", new JSONObject(t.toString()).put("bus", new JSONObject().put("seq", 7)));
                }
                case "policy/status": {
                    if (spec.has("id")) {
                        String id = spec.getString("id");
                        JSONObject r = new JSONObject().put("id", id).put("host", "agent")
                                .put("builtinDigest", builtins.containsKey(id) ? EvolveObjects.sha256(EvolveObjects.canonical(builtins.get(id))) : "builtin")
                                .put("hosts", new JSONObject().put("agent", host(id)))
                                .put("truth", tables.containsKey(id) ? new JSONObject().put("seq", seq).put("digest", digest(id)) : JSONObject.NULL);
                        return new JSONObject().put("tables", new JSONArray().put(r));
                    }
                    statusReads++;
                    JSONArray rows = new JSONArray();
                    for (Map.Entry<String, JSONObject> b : builtins.entrySet()) {
                        rows.put(new JSONObject().put("id", b.getKey()).put("builtinDigest", EvolveObjects.sha256(EvolveObjects.canonical(b.getValue()))));
                    }
                    return new JSONObject().put("tables", rows);
                }
                case "policy/put": {
                    JSONObject table = spec.getJSONObject("table");
                    if (!table.has("schema")) throw new IllegalArgumentException("POLICY_SCHEMA_UNSUPPORTED");
                    tables.put(table.getString("id"), table);
                    String digest = EvolveObjects.sha256(EvolveObjects.canonical(table));
                    return new JSONObject().put("id", table.getString("id")).put("seq", seq).put("digest", digest)
                            .put("hosts", new JSONObject().put("agent", new JSONObject().put("state", hostState)));
                }
                case "policy/reset": {
                    String id = spec.getString("id");
                    tables.remove(id);
                    return new JSONObject().put("id", id).put("hosts", new JSONObject().put("agent",
                            new JSONObject().put("state", "applied".equals(hostState) ? "reset" : hostState)));
                }
                case "hotpatch/status": {
                    if (busy) return new JSONObject().put("busy", true);
                    JSONObject out = new JSONObject().put("kit", new JSONObject().put("baseBuildId", "base-9"))
                            .put("overlay", new JSONObject().put("keys", new JSONArray(candidate.keySet())));
                    if (spec.optBoolean("effectiveSnapshot")) {
                        out.put("effective", new JSONObject().put("available", true).put("baseBuildId", "base-9")
                                .put("buildId", effectiveId).put("rollbackIndex", index).put("modules", new JSONObject(modules)));
                    }
                    if ("pending".equals(verdict)) out.put("pendingBuildId", offeredId);
                    if (offeredId != null && offeredId.equals(spec.optString("receiptBuildId")))
                        out.put("receipt", new JSONObject().put("buildId", offeredId).put("outcome", verdict));
                    return out;
                }
                case "hotpatch/module/get": throw new AssertionError("candidate reads must not reach the ledger");
                case "hotpatch/reset":
                case "hotpatch/apply": {
                    check(effectiveId.equals(spec.getString("expectedEffectiveBuildId")) && index == spec.getLong("expectedRollbackIndex"), "CAS against effective");
                    offeredId = "ev-" + (index + 1);
                    JSONObject response = new JSONObject().put("buildId", offeredId).put("rollbackIndex", index + 1);
                    candidate.clear();
                    if (action.equals("hotpatch/apply")) {
                        candidate.putAll(modules);
                        JSONArray put = spec.getJSONArray("modules");
                        for (int i = 0; i < put.length(); i++) candidate.put(put.getJSONObject(i).getString("key"), put.getJSONObject(i).getString("source"));
                        JSONArray remove = spec.optJSONArray("remove");
                        for (int i = 0; remove != null && i < remove.length(); i++) candidate.remove(remove.getString(i));
                    }
                    finish(hotpatchOutcome);
                    if (hotpatchOutcome != null) response.put("outcome", hotpatchOutcome);
                    if ("committed".equals(hotpatchOutcome)) response.put("commitMs", 230);
                    return response;
                }
                case "bundles/reload": return reload == null ? new JSONObject().put("changed", true).put("revision", 2) : reload;
                default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
            }
        }
        JSONObject reload;
    }

    static World withOverlay(String name, FakeFamilies f) throws Exception {
        World w = new World(name);
        w.lanes.put(EvolveLane.OVERLAY, new EvolveLane.OverlayLane(w.actions.ledger.objects, f));
        w.start();
        return w;
    }

    static JSONObject shellChange(World w) throws Exception {
        File apk = new File(w.dir, "SystemUI.apk");
        Files.write(apk.toPath(), new byte[] {3, 2, 1});
        return new JSONObject().put("lane", "shell").put("unit", "systemui").put("path", apk.getPath());
    }

    static void overlayReceiptsAndRecovery() throws Exception {
        for (String bad : new String[] {"rejected", "dropped", null, "unexpected"}) {
            FakeFamilies f = new FakeFamilies();
            World w = withOverlay("reject", f);
            String good = w.actions.ledger.head();
            f.hotpatchOutcome = bad;
            JSONObject r = w.commit("refused", change("overlay", "src/a.ts", "__d(1)"));
            check("reverted".equals(r.optString("outcome")), "overlay " + bad + " was not applied: " + r);
            check(good.equals(w.actions.ledger.refOrNull("good")), "rejected overlay never good");
            check(w.head().getJSONObject("state").getJSONObject("overlay").getJSONObject("modules").length() == 0,
                    "a rejected candidate is not an active module");
        }
        for (String outcome : new String[] {"committed", "rejected", "rolled_back"}) {
            FakeFamilies f = new FakeFamilies();
            World w = withOverlay("pending", f);
            String original = w.actions.ledger.head();
            f.hotpatchOutcome = "pending";
            JSONObject r = w.commit("late", change("policy", "p.one", table("p.one", 2)),
                    change("overlay", "src/a.ts", "__d(1)"), shellChange(w));
            String operation = r.getString("operationId");
            check("pending".equals(r.optString("outcome")) && !r.has("commit"), "pending not reported committed");
            check(original.equals(w.actions.ledger.head()) && w.shell.unit("systemui") == null, "cursor paused before shell");
            check(w.actions.ledger.pending() && w.policy.unit("p.one") != null, "persisted previous apply");
            check(w.lanes.get("overlay").current().getJSONObject("modules").length() == 0, "pending not read as current");
            rejects("EVOLVE_PENDING", () -> w.commit("conflict", change("rules", "a", new JSONObject())));
            f.busy = true;
            w.start();
            check(w.call("evolve/status", new JSONObject()).getJSONObject("pending").getString("operationId").equals(operation),
                    "busy on boot keeps pending");
            check(original.equals(w.actions.ledger.head()), "boot must not auto-adopt the partial state");
            f.busy = false;
            w.start();
            check(original.equals(w.actions.ledger.head()), "unresolved reboot still pending");
            f.finish(outcome);
            w.actions.recoverPending();
            check(!w.actions.ledger.pending() && w.head().getString("operationId").equals(operation), "one final verdict");
            check(java.util.Collections.frequency(f.calls, "hotpatch/apply") == 1, "pending payload never sent twice");
            check(w.calls.stream().filter(c -> c.equals("apply:policy:1")).count() == 1, "earlier lane never replayed");
            boolean ok = "committed".equals(outcome);
            check(ok == (w.policy.unit("p.one") != null), "policy compensated on late rollback");
            check(ok == (w.shell.unit("systemui") != null), "shell only cut after commit");
            check((ok ? "committed" : "reverted").equals(w.head().getString("outcome")), "late outcome " + outcome);
            check(ok == w.actions.ledger.head().equals(w.actions.ledger.refOrNull("good")), "only terminal success advances good");
            String finalHead = w.actions.ledger.head();
            w.start();
            check(w.actions.ledger.head().equals(finalHead), "no duplicate final commit on restart");
            if (ok) {
                f.hotpatchOutcome = "rejected";
                JSONObject failedReset = w.call("evolve/clean", new JSONObject());
                check("partial".equals(failedReset.getString("outcome")), "refused reset is partial");
                check(w.head().getJSONObject("state").getJSONObject("overlay").getJSONObject("modules").has("src/a.ts"),
                        "rejected reset doesn't erase committed overlay");
            }
        }
    }

    static void pendingOverlayClean() throws Exception {
        FakeFamilies f = new FakeFamilies();
        World w = withOverlay("pending-clean", f);
        f.hotpatchOutcome = "pending";
        w.commit("interrupted", change("rules", "triggers", new JSONObject().put("x", true)),
                change("overlay", "src/a.ts", "__d(1)"), shellChange(w));
        File marker = new File(w.dir, "shell/" + EvolveActions.CLEAN_MARKER);
        marker.getParentFile().mkdirs();
        Files.write(marker.toPath(), new byte[0]);
        w.start();
        check(w.actions.ledger.intent().optBoolean("cleanRequested"), "rescue blocks old continuation");
        f.hotpatchOutcome = "committed";
        f.finish("committed");
        w.start();
        check(!w.actions.ledger.pending() && f.modules.isEmpty(), "late overlay removed by rescue");
        check(w.calls.stream().noneMatch(c -> c.startsWith("apply:shell:")), "no original shell step after rescue");
        check(w.rules.unit("triggers.json") == null && "clean".equals(w.head().getString("kind")), "prior lane restored");
    }

    static void interruptedWriteIsNotRetried() throws Exception {
        World w = new World("started");
        JSONObject from = w.head().getJSONObject("state"), to = EvolveLedger.normalize(from);
        to.getJSONObject("policy").put("p.one", w.actions.ledger.objects.putJson(table("p.one", 4)));
        JSONObject tx = new JSONObject().put("parent", w.actions.ledger.head()).put("operationId", "lost-response")
                .put("from", from).put("to", to).put("mode", "ATOMIC").put("waitMs", 50)
                .put("kind", "commit").put("actor", "test").put("message", "crash between write and reply")
                .put("health", new JSONObject().put("policy", new JSONObject().put("status", "started")));
        w.actions.ledger.lock.lock();
        try { w.actions.ledger.checkpoint(tx); } finally { w.actions.ledger.lock.unlock(); }
        w.start();
        check(w.calls.isEmpty() && "partial".equals(w.head().getString("outcome")), "unknown result never repeated or promoted");
        String settled = w.actions.ledger.head();
        w.actions.ledger.lock.lock();
        try { w.actions.ledger.checkpoint(tx); } finally { w.actions.ledger.lock.unlock(); }
        w.start();
        check(!w.actions.ledger.pending() && w.calls.isEmpty() && settled.equals(w.actions.ledger.head()),
                "crash after append does not duplicate the commit");
    }

    static void policyAckMustMatch() throws Exception {
        FakeFamilies f = new FakeFamilies();
        World w = new World("policy-ack");
        f.builtins.put("p.one", table("p.one", 1));
        w.lanes.put("policy", new EvolveLane.PolicyLane(w.actions.ledger.objects, f));
        w.start();
        String original = w.actions.ledger.head();
        f.hostState = "delivered";
        f.receiptState = "committed";
        f.hostSeq = 0L;
        JSONObject r = w.commit("pending policy", change("policy", "p.one", table("p.one", 2)), shellChange(w));
        check("pending".equals(r.getString("outcome")), "delivery alone isn't a policy ACK");
        w.start();
        check(w.actions.ledger.pending() && original.equals(w.actions.ledger.head()), "stale seq cannot advance HEAD");
        f.hostSeq = 1L;
        f.hostDigest = "different";
        w.actions.recoverPending();
        check(w.actions.ledger.pending() && w.shell.unit("systemui") == null, "mismatched digest cannot resume");
        f.hostDigest = null;
        w.actions.recoverPending();
        check(!w.actions.ledger.pending() && w.shell.unit("systemui") != null, "matching ACK unlocks next step");
        check(java.util.Collections.frequency(f.calls, "policy/put") == 1, "no policy resubmit");
        f.hostSeq = 1L;
        f.hostDigest = f.digest("p.one");
        r = w.call("evolve/clean", new JSONObject());
        check("pending".equals(r.getString("outcome")), "reset delivery is not an ACK");
        f.hostSeq = 0L;
        f.hostDigest = null;
        w.actions.recoverPending();
        check(w.actions.ledger.pending(), "an old reset receipt is not an ACK");
        f.resetReceipt = true;
        w.actions.recoverPending();
        check(!w.actions.ledger.pending() && w.head().getString("kind").equals("clean"), "host reports current reset");
    }

    static void policyAndOverlayAdapters() throws Exception {
        EvolveObjects objects = new EvolveObjects(Files.createTempDirectory("adapters").toFile());
        FakeFamilies fam = new FakeFamilies();
        EvolveLane.PolicyLane policy = new EvolveLane.PolicyLane(objects, fam);
        check(policy.current().length() == 0, "no tables = built in");
        String blob = objects.putJson(table("p.one", 2));
        EvolveLane.Outcome o = policy.apply(new JSONObject().put("p.one", blob), 100);
        check(o.ok() && fam.tables.containsKey("p.one"), "put");
        check(policy.current().getString("p.one").equals(blob), "current maps back to the same blob (bus stripped)");
        fam.calls.clear();
        check(policy.apply(new JSONObject().put("p.one", blob), 100).ok() && !fam.calls.contains("policy/put"), "idempotent: no second put");
        o = policy.apply(new JSONObject(), 100);
        check(o.ok() && fam.tables.isEmpty(), "null → reset");
        String bad = objects.putJson(new JSONObject().put("id", "p.bad"));
        o = policy.apply(new JSONObject().put("p.bad", bad), 100);
        check(o.status == EvolveLane.Outcome.Status.FAILED && o.code.equals("POLICY_SCHEMA_UNSUPPORTED"), "refusal code passes through: " + o.code);
        fam.hostState = "reverted";
        o = policy.apply(new JSONObject().put("p.one", blob), 100);
        check(o.status == EvolveLane.Outcome.Status.REVERTED, "host reverted → reverted");
        fam.hostState = "applied";
        check(policy.current().getString("p.one").equals(blob), "the confirmed host digest maps back to its blob");
        fam.policyAbsent = true;
        try { policy.current(); throw new AssertionError("expected unavailable"); }
        catch (EvolveLane.Unavailable expected) { check(true, "policy unavailable"); }

        EvolveLane.OverlayLane overlay = new EvolveLane.OverlayLane(objects, fam);
        JSONObject cur = overlay.current();
        check(cur.getString("baseBuildId").equals("base-9") && cur.getJSONObject("modules").length() == 0, "overlay base");
        String m1 = objects.put("__d(1)".getBytes(StandardCharsets.UTF_8)), m2 = objects.put("__d(2)".getBytes(StandardCharsets.UTF_8));
        o = overlay.apply(new JSONObject().put("baseBuildId", "base-9").put("modules", new JSONObject().put("src/a.tsx", m1).put("src/b.tsx", m2)), 1000);
        check(o.ok() && fam.modules.size() == 2 && o.detail.getInt("commitMs") == 230, "apply two modules");
        o = overlay.apply(new JSONObject().put("baseBuildId", "base-9").put("modules", new JSONObject().put("src/a.tsx", m1)), 1000);
        check(o.ok() && !fam.modules.containsKey("src/b.tsx"), "remove one");
        o = overlay.apply(new JSONObject().put("baseBuildId", "base-1").put("modules", new JSONObject().put("src/a.tsx", m2)), 1000);
        check(o.status == EvolveLane.Outcome.Status.FAILED && o.code.startsWith("EVOLVE_OVERLAY_BASE_MISMATCH"), "base mismatch refused");
        fam.hotpatchOutcome = "rolled_back";
        o = overlay.apply(new JSONObject().put("baseBuildId", "base-9").put("modules", new JSONObject().put("src/a.tsx", m2)), 1000);
        check(o.status == EvolveLane.Outcome.Status.REVERTED, "watchdog rollback → reverted");
        fam.hotpatchOutcome = "committed";
        o = overlay.apply(EvolveLane.emptyState("overlay"), 1000);
        check(o.ok() && fam.modules.isEmpty() && fam.calls.contains("hotpatch/reset"), "empty → reset to base");
    }

    /**
     * Pixel 9 round (2026-12-10): the bus reports a port on its built-in table with that table's digest; the ledger's
     * genesis and clean states say null. Built in must read as null, or boot records an "external" commit and every
     * clean an "auto-revert" one.
     */
    static void builtinPolicyIsClean() throws Exception {
        EvolveObjects objects = new EvolveObjects(Files.createTempDirectory("builtin-objects").toFile());
        FakeFamilies fam = new FakeFamilies();
        JSONObject builtinTable = table("p.port", 1);
        fam.builtins.put("p.port", builtinTable);
        EvolveLane.PolicyLane policy = new EvolveLane.PolicyLane(objects, fam);
        JSONObject cur = policy.current();
        check(cur.has("p.port") && cur.isNull("p.port"), "a port on its built-in table is null: " + cur);
        String builtinBlob = objects.putJson(builtinTable);
        check(policy.builtin("p.port", builtinBlob) && !policy.builtin("p.port", objects.putJson(table("p.port", 2))), "the lane knows its built-in blob");
        fam.calls.clear();
        check(policy.apply(new JSONObject().put("p.port", builtinBlob), 100).ok() && !fam.calls.contains("policy/put"), "an old ledger's built-in copy is never pinned on the bus");
        // A bus table that is the built-in content verbatim: null too (digest equals policy/status's builtinDigest).
        fam.tables.put("p.port", new JSONObject(builtinTable.toString()));
        EvolveLane.PolicyLane fresh = new EvolveLane.PolicyLane(objects, fam);
        check(fresh.current().isNull("p.port"), "bus table with the built-in digest is built in");
        fresh.current();
        check(fam.statusReads == 1, "built-in digests are read once: " + fam.statusReads);
        fam.tables.put("p.port", table("p.port", 3));
        check(objects.putJson(table("p.port", 3)).equals(fresh.current().getString("p.port")), "a different bus table is a blob");
        fam.tables.clear();

        // The ledger over the real policy lane: boot, commit, clean — no phantom auto commits.
        World w = new World("builtin");
        deleteTree(new File(w.dir, "evolve"));
        w.lanes.put(EvolveLane.POLICY, new EvolveLane.PolicyLane(new EvolveObjects(new File(w.dir, "evolve/objects")), fam));
        w.start();
        check(w.head().getString("kind").equals("genesis"), "first boot on built-in tables records no external commit: " + w.head());
        w.commit("tune", change("policy", "p.port", table("p.port", 2)));
        check(fam.tables.containsKey("p.port"), "commit pushed the table");
        w.call("evolve/clean", new JSONObject());
        check(!fam.tables.containsKey("p.port"), "clean reset the port to built in");
        w.call("evolve/status", new JSONObject());
        check(w.head().getString("kind").equals("clean"), "clean leaves no auto-revert behind: " + w.head());
        check(w.call("evolve/status", new JSONObject()).getBoolean("inSync"), "in sync after clean");
        // An old ledger whose HEAD holds the built-in table as a blob: compared as null, not drift.
        w.commit("legacy copy", change("policy", "p.port", builtinTable));
        JSONObject legacyHead = w.head();
        JSONObject st = w.call("evolve/status", new JSONObject());
        check(st.getBoolean("inSync") && w.head().getString("id").equals(legacyHead.getString("id")), "built-in blob in HEAD is not drift: " + st);
        check(st.getJSONObject("state").getJSONArray("policy").length() == 0, "status counts a built-in copy as clean: " + st.getJSONObject("state"));
        check(!fam.tables.containsKey("p.port"), "and it was never pinned on the bus");
        boolean anyAuto = false;
        for (JSONObject c : w.actions.ledger.log(50)) anyAuto |= "auto".equals(c.optString("kind"));
        check(!anyAuto, "no auto commit in the whole run");
    }

    static void rulesAdapter() throws Exception {
        File dir = Files.createTempDirectory("bundles").toFile();
        EvolveObjects objects = new EvolveObjects(Files.createTempDirectory("rules-objects").toFile());
        FakeFamilies fam = new FakeFamilies();
        EvolveLane.RulesLane rules = new EvolveLane.RulesLane(dir, objects, fam);
        Files.write(new File(dir, "base.json").toPath(), "{ \"id\": \"base\",  \"a\": 1 }".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, ".hidden.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        JSONObject cur = rules.current();
        check(cur.length() == 1 && cur.getString("base.json").equals(EvolveObjects.sha256("{\"a\":1,\"id\":\"base\"}")), "formatting is not content");
        String t = objects.putJson(new JSONObject().put("id", "triggers"));
        EvolveLane.Outcome o = rules.apply(new JSONObject(cur.toString()).put("triggers.json", t), 100);
        check(o.ok() && new File(dir, "triggers.json").isFile() && fam.calls.contains("bundles/reload"), "written + reloaded");
        // The registry refuses the set: the files are put back.
        fam.reload = new JSONObject().put("changed", false).put("error", new JSONObject().put("code", "BUNDLE_INVALID").put("file", "bad.json"));
        String badBlob = objects.putJson(new JSONObject().put("nonsense", true));
        o = rules.apply(new JSONObject(cur.toString()).put("bad.json", badBlob), 100);
        check(o.status == EvolveLane.Outcome.Status.REVERTED && o.code.startsWith("EVOLVE_RULES_REFUSED:BUNDLE_INVALID"), "refused: " + o.code);
        check(!new File(dir, "bad.json").exists() && new File(dir, "triggers.json").isFile(), "bad file removed, previous set intact");
        fam.reload = null;
        o = rules.apply(cur, 100);
        check(o.ok() && !new File(dir, "triggers.json").exists() && new File(dir, "base.json").isFile(), "delete only what differs");
    }

    // ------------------------------------------------------------------ the production wiring

    static void liveBindingThroughFamilies() throws Exception {
        File dir = Files.createTempDirectory("evolve-live").toFile();
        System.setProperty("haipro.evolve.dir", new File(dir, "evolve").getPath());
        System.setProperty("haipro.evolve.rescue", new File(dir, "rescue").getPath());
        System.setProperty("haipro.shell.root", new File(dir, "shell").getPath());
        System.setProperty("haipro.shell.guard", new File(dir, "no-guard").getPath());
        File haipro = new File(dir, "haipro");
        new File(haipro, "bundles").mkdirs();
        LiveOsFamilies.resetForTest();
        LiveOsFamilies.install(haipro); // loads EvolveActions and ShellLaneActions by name; A3/B3 classes are absent
        check(LiveOsFamilies.installed().contains("evolve/") && LiveOsFamilies.installed().contains("shell/"), "families installed: " + LiveOsFamilies.installed());
        JSONObject status = LiveOsFamilies.dispatch("evolve/status", new JSONObject(), "c");
        JSONObject lanes = status.getJSONObject("lanes");
        check(!lanes.getJSONObject("policy").getBoolean("available") && !lanes.getJSONObject("overlay").getBoolean("available"), "A3/B3 absent → lanes unavailable");
        check(!lanes.getJSONObject("shell").getBoolean("available") && lanes.getJSONObject("rules").getBoolean("available"), "no guard; rules lane local");
        rejects(EvolveLane.UNAVAILABLE + ":policy", () -> LiveOsFamilies.dispatch("evolve/commit", new JSONObject().put("message", "m")
                .put("changes", new JSONArray().put(change("policy", "p.one", table("p.one", 1)))), "c"));
        JSONObject done = LiveOsFamilies.dispatch("evolve/commit", new JSONObject().put("message", "a rule")
                .put("changes", new JSONArray().put(change("rules", "triggers", new JSONObject().put("id", "triggers")))), "c");
        check(done.getString("outcome").equals("committed") && new File(haipro, "bundles/triggers.json").isFile(), "rules lane works without the registry class");
        rejects(ShellLaneActions.UNAVAILABLE, () -> LiveOsFamilies.dispatch("shell/status", new JSONObject(), "c"));
        LiveOsFamilies.dispatch("evolve/undo", new JSONObject(), "c");
        check(!new File(haipro, "bundles/triggers.json").exists(), "undo through the family");
        LiveOsFamilies.resetForTest();
    }
}
