// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import static org.agentos.lab.PolicyBusHarness.*;

import com.haipro.live.policy.FsmMachine;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PR A3, the {@code policy/*} actions as the {@code haipro} op sees them: every action through
 * {@link LivePolicyActions#control}, the family loaded by {@link LiveOsFamilies} from the real class, malformed input
 * answered with a code only, and trace/replay over a real keyboard session recorded by a host.
 */
public final class LivePolicyActionsTest {
    static JSONObject call(LivePolicyActions a, String action, JSONObject spec) throws Exception {
        return a.control(action, spec, "conv-1");
    }

    /** The refusal's message for a call that must fail; asserts it is a code (plus detail), nothing else. */
    static String refusal(LivePolicyActions a, String action, JSONObject spec) {
        try {
            a.control(action, spec, "conv-1");
        } catch (LivePolicyBus.Failure f) {
            String m = f.getMessage();
            check(m.matches("[A-Z][A-Z_]+(: .*)?"), "a code, then a detail: " + m);
            check(!m.contains("Exception") && !m.contains("org.agentos.lab."), "no class names: " + m);
            return f.code;
        } catch (Exception other) {
            throw new AssertionError(action + " " + spec + " threw " + other, other);
        }
        throw new AssertionError(action + " " + spec + " did not fail");
    }

    static JSONObject o(String json) { return new JSONObject(json); }

    public static void main(String[] args) throws Exception {
        test("decision trace + replay use the named table and have no side effects", () -> {
            try (Rig r = new Rig("notch-decisions", true, true)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                String id = "fusion.notch.admission";
                JSONObject read = new JSONObject().put("id", id).put("host", "agent");
                eq("TRACE_INCOMPLETE", refusal(a, "policy/trace", read), "no trace yet");
                Path path = r.agentDir.resolve(".trace/" + id + ".decisions.json");
                Files.createDirectories(path.getParent());
                byte[] fixture = Files.readAllBytes(SPEC.resolve("../live-capability/fixtures/notch-decision.json"));
                Files.write(path, fixture);
                JSONObject trace = call(a, "policy/trace", new JSONObject(read.toString()).put("limit", 1));
                eq(3, trace.getInt("total"), "total retained");
                eq(1, trace.getJSONArray("records").length(), "limit");
                eq("reveal", trace.getJSONArray("records").getJSONObject(0).getString("origin"), "synthetic source");
                JSONObject table = new JSONObject(text(Files.readAllBytes(SPEC.resolve("tables/" + id + ".json"))));
                JSONObject request = new JSONObject(read.toString()).put("table", table).put("traceId", "0000000000000001-1");
                JSONObject same = call(a, "policy/replay", request);
                check(same.getBoolean("consistent") && same.getInt("steps") == 1, "single decision replay");
                eq(-1, same.getInt("firstDivergence"), "same output");
                table.getJSONObject("decision").put("rows", new JSONArray());
                JSONObject diff = call(a, "policy/replay", request);
                eq(0, diff.getInt("firstDivergence"), "changes under candidate");
                check(!Files.exists(r.root.resolve("tables/" + id + ".json")) && java.util.Arrays.equals(fixture, Files.readAllBytes(path)), "replay only reads");
                eq("TRACE_INCOMPLETE", refusal(a, "policy/replay", request.put("traceId", "expired")), "overwritten record");
                request.remove("traceId");
                JSONObject stale = new JSONObject(text(fixture));
                stale.getJSONArray("records").getJSONObject(0).put("digest", "0".repeat(64));
                Files.write(path, utf8(stale.toString()));
                eq("TRACE_INCOMPLETE", refusal(a, "policy/replay", request), "never fall back to newest table");
            }
        });
        test("the family loads by name through LiveOsFamilies and serves policy/* (production constructor)", () -> {
            Path haipro = fresh("family").resolve("haipro");
            Files.createDirectories(haipro);
            LiveOsFamilies.resetForTest();
            LiveOsFamilies.install(haipro.toFile());
            check(LiveOsFamilies.installed().contains("policy/"), "policy/ installed: " + LiveOsFamilies.installed());
            JSONObject ports = LiveOsFamilies.dispatch("policy/ports", new JSONObject(), "c");
            // Ports are listed by id; since Fusion FM-0 the fusion.* ports sort before the IME port.
            JSONObject ime = null;
            for (int i = 0; i < ports.getJSONArray("ports").length(); i++)
                if (IME.equals(ports.getJSONArray("ports").getJSONObject(i).getString("id"))) ime = ports.getJSONArray("ports").getJSONObject(i);
            check(ime != null, "compiled ports include " + IME);
            eq("agent", ime.getString("host"), "host");
            // The production host list points at /data/user/0/…: absent on a Mac, so the put is pending.
            JSONObject put = LiveOsFamilies.dispatch("policy/put", new JSONObject().put("table", text(variant(imeTable(), "fam"))), "c");
            eq(1L, put.getLong("seq"), "stamped");
            eq("pending", put.getJSONObject("hosts").getJSONObject("agent").getString("state"), "pending host");
            check(new File(haipro.toFile(), "policy/tables/" + IME + ".json").isFile(), "truth under <haipro>/policy");
            Map<String, Object> truth = json(read(haipro.resolve("policy/tables/" + IME + ".json")));
            eq("broker:c", map(truth.get("bus")).get("origin"), "origin names the caller");
            LiveOsFamilies.resetForTest();
        });

        test("ports, list, get, lint, status: shapes", () -> {
            try (Rig r = new Rig("actions-reads", true, true)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                eq(3, call(a, "policy/ports", null).getJSONArray("ports").length(), "three ports");
                JSONObject lint = call(a, "policy/lint", new JSONObject().put("table", new JSONObject(text(pre143()))));
                eq(true, lint.getBoolean("ok"), "lint ok (object form)");
                eq(14, lint.getInt("rules"), "pre143 has 14 rules");
                JSONObject bad = call(a, "policy/lint", new JSONObject().put("table", "{\"schema\":\"haipro.policy/1\",\"id\":\"" + IME + "\",\"kind\":\"fsm\"}"));
                eq(false, bad.getBoolean("ok"), "lint refusal is a result, not an error");
                check(bad.getString("code").startsWith("POLICY_"), "with a code: " + bad);
                JSONObject put = call(a, "policy/put", new JSONObject().put("table", text(pre143())).put("note", "act").put("trialMs", 1000));
                eq(1, put.getInt("seq"), "put");
                eq(1000, put.getJSONObject("trial").getInt("ms"), "trialMs passed through");
                JSONObject got = call(a, "policy/get", new JSONObject().put("id", IME));
                eq("bus", got.getString("source"), "source");
                eq(1, got.getJSONObject("table").getJSONObject("bus").getInt("seq"), "the stamped table");
                eq(1, got.getJSONArray("history").getInt(0), "history");
                JSONObject list = call(a, "policy/list", null);
                JSONObject row = list.getJSONArray("tables").getJSONObject(0);
                eq(IME, row.getString("id"), "list row");
                check(row.getJSONObject("hosts").has("agent"), "per-host state");
                r.awaitActive(1);
                JSONObject st = call(a, "policy/status", new JSONObject().put("id", IME));
                eq(true, st.getJSONArray("tables").getJSONObject(0).getJSONObject("hosts").getJSONObject("agent").getBoolean("inSync"), "in sync");
                JSONObject all = call(a, "policy/status", null);
                eq(3, all.getJSONArray("tables").length(), "status of every port");
            }
        });

        test("revert and reset through the actions", () -> {
            try (Rig r = new Rig("actions-revert", true, true)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                call(a, "policy/put", new JSONObject().put("table", text(variant(imeTable(), "a"))));
                call(a, "policy/put", new JSONObject().put("table", text(variant(imeTable(), "b"))));
                JSONObject rv = call(a, "policy/revert", new JSONObject().put("id", IME));
                eq(3, rv.getInt("seq"), "new seq");
                eq(1, rv.getInt("revertedTo"), "to 1");
                JSONObject rv2 = call(a, "policy/revert", new JSONObject().put("id", IME).put("to", 2));
                eq(4, rv2.getInt("seq"), "explicit to");
                JSONObject rs = call(a, "policy/reset", new JSONObject().put("id", IME));
                eq("reset", rs.getJSONObject("hosts").getJSONObject("agent").getString("state"), "reset acked");
            }
        });

        test("malformed input answers a code only (each case), never a class name or stack", () -> {
            try (Rig r = new Rig("actions-malformed", true, false)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                Object[][] cases = {
                    {"policy/put", o("{}"), "POLICY_ARG_INVALID"},
                    {"policy/put", o("{\"table\":42}"), "POLICY_ARG_INVALID"},
                    {"policy/put", o("{\"table\":\"{not json\"}"), "POLICY_JSON_INVALID"},
                    {"policy/put", o("{\"table\":\"[]\"}"), "POLICY_ID_MISMATCH"},
                    {"policy/put", o("{\"table\":{\"schema\":\"haipro.policy/1\",\"id\":\"nope.port\"}}"), "POLICY_PORT_UNKNOWN"},
                    {"policy/put", o("{\"table\":{\"schema\":\"haipro.policy/1\",\"id\":\"../../etc\"}}"), "POLICY_ARG_INVALID"},
                    {"policy/put", o("{\"table\":{\"schema\":\"haipro.policy/1\",\"id\":\"" + IME + "\",\"kind\":\"fsm\",\"port\":{\"id\":\"" + IME + "\",\"abi\":2}}}"), "POLICY_PORT_ABI"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("trialMode", "yolo"), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("trialMs", 5), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("trialMs", 1.5), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("trialMs", 99999999999L), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("note", 7), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("note", "x".repeat(600)), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", text(imeTable())).put("force", true), "POLICY_ARG_INVALID"},
                    {"policy/put", new JSONObject().put("table", "x".repeat(70_000)), "POLICY_TOO_LARGE"},
                    {"policy/get", o("{}"), "POLICY_ARG_INVALID"},
                    {"policy/get", o("{\"id\":\"" + IME + "\",\"seq\":\"abc\"}"), "POLICY_ARG_INVALID"},
                    {"policy/get", o("{\"id\":\"" + IME + "\",\"seq\":0}"), "POLICY_ARG_INVALID"},
                    {"policy/get", o("{\"id\":\"" + IME + "\",\"seq\":77}"), "POLICY_SEQ_UNKNOWN"},
                    {"policy/get", o("{\"id\":\"no.such\"}"), "POLICY_PORT_UNKNOWN"},
                    {"policy/get", o("{\"id\":\"a/b\"}"), "POLICY_ARG_INVALID"},
                    {"policy/revert", o("{\"id\":\"" + IME + "\"}"), "POLICY_SEQ_UNKNOWN"},
                    {"policy/revert", o("{\"id\":\"" + IME + "\",\"to\":-3}"), "POLICY_ARG_INVALID"},
                    {"policy/reset", o("{}"), "POLICY_ARG_INVALID"},
                    {"policy/status", o("{\"id\":5}"), "POLICY_ARG_INVALID"},
                    {"policy/ports", o("{\"x\":1}"), "POLICY_ARG_INVALID"},
                    {"policy/list", o("{\"x\":1}"), "POLICY_ARG_INVALID"},
                    {"policy/lint", o("{}"), "POLICY_ARG_INVALID"},
                    {"policy/trace", o("{\"id\":\"" + IME + "\"}"), "POLICY_ARG_INVALID"},
                    {"policy/trace", o("{\"id\":\"" + IME + "\",\"host\":\"mars\"}"), "POLICY_HOST_UNKNOWN"},
                    {"policy/trace", o("{\"id\":\"" + IME + "\",\"host\":\"agent\",\"limit\":0}"), "POLICY_ARG_INVALID"},
                    {"policy/trace", o("{\"id\":\"" + IME + "\",\"host\":\"agent\"}"), "POLICY_TRACE_UNAVAILABLE"},
                    {"policy/replay", o("{\"id\":\"" + IME + "\",\"host\":\"agent\"}"), "POLICY_ARG_INVALID"},
                    {"policy/replay", new JSONObject().put("id", IME).put("host", "agent").put("table", text(imeTable())), "POLICY_TRACE_UNAVAILABLE"},
                };
                for (Object[] c : cases) eq(c[2], refusal(a, (String) c[0], (JSONObject) c[1]), c[0] + " " + c[1]);
                check(!Files.exists(r.root.resolve("tables/" + IME + ".json")), "none of it became truth");
            }
        });

        test("fuzz: 3,000 random argument sets → a result or a code-only refusal; never another exception", () -> {
            try (Rig r = new Rig("actions-fuzz", true, false)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                String[] actions = {"policy/ports", "policy/list", "policy/get", "policy/lint", "policy/put", "policy/revert",
                    "policy/reset", "policy/status", "policy/trace", "policy/replay"};
                String[] keys = {"id", "seq", "table", "trialMode", "trialMs", "note", "to", "host", "limit", "x"};
                Object[] values = {IME, SYS, DEMO, "", "../x", 0, -1, 1, 3.5, Long.MAX_VALUE, true, JSONObject.NULL,
                    new JSONObject(), new JSONArray(), "pin", "auto", "agent", "broker", "system_server", text(pre143()),
                    new JSONObject(text(pre143())), "{\"id\":\"" + IME + "\"}", text(sysTable("{\"slots\":9}")), text(demoTable("z"))};
                Random rnd = new Random(42);
                int ok = 0, refused = 0;
                for (int i = 0; i < 3000; i++) {
                    JSONObject spec = new JSONObject();
                    for (int k = rnd.nextInt(4); k > 0; k--) spec.put(keys[rnd.nextInt(keys.length)], values[rnd.nextInt(values.length)]);
                    String action = actions[rnd.nextInt(actions.length)];
                    try {
                        a.control(action, spec, "fuzz");
                        ok++;
                    } catch (LivePolicyBus.Failure f) {
                        check(f.getMessage().startsWith(f.code) && !f.getMessage().contains("org.agentos.lab."), "code-only: " + f.getMessage());
                        check(!LivePolicyBus.BUS_FAILED.equals(f.code), "no internal failure for " + action + " " + spec + ": " + f.getMessage());
                        refused++;
                    }
                }
                check(ok > 100 && refused > 1000, "both paths exercised: ok " + ok + ", refused " + refused);
            }
        });

        test("trace + replay over a real keyboard session (#142 under the pre-#143 table on the host)", () -> {
            try (Rig r = new Rig("actions-trace", true, true)) {
                LivePolicyActions a = new LivePolicyActions(r.bus, false);
                a.recoverNow();
                call(a, "policy/put", new JSONObject().put("table", text(pre143())).put("trialMode", "pin"));
                r.awaitActive(1);
                FsmMachine m = r.host.machine();
                String[][] session = {{"hostAttached", "1"}, {"hostActive", "1"}, {"shellVisible", "1"}, {"remoteImeRequest", "1"},
                    {"hostWindowFocus", "0"}, {"imeInsets", "1"}, {"imeInsets", "0"}, {"hostWindowFocus", "1"}};
                for (String[] e : session) m.dispatch(e[0], Long.parseLong(e[1]));
                check(r.host.ops.contains("grantEmbeddedFocus:0"), "granted: " + r.host.ops);
                JSONObject tr = call(a, "policy/trace", new JSONObject().put("id", IME).put("host", "agent").put("limit", 100));
                JSONArray recs = tr.getJSONArray("records");
                java.util.List<String> events = new java.util.ArrayList<>();
                for (int i = 0; i < recs.length(); i++) if (!recs.getJSONObject(i).getString("event").startsWith("(")) events.add(recs.getJSONObject(i).getString("event"));
                eq(java.util.Arrays.asList("hostAttached", "hostActive", "shellVisible", "remoteImeRequest", "hostWindowFocus", "imeInsets", "imeInsets", "hostWindowFocus"),
                    events, "the session, decoded with event names");
                JSONObject grant = null, handoff = null;
                for (int i = 0; i < recs.length(); i++) {
                    JSONObject rec = recs.getJSONObject(i);
                    if ("remoteImeRequest".equals(rec.optString("event"))) grant = rec;
                    if ("hostWindowFocus".equals(rec.optString("event")) && handoff == null) handoff = rec;
                }
                eq("REQUESTED", grant.getString("after"), "grant → REQUESTED");
                eq("grantEmbeddedFocus", grant.getJSONArray("ops").getString(0), "op names");
                eq("IDLE", handoff.getString("after"), "the old table takes focus back on the handoff (the #142 flash)");
                JSONObject limited = call(a, "policy/trace", new JSONObject().put("id", IME).put("host", "agent").put("limit", 3));
                eq(3, limited.getJSONArray("records").length(), "limit");
                JSONObject rp = call(a, "policy/replay", new JSONObject().put("id", IME).put("host", "agent").put("table", text(imeTable())));
                eq(1, rp.getInt("recordedSeq"), "recorded against the pre-#143 table the host ran");
                check(rp.getBoolean("consistent"), "the old table reproduces the recording: " + rp);
                check(rp.getInt("firstDivergence") >= 0, "the candidate diverges: " + rp);
                check(rp.getJSONArray("diverged").length() > 0, "diverged steps listed");
                JSONObject first = rp.getJSONArray("diverged").getJSONObject(0);
                eq("hostWindowFocus", first.getString("event"), "they part at the handoff");
                eq("IDLE", first.getJSONObject("recorded").getString("after"), "recorded: focus taken back");
                eq("REQUESTED", first.getJSONObject("candidate").getString("after"), "candidate (#143): keeps the request");
                boolean shown = false;
                for (int i = 0; i < rp.getJSONArray("diverged").length(); i++) {
                    JSONObject d = rp.getJSONArray("diverged").getJSONObject(i);
                    shown |= "imeInsets".equals(d.getString("event")) && "SHOWN".equals(d.getJSONObject("candidate").getString("after"));
                }
                check(shown, "the #143 table shows the keyboard on the insets where the old one had dropped it");
            }
        });

        System.out.println("LivePolicyActionsTest: " + checks + " checks passed");
    }
}
