// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * DoD ④: the malformed corpus is refused with the expected codes, and {@link PolicyParser#parse} throws nothing
 * but {@link PolicyRejected} on anything: every truncation of a valid table, 50,000 random byte mutations, deep
 * nesting, long strings. Plus the accepted shapes and digest stability.
 */
public final class PolicyParserTest {
    static PortSpec port;

    /** Parses and returns the code, or null; any throwable other than PolicyRejected fails the test. */
    static String outcome(byte[] b) {
        try {
            PolicyParser.parse(b, port);
            return null;
        } catch (PolicyRejected r) {
            if (Arrays.asList(PolicyRejected.CODES).indexOf(r.code) < 0) throw new AssertionError("unknown code " + r.code);
            return r.code;
        } catch (Throwable t) {
            throw new AssertionError("parse threw " + t + " for " + new String(b, 0, Math.min(b.length, 80), StandardCharsets.ISO_8859_1), t);
        }
    }

    public static void main(String[] args) {
        port = Check.imePort();
        Check.test("both ime-focus tables parse; 16 and 14 rules", () -> {
            PolicyTable n = Check.newTable(port), o = Check.oldTable(port);
            Check.eq(16, n.ruleCount(), "new rules");
            Check.eq(14, o.ruleCount(), "old rules");
            Check.eq(Arrays.asList("IDLE", "REQUESTED", "SHOWN"), n.states(), "states");
            Check.eq("负一屏软键盘焦点", n.title, "title");
            Check.eq(0L, n.seq, "unstamped");
            Check.eq("auto", n.trialMode, "trial");
            Check.eq(3000, n.trialMs, "trial ms");
        });
        Check.test("malformed corpus: every file refused with its expected code", () -> {
            Path dir = Check.spec().resolve("fixtures/malformed");
            Map<String, Object> m = cast(MiniJson.parse(Check.read("fixtures/malformed.expected.json"), 1 << 20));
            Map<String, Object> expected = cast(m.get("expected"));
            TreeSet<String> files;
            try (Stream<Path> s = Files.list(dir)) {
                files = s.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
            }
            Check.eq(new TreeSet<>(expected.keySet()), files, "every corpus file is listed, every listed file exists");
            long json = files.stream().filter(f -> f.endsWith(".json")).count();
            Check.ok(json >= 40, "at least 40 .json fixtures: " + json);
            int n = 0;
            for (String f : files) {
                Check.eq(expected.get(f), outcome(Files.readAllBytes(dir.resolve(f))), f);
                n++;
            }
            System.out.printf("       %d fixtures (%d .json, %d non-UTF-8 .bin)%n", n, json, n - json);
        });
        Check.test("every rejection code except QUARANTINED (a host decision) appears in the corpus", () -> {
            Map<String, Object> expected = cast(cast(MiniJson.parse(Check.read("fixtures/malformed.expected.json"), 1 << 20)).get("expected"));
            for (String c : PolicyRejected.CODES) {
                if (c.equals(PolicyRejected.QUARANTINED) || c.equals(PolicyRejected.PARAM_RANGE)) continue; // PARAM_RANGE: ParamsDecisionTest
                Check.ok(expected.containsValue(c), "corpus covers " + c);
            }
        });
        Check.test("every truncation of a valid table is refused, never thrown", () -> {
            byte[] good = Check.read("tables/home.minusone.ime-focus.json");
            int refused = 0;
            for (int i = 0; i < good.length - 1; i++) if (outcome(Arrays.copyOf(good, i)) != null) refused++;
            Check.eq(good.length - 1, refused, "all prefixes refused");
        });
        Check.test("50,000 random byte mutations: only PolicyRejected or a valid table", () -> {
            byte[] good = Check.read("tables/home.minusone.ime-focus.json");
            Random rnd = new Random(0xA1);
            byte[] alphabet = "{}[]\":,\\0123456789-.eEtrufalsn \n\ud800".getBytes(StandardCharsets.UTF_8);
            int accepted = 0;
            for (int i = 0; i < 50_000; i++) {
                byte[] b = good.clone();
                int edits = 1 + rnd.nextInt(4);
                for (int e = 0; e < edits; e++) {
                    int at = rnd.nextInt(b.length);
                    switch (rnd.nextInt(3)) {
                        case 0: b[at] = (byte) rnd.nextInt(256); break;
                        case 1: b[at] = alphabet[rnd.nextInt(alphabet.length)]; break;
                        default: b = splice(b, at, rnd);
                    }
                }
                if (outcome(b) == null) accepted++;
            }
            System.out.printf("       %d of 50000 mutants still valid (whitespace / meta edits)%n", accepted);
        });
        Check.test("adversarial sizes: 1M brackets, 60k brackets, 60k-char string, 64 KiB + 1", () -> {
            Check.eq("POLICY_TOO_LARGE", outcome("[".repeat(1_000_000).getBytes(StandardCharsets.UTF_8)), "1M");
            Check.eq("POLICY_LIMIT", outcome("{\"a\":".repeat(12_000).getBytes(StandardCharsets.UTF_8)), "60k object nesting");
            Check.eq("POLICY_LIMIT", outcome(("\"" + "x".repeat(60_000) + "\"").getBytes(StandardCharsets.UTF_8)), "long string");
            Check.eq("POLICY_TOO_LARGE", outcome(new byte[PolicyParser.MAX_BYTES + 1]), "64 KiB + 1");
            Check.eq("POLICY_JSON_INVALID", outcome(null), "null input");
        });
        Check.test("digest ignores whitespace, key order and the bus stamp; changes with any rule", () -> {
            PolicyTable n = Check.newTable(port);
            byte[] reformatted = Check.utf8(MiniJson.write(MiniJson.parse(n.bytes(), 1 << 20), -1));
            Check.eq(n.digest, Check.table(port, reformatted).digest, "compact");
            String s = Check.text("tables/home.minusone.ime-focus.json").trim();
            String stamped = s.substring(0, s.length() - 1) + ", \"bus\": {\"seq\": 42, \"atMs\": 1, \"origin\": \"agent:x\", \"trial\": {\"mode\": \"pin\", \"ms\": 500}, \"note\": \"n\"}}";
            PolicyTable st = Check.table(port, Check.utf8(stamped));
            Check.eq(n.digest, st.digest, "bus ignored");
            Check.eq(42L, st.seq, "seq");
            Check.ok(st.pinned() && st.trialMs == 500, "trial");
            String withDigest = s.substring(0, s.length() - 1) + ", \"bus\": {\"seq\": 1, \"digest\": \"" + n.digest + "\"}}";
            Check.eq(n.digest, Check.table(port, Check.utf8(withDigest)).digest, "matching bus.digest accepted");
            Check.ok(!Check.oldTable(port).digest.equals(n.digest), "old != new");
            Check.eq(64, n.digest.length(), "sha-256 hex");
        });
        Check.test("state + stateNot combine as a set difference", () -> {
            String s = Check.text("tables/home.minusone.ime-focus.json").replace(
                "{ \"on\": \"surfaceLost\", \"if\": { \"stateNot\": \"IDLE\" },",
                "{ \"on\": \"surfaceLost\", \"if\": { \"state\": [\"REQUESTED\", \"SHOWN\"], \"stateNot\": \"SHOWN\" },");
            PolicyTable t = Check.table(port, Check.utf8(s));
            ImeHarness h = new ImeHarness(com.haipro.live.policy.PolicySlot.fixed(t));
            h.onShellVisible(true);
            h.onRemoteImeRequest(true);
            h.onImeInsets(true);
            h.log.clear();
            h.onSurfaceLost();
            Check.eq("SHOWN", h.state(), "SHOWN excluded");
            Check.ok(h.log.isEmpty(), "no ops");
        });
        Check.test("port specs: valid, and refused shapes", () -> {
            byte[] p = Check.read("ports/home.minusone.ime-focus.json");
            Check.eq("home.minusone.ime-focus", PortSpec.parse(p).id, "id");
            String good = new String(p, StandardCharsets.UTF_8);
            String[][] bad = {
                {good.replace("\"abi\": 1", "\"abi\": 0"), "POLICY_ARG_INVALID"},
                {good.replace("haipro.policy-port/1", "haipro.policy-port/9"), "POLICY_SCHEMA_UNSUPPORTED"},
                {good.replace("\"kind\": \"fsm\"", "\"kind\": \"lua\""), "POLICY_SCHEMA_UNSUPPORTED"},
                {good.replace("\"surfaceLost\": \"none\"", "\"surfaceLost\": \"float\""), "POLICY_ARG_INVALID"},
                {good.replace("\"rules\": 128", "\"rules\": 999"), "POLICY_LIMIT"},
                {good.replace("\"id\": \"home.minusone.ime-focus\"", "\"id\": \"Home..x\""), "POLICY_ARG_INVALID"},
                {good.replace("\"host\": \"agent\",", "\"host\": \"agent\", \"extra\": 1,"), "POLICY_FIELD_UNKNOWN"},
                {good.replace("[\"IDLE\", \"REQUESTED\", \"SHOWN\"]", "[\"IDLE\", \"IDLE\"]"), "POLICY_ARG_INVALID"},
            };
            for (String[] b : bad) {
                String code = null;
                try {
                    PortSpec.parse(Check.utf8(b[0]));
                } catch (PolicyRejected r) {
                    code = r.code;
                }
                Check.eq(b[1], code, "port refusal");
            }
        });
        Check.test("event and op indexes do not depend on key order", () -> {
            String good = Check.text("ports/home.minusone.ime-focus.json");
            String reordered = good.replace("\"remoteImeRequest\": \"bool\", \"imeInsets\": \"bool\"", "\"imeInsets\": \"bool\", \"remoteImeRequest\": \"bool\"");
            Check.ok(!reordered.equals(good), "fixture changed");
            PortSpec a = PortSpec.parse(Check.utf8(good)), b = PortSpec.parse(Check.utf8(reordered));
            for (String e : new String[] {"remoteImeRequest", "imeInsets", "surfaceLost"}) Check.eq(a.eventIndex(e), b.eventIndex(e), e);
            Check.eq(-1, a.eventIndex("nope"), "unknown event");
            Check.eq(-1, a.opIndex("nope"), "unknown op");
        });
        Check.finish("PolicyParserTest");
    }

    static byte[] splice(byte[] b, int at, Random rnd) {
        int len = rnd.nextInt(Math.min(64, b.length - at) + 1);
        if (rnd.nextBoolean()) {
            byte[] out = new byte[b.length - len];
            System.arraycopy(b, 0, out, 0, at);
            System.arraycopy(b, at + len, out, at, b.length - at - len);
            return out;
        }
        byte[] out = new byte[b.length + len];
        System.arraycopy(b, 0, out, 0, at);
        int src = rnd.nextInt(b.length - len + 1);
        System.arraycopy(b, src, out, at, len);
        System.arraycopy(b, at, out, at + len, b.length - at);
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }
}
