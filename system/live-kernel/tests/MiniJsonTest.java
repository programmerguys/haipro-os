// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyRejected;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** The bounded strict JSON reader and the canonical writer. */
public final class MiniJsonTest {
    static Object p(String s) throws PolicyRejected { return MiniJson.parse(s.getBytes(StandardCharsets.UTF_8), 1 << 20); }

    static String code(byte[] b) {
        try {
            MiniJson.parse(b, 1 << 20);
            return null;
        } catch (PolicyRejected r) {
            return r.code;
        }
    }

    static String code(String s) { return code(s.getBytes(StandardCharsets.UTF_8)); }

    public static void main(String[] args) {
        Check.test("values", () -> {
            Map<?, ?> m = (Map<?, ?>) p(" {\"a\":[1,-2,3.5,1e2,true,false,null,\"x\"]} ");
            List<?> a = (List<?>) m.get("a");
            Check.eq(1L, a.get(0), "long");
            Check.eq(-2L, a.get(1), "negative");
            Check.eq(3.5, a.get(2), "double");
            Check.eq(100.0, a.get(3), "exponent is a double");
            Check.eq(Boolean.TRUE, a.get(4), "true");
            Check.ok(a.get(6) == MiniJson.NULL, "null");
            Check.eq(Long.MAX_VALUE, p(String.valueOf(Long.MAX_VALUE)), "max long");
            Check.eq(Long.MIN_VALUE, p(String.valueOf(Long.MIN_VALUE)), "min long");
        });
        Check.test("escapes and surrogate pairs", () -> {
            Check.eq("\"\\/\b\f\n\r\t\u00e9", p("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\""), "escapes");
            Check.eq("\ud83d\ude00", p("\"\\ud83d\\ude00\""), "escaped pair");
            Check.eq("\ud83d\ude00", p("\"\ud83d\ude00\""), "raw 4-byte UTF-8");
            Check.eq("负一屏", p("\"负一屏\""), "CJK");
        });
        Check.test("refusals", () -> {
            String[][] cases = {
                {"", "POLICY_JSON_INVALID"}, {"{", "POLICY_JSON_INVALID"}, {"{\"a\":1,}", "POLICY_JSON_INVALID"},
                {"[1,]", "POLICY_JSON_INVALID"}, {"{\"a\":1}x", "POLICY_JSON_INVALID"}, {"{'a':1}", "POLICY_JSON_INVALID"},
                {"{\"a\":1,\"a\":2}", "POLICY_JSON_INVALID"}, {"01", "POLICY_JSON_INVALID"}, {".5", "POLICY_JSON_INVALID"},
                {"1.", "POLICY_JSON_INVALID"}, {"1e", "POLICY_JSON_INVALID"}, {"NaN", "POLICY_JSON_INVALID"},
                {"Infinity", "POLICY_JSON_INVALID"}, {"9223372036854775808", "POLICY_JSON_INVALID"},
                {"1e400", "POLICY_JSON_INVALID"}, {"-1e400", "POLICY_JSON_INVALID"}, {"\"\\ud800\"", "POLICY_JSON_INVALID"},
                {"\"\\udc00\"", "POLICY_JSON_INVALID"}, {"\"\\ud800\\u0041\"", "POLICY_JSON_INVALID"},
                {"\"\\x\"", "POLICY_JSON_INVALID"}, {"\"\\u12\"", "POLICY_JSON_INVALID"}, {"\"a\u0001\"", "POLICY_JSON_INVALID"},
                {"\ufeff{}", "POLICY_JSON_INVALID"}, {"/*c*/{}", "POLICY_JSON_INVALID"}, {"tru", "POLICY_JSON_INVALID"},
                {"\"" + "a".repeat(MiniJson.MAX_STRING_CHARS + 1) + "\"", "POLICY_LIMIT"},
                {"1" + "0".repeat(70), "POLICY_JSON_INVALID"},
                {"[[[[[[[[1]]]]]]]]", null}, {"[[[[[[[[[1]]]]]]]]]", "POLICY_LIMIT"},
            };
            for (String[] c : cases) Check.eq(c[1], code(c[0]), "parse " + (c[0].length() > 30 ? c[0].substring(0, 30) + "…" : c[0]));
        });
        Check.test("malformed UTF-8 is refused", () -> {
            byte[][] bad = {
                {'"', (byte) 0xff, '"'}, {'"', (byte) 0xc0, (byte) 0xaf, '"'}, {'"', (byte) 0xed, (byte) 0xa0, (byte) 0x80, '"'},
                {'"', (byte) 0xe4, (byte) 0xb8, '"'}, {'"', (byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80, '"'},
                {(byte) 0xff, (byte) 0xfe, '{', 0, '}', 0},
            };
            for (byte[] b : bad) Check.eq("POLICY_JSON_INVALID", code(b), "bad UTF-8");
        });
        Check.test("deep nesting never recurses past the limit (1,000,000 brackets)", () -> {
            byte[] deep = "[".repeat(1_000_000).getBytes(StandardCharsets.UTF_8);
            Check.eq("POLICY_LIMIT", code(deep), "deep");
            Check.eq("POLICY_TOO_LARGE", MiniJsonTest.tooLarge(deep), "over the byte limit");
        });
        Check.test("canonical: sorted keys, no whitespace, exact decimals, deterministic", () -> {
            Object v = p("{ \"b\": [1, 2.50, -0.0, 1e2, 0.1], \"a\": {\"y\": \"\\u0001\", \"x\": \"负\"} }");
            String c = new String(MiniJson.canonical(v), StandardCharsets.UTF_8);
            Check.eq("{\"a\":{\"x\":\"负\",\"y\":\"\\u0001\"},\"b\":[1,2.5,0,100,0.1000000000000000055511151231257827021181583404541015625]}", c, "canonical");
            Check.eq(c, new String(MiniJson.canonical(p(c)), StandardCharsets.UTF_8), "idempotent");
        });
        Check.finish("MiniJsonTest");
    }

    static String tooLarge(byte[] b) {
        try {
            MiniJson.parse(b, 65536);
            return null;
        } catch (PolicyRejected r) {
            return r.code;
        }
    }
}
