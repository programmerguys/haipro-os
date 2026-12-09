// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.DecisionTable;
import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PortSpec;
import java.util.HashMap;
import java.util.Map;

/** The other two table kinds: typed bounded params, ordered decision rows. */
public final class ParamsDecisionTest {
    static final String PARAMS_PORT = "{\"schema\":\"haipro.policy-port/1\",\"id\":\"agent.touch-handoff\",\"abi\":1,\"host\":\"agent\",\"kind\":\"params\","
        + "\"params\":{\"slopScale\":{\"type\":\"float\",\"min\":0.25,\"max\":4.0,\"default\":1.0},"
        + "\"maxPointers\":{\"type\":\"int\",\"min\":1,\"max\":10,\"default\":2},"
        + "\"enabled\":{\"type\":\"bool\",\"default\":true},"
        + "\"mode\":{\"type\":\"string\",\"values\":[\"soft\",\"hard\"],\"default\":\"soft\"}}}";
    static final String DECISION_PORT = "{\"schema\":\"haipro.policy-port/1\",\"id\":\"systemui.island.lock-exposure\",\"abi\":1,\"host\":\"systemui\",\"kind\":\"decision\","
        + "\"decision\":{\"inputs\":{\"enabled\":\"bool\",\"tier\":\"int\",\"secret\":\"bool\",\"source\":\"string\"},\"outputs\":[\"FULL\",\"REDACTED\",\"HIDDEN\"]}}";

    static String params(String body) {
        return "{\"schema\":\"haipro.policy/1\",\"id\":\"agent.touch-handoff\",\"kind\":\"params\",\"port\":{\"id\":\"agent.touch-handoff\",\"abi\":1},\"params\":" + body + "}";
    }

    static String decision(String body) {
        return "{\"schema\":\"haipro.policy/1\",\"id\":\"systemui.island.lock-exposure\",\"kind\":\"decision\",\"port\":{\"id\":\"systemui.island.lock-exposure\",\"abi\":1},\"decision\":" + body + "}";
    }

    static Map<String, Object> in(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    public static void main(String[] args) throws Exception {
        PortSpec pp = PortSpec.parse(Check.utf8(PARAMS_PORT));
        PortSpec dp = PortSpec.parse(Check.utf8(DECISION_PORT));
        Check.test("params: values, defaults for omitted keys", () -> {
            ParamsView v = new ParamsView(PolicySlot.fixed(pp, Check.utf8(params("{\"slopScale\":1.5,\"mode\":\"hard\"}"))));
            Check.eq(1.5, v.number("slopScale"), "slopScale");
            Check.eq(2.0, v.number("maxPointers"), "default int");
            Check.eq(true, v.bool("enabled"), "default bool");
            Check.eq("hard", v.text("mode"), "string");
            try {
                v.number("nope");
                throw new AssertionError("unknown key accepted");
            } catch (IllegalArgumentException expected) {
                // ok
            }
        });
        Check.test("params: out of range, wrong type, unknown key", () -> {
            String[][] cases = {
                {"{\"slopScale\":4.01}", "POLICY_PARAM_RANGE"}, {"{\"slopScale\":0.1}", "POLICY_PARAM_RANGE"},
                {"{\"maxPointers\":11}", "POLICY_PARAM_RANGE"}, {"{\"maxPointers\":2.5}", "POLICY_PARAM_RANGE"},
                {"{\"enabled\":1}", "POLICY_PARAM_RANGE"}, {"{\"mode\":\"medium\"}", "POLICY_PARAM_RANGE"},
                {"{\"bogus\":1}", "POLICY_FIELD_UNKNOWN"}, {"{\"slopScale\":4}", null},
            };
            for (String[] c : cases) Check.eq(c[1], Check.rejects(Check.utf8(params(c[0])), pp), c[0]);
        });
        Check.test("decision: first matching row wins; suffix conditions; default", () -> {
            DecisionTable d = new DecisionTable(PolicySlot.fixed(dp, Check.utf8(decision(
                "{\"rows\":[{\"if\":{\"enabled\":false},\"out\":\"HIDDEN\"},{\"if\":{\"tierBelow\":4},\"out\":\"FULL\"},"
                    + "{\"if\":{\"secret\":true},\"out\":\"HIDDEN\"},{\"if\":{\"sourceIn\":[\"call\",\"timer\"],\"tierAtLeast\":4},\"out\":\"REDACTED\"},"
                    + "{\"if\":{\"sourceNot\":\"music\"},\"out\":\"HIDDEN\"}],\"default\":\"FULL\"}"))));
            Check.eq("HIDDEN", d.decide(in("enabled", false, "tier", 1)), "disabled");
            Check.eq("FULL", d.decide(in("enabled", true, "tier", 3, "secret", true)), "low tier before secret");
            Check.eq("HIDDEN", d.decide(in("enabled", true, "tier", 5, "secret", true)), "secret");
            Check.eq("REDACTED", d.decide(in("enabled", true, "tier", 5, "secret", false, "source", "call")), "In + AtLeast");
            Check.eq("FULL", d.decide(in("enabled", true, "tier", 5, "secret", false, "source", "music")), "default");
            Check.eq("FULL", d.decide(in("tier", "five")), "wrong-typed and missing inputs make conditions false");
            Check.eq("FULL", d.decide(null), "no inputs");
        });
        Check.test("decision: refused shapes", () -> {
            String[][] cases = {
                {"{\"rows\":[],\"default\":\"MAYBE\"}", "POLICY_ARG_INVALID"},
                {"{\"rows\":[{\"if\":{\"colour\":1},\"out\":\"FULL\"}],\"default\":\"FULL\"}", "POLICY_FIELD_UNKNOWN"},
                {"{\"rows\":[{\"if\":{\"secretBelow\":1},\"out\":\"FULL\"}],\"default\":\"FULL\"}", "POLICY_ARG_INVALID"},
                {"{\"rows\":[{\"if\":{\"tier\":true},\"out\":\"FULL\"}],\"default\":\"FULL\"}", "POLICY_ARG_INVALID"},
                {"{\"rows\":[{\"out\":\"FULL\",\"why\":1}],\"default\":\"FULL\"}", "POLICY_FIELD_UNKNOWN"},
                {"{\"rows\":[]}", "POLICY_JSON_INVALID"},
            };
            for (String[] c : cases) Check.eq(c[1], Check.rejects(Check.utf8(decision(c[0])), dp), c[0]);
        });
        Check.test("kind readers refuse other kinds", () -> {
            try {
                new ParamsView(Check.newSlot());
                throw new AssertionError("accepted");
            } catch (IllegalArgumentException expected) {
                // ok
            }
            try {
                new com.haipro.live.policy.FsmMachine(PolicySlot.fixed(pp, Check.utf8(params("{}"))), (o, a) -> {}, null, null);
                throw new AssertionError("accepted");
            } catch (IllegalArgumentException expected) {
                // ok
            }
        });
        Check.finish("ParamsDecisionTest");
    }
}
