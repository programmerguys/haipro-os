// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.DecisionTable;
import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.PolicyReplay;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PolicyTrace;
import com.haipro.live.policy.PortSpec;
import java.util.Map;

/**
 * DoD ②: replay of the #142 trace. Under the old (pre143) table the trace shows "focus granted, then taken back in
 * the very next hostWindowFocus(0) dispatch"; the new table on the same events never takes focus back there.
 */
public final class ReplayTest {
    static final String TRACE = "fixtures/traces/ime-flash-142.trace.json";

    /** Is there a hostWindowFocus(0) dispatch, with focus granted (not IDLE before), that revokes focus? */
    static boolean revokesOnHandoff(java.util.List<PolicyReplay.Step> steps) {
        for (PolicyReplay.Step s : steps) {
            if (s.event.equals("hostWindowFocus") && s.arg == 0 && !s.before.equals("IDLE") && s.ops.contains("revokeEmbeddedFocus")) return true;
        }
        return false;
    }

    public static void main(String[] args) {
        Check.test("decision records replay only typed inputs against the recorded digest", () -> {
            String id = PolicyReplay.Decisions.NOTCH;
            PortSpec dp = PortSpec.parse(Check.read("ports/" + id + ".json"));
            PolicyTable actual = Check.table(dp, Check.read("tables/" + id + ".json"));
            var history = Map.of(actual.digest, actual);
            byte[] bytes = Check.read("../live-capability/fixtures/notch-decision.json");
            var records = PolicyReplay.Decisions.read(bytes, dp);
            var replay = PolicyReplay.Decisions.replay(records, history, actual, null);
            Check.eq(true, replay.get("consistent"), "every captured row and output match");
            Check.eq(-1L, replay.get("firstDivergence"), "no divergence on unchanged policy");
            var fallback = Check.table(dp, Check.utf8("{\"schema\":\"haipro.policy/1\",\"kind\":\"decision\",\"id\":\"" + id
                    + "\",\"port\":{\"id\":\"" + id + "\",\"abi\":1},\"decision\":{\"rows\":[],\"default\":\"none\"}}"));
            Check.eq(-1, new DecisionTable(PolicySlot.fixed(fallback)).decideWithTrace(Map.of()).row, "default = -1");
            var changed = PolicyReplay.Decisions.replay(records, history, fallback, "0000000000000001-2");
            Check.eq(1L, changed.get("steps"), "one chosen decision");
            Check.eq(0L, changed.get("firstDivergence"), "one changed output");
            try {
                PolicyReplay.Decisions.replay(records, Map.of(fallback.digest, fallback), actual, null);
                throw new AssertionError("substituted another table");
            } catch (PolicyRejected expected) { Check.eq("TRACE_INCOMPLETE", expected.code, "missing digest"); }
            records.set(0, new java.util.LinkedHashMap<>(records.get(0)));
            records.get(0).put("row", 1L);
            Check.eq(false, PolicyReplay.Decisions.replay(records, history, actual, null).get("consistent"), "wrong original row");
            records.get(0).put("message", "sensitive-field");
            try {
                PolicyReplay.Decisions.read(MiniJson.canonical(PolicyReplay.Decisions.document(dp, records)), dp);
                throw new AssertionError("accepted hidden data");
            } catch (PolicyRejected expected) {
                Check.eq("TRACE_INCOMPLETE", expected.code, "no raw fields");
                Check.ok(!expected.detail.contains("sensitive-field"), "private data absent from failure");
            }
        });
        PortSpec port = Check.imePort();
        PolicyTable oldT = Check.oldTable(port), newT = Check.newTable(port);
        Check.test("old table reproduces the trace and flashes; new table keeps focus", () -> {
            PolicyReplay.Report r = PolicyReplay.run(Check.read(TRACE), port, oldT, newT);
            Check.ok(r.consistent, "old table reproduces every recorded field: " + r.mismatches);
            Check.eq(8, r.steps, "steps");
            Check.ok(revokesOnHandoff(r.recorded), "old: revoke inside the hostWindowFocus(0) after the grant");
            Check.ok(!revokesOnHandoff(r.candidate), "new: no revoke on the handoff");
            PolicyReplay.Step grant = r.recorded.get(3), handoff = r.recorded.get(4);
            Check.eq(java.util.Arrays.asList("grantEmbeddedFocus"), grant.ops, "step 3 grants");
            Check.eq(java.util.Arrays.asList("revokeEmbeddedFocus", "hideIme", "reportImeShown:0"), handoff.ops, "step 4 (old)");
            Check.eq(4, r.firstDivergence, "first divergence is the handoff");
            PolicyReplay.Step c4 = r.candidate.get(4), c5 = r.candidate.get(5);
            Check.eq("REQUESTED", c4.after, "new keeps REQUESTED on the handoff");
            Check.ok(c4.ops.isEmpty(), "new does nothing on the handoff");
            Check.eq(Boolean.TRUE, c4.flags.get("handedOff"), "new records handedOff");
            Check.eq("SHOWN", c5.after, "new shows the keyboard when the insets arrive");
            Check.eq(java.util.Arrays.asList("reportImeShown:1"), c5.ops, "new reports shown");
            String json = r.toJson();
            Check.ok(json.contains("\"firstDivergence\": 4"), json);
        });
        Check.test("a table replayed against itself does not diverge", () -> {
            PolicyReplay.Report r = PolicyReplay.run(Check.read(TRACE), port, oldT, oldT);
            Check.ok(r.diverged.isEmpty(), "no divergence");
            Check.ok(r.consistent, "consistent");
        });
        Check.test("the trace is inconsistent with the new table (it was recorded under the old one)", () -> {
            PolicyReplay.Report r = PolicyReplay.run(Check.read(TRACE), port, newT, oldT);
            Check.ok(!r.consistent, "new table does not reproduce the recorded trace");
            Check.eq(1L, r.mismatches.get(0).get("index"), "step 1: the new table has a hostActive rule, the old one did not");
            boolean handoff = false;
            for (Map<String, Object> m : r.mismatches) {
                if (Long.valueOf(4).equals(m.get("index")) && ((java.util.List<?>) m.get("fields")).contains("after")) handoff = true;
            }
            Check.ok(handoff, "step 4 (the handoff) differs in its resulting state: " + r.mismatches);
        });
        Check.test("binary ring recorded live replays the same way", () -> {
            PolicyTrace ring = PolicyTrace.inMemory(PolicyTrace.DEFAULT_CAPACITY);
            ImeHarness h = new ImeHarness(PolicySlot.fixed(oldT), null, ring);
            h.onHostAttached(true);
            h.onHostActive(true);
            h.onShellVisible(true);
            h.onRemoteImeRequest(true);
            h.onHostWindowFocus(false);
            h.onImeInsets(true);
            Check.eq("IDLE", h.state(), "old table flashed");
            PolicyReplay.Report r = PolicyReplay.run(ring.snapshot(), port, oldT, newT);
            Check.ok(r.consistent, "ring consistent: " + r.mismatches);
            Check.eq(6, r.steps, "steps");
            Check.eq(4, r.firstDivergence, "divergence");
            Check.ok(revokesOnHandoff(r.recorded) && !revokesOnHandoff(r.candidate), "flash only under the old table");
        });
        Check.test("wrapped ring seeds the state from its first record", () -> {
            PolicyTrace ring = PolicyTrace.inMemory(4);
            ImeHarness h = new ImeHarness(PolicySlot.fixed(newT), null, ring);
            h.onShellVisible(true);
            h.onRemoteImeRequest(true);
            h.onImeInsets(true);       // SHOWN
            h.onHostWindowFocus(false);
            h.onHostWindowFocus(true); // release
            h.onShellVisible(true);
            PolicyReplay.Report r = PolicyReplay.run(ring.snapshot(), port, newT, newT);
            Check.eq(4, r.steps, "last 4 records");
            Check.ok(r.seeded.startsWith("ring-wrapped"), r.seeded);
            Check.eq("REQUESTED", r.recorded.get(0).before, "seeded from record 2");
        });
        Check.test("hostile traces are rejected, never thrown", () -> {
            String[] bad = {"", "[]", "{\"schema\":\"x\"}", "{\"schema\":\"haipro.policy-trace/1\",\"port\":\"other\",\"records\":[]}",
                "{\"schema\":\"haipro.policy-trace/1\",\"port\":\"home.minusone.ime-focus\",\"records\":[{\"event\":\"nope\"}]}",
                "{\"schema\":\"haipro.policy-trace/1\",\"port\":\"home.minusone.ime-focus\",\"records\":[{\"event\":\"imeInsets\",\"rule\":\"x\"}]}"};
            for (String b : bad) {
                try {
                    PolicyReplay.run(Check.utf8(b), port, oldT, newT);
                    throw new AssertionError("accepted " + b);
                } catch (com.haipro.live.policy.PolicyRejected expected) {
                    // ok
                }
            }
            byte[] ring = PolicyTrace.inMemory(8).snapshot();
            ring[16] = 0x7f; // capacity beyond the buffer
            try {
                PolicyReplay.run(ring, port, oldT, newT);
                throw new AssertionError("accepted a truncated ring");
            } catch (com.haipro.live.policy.PolicyRejected expected) {
                // ok
            }
        });
        Check.finish("ReplayTest");
    }
}
