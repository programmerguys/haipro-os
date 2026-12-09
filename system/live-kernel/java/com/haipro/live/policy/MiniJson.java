// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A bounded, strict JSON reader (RFC 8259) and a canonical writer. The kernel cannot depend on {@code org.json}
 * (absent from a plain JDK) and must never throw anything but {@link PolicyRejected} on hostile input, so it carries
 * its own.
 *
 * <p>Values: {@link Map} (insertion-ordered, unmodifiable), {@link List} (unmodifiable), {@link String}, {@link Long}
 * (integers without fraction or exponent), {@link Double} (anything else; finite only), {@link Boolean}, and
 * {@link #NULL}.
 *
 * <p>Refused, all as {@link PolicyRejected#JSON_INVALID} unless noted: input longer than the caller's byte limit
 * ({@link PolicyRejected#TOO_LARGE}); malformed UTF-8 (overlong forms, encoded surrogates, truncated sequences); a
 * leading byte-order mark; duplicate keys in one object; lone or reversed {@code \\u} surrogates; raw control
 * characters in strings; integers outside {@code long}; numbers that overflow to infinity; non-RFC number forms
 * ({@code 01}, {@code .5}, {@code NaN}); comments; trailing commas; trailing bytes. Nesting deeper than
 * {@link #MAX_DEPTH}, strings longer than {@link #MAX_STRING_CHARS} and containers with more than
 * {@link #MAX_MEMBERS} members are {@link PolicyRejected#LIMIT}. Depth is checked before descending, so recursion is
 * bounded by {@link #MAX_DEPTH} whatever the input.
 */
public final class MiniJson {
    /** JSON {@code null}. */
    public static final Object NULL = new Object() {
        @Override public String toString() { return "null"; }
    };
    /** Containers inside containers: a table is root → fsm → rules → rule → if → flags (6). */
    public static final int MAX_DEPTH = 8;
    public static final int MAX_STRING_CHARS = 8192;
    public static final int MAX_NUMBER_CHARS = 64;
    public static final int MAX_MEMBERS = 65536;

    private final char[] in;
    private int pos;

    private MiniJson(char[] in) {
        this.in = in;
    }

    /** Parses one JSON document of at most {@code maxBytes} UTF-8 bytes. */
    public static Object parse(byte[] utf8, int maxBytes) throws PolicyRejected {
        if (utf8 == null) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "no input");
        if (utf8.length > maxBytes) {
            throw new PolicyRejected(PolicyRejected.TOO_LARGE, utf8.length + " bytes > " + maxBytes);
        }
        char[] chars = decodeUtf8(utf8);
        if (chars.length > 0 && chars[0] == '﻿') {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "byte-order mark");
        }
        MiniJson p = new MiniJson(chars);
        p.skipWs();
        Object value = p.value(0);
        p.skipWs();
        if (p.pos != chars.length) p.fail("trailing content");
        return value;
    }

    private static char[] decodeUtf8(byte[] utf8) throws PolicyRejected {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer out = decoder.decode(ByteBuffer.wrap(utf8));
            char[] chars = new char[out.remaining()];
            out.get(chars);
            return chars;
        } catch (CharacterCodingException e) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "not UTF-8");
        }
    }

    private Object value(int depth) throws PolicyRejected {
        if (pos >= in.length) fail("unexpected end");
        char c = in[pos];
        switch (c) {
            case '{': return object(depth + 1);
            case '[': return array(depth + 1);
            case '"': return string();
            case 't': literal("true"); return Boolean.TRUE;
            case 'f': literal("false"); return Boolean.FALSE;
            case 'n': literal("null"); return NULL;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                fail("unexpected character");
                return null;
        }
    }

    private void enter(int depth) throws PolicyRejected {
        if (depth > MAX_DEPTH) throw new PolicyRejected(PolicyRejected.LIMIT, "nesting deeper than " + MAX_DEPTH + " at offset " + pos);
    }

    private Map<String, Object> object(int depth) throws PolicyRejected {
        enter(depth);
        pos++;
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        skipWs();
        if (peek() == '}') { pos++; return Collections.unmodifiableMap(map); }
        while (true) {
            skipWs();
            if (peek() != '"') fail("expected a key");
            String key = string();
            skipWs();
            expect(':');
            skipWs();
            Object v = value(depth);
            if (map.containsKey(key)) fail("duplicate key \"" + clip(key) + "\"");
            if (map.size() >= MAX_MEMBERS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_MEMBERS + " members");
            map.put(key, v);
            skipWs();
            char c = peek();
            pos++;
            if (c == '}') return Collections.unmodifiableMap(map);
            if (c != ',') { pos--; fail("expected , or }"); }
        }
    }

    private List<Object> array(int depth) throws PolicyRejected {
        enter(depth);
        pos++;
        ArrayList<Object> list = new ArrayList<>();
        skipWs();
        if (peek() == ']') { pos++; return Collections.unmodifiableList(list); }
        while (true) {
            skipWs();
            if (list.size() >= MAX_MEMBERS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_MEMBERS + " members");
            list.add(value(depth));
            skipWs();
            char c = peek();
            pos++;
            if (c == ']') return Collections.unmodifiableList(list);
            if (c != ',') { pos--; fail("expected , or ]"); }
        }
    }

    private String string() throws PolicyRejected {
        pos++; // opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= in.length) fail("unterminated string");
            char c = in[pos++];
            if (c == '"') return sb.toString();
            if (c < 0x20) { pos--; fail("raw control character in string"); }
            if (c == '\\') {
                if (pos >= in.length) fail("unterminated escape");
                char e = in[pos++];
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': {
                        char u = hex4();
                        if (Character.isHighSurrogate(u)) {
                            if (pos + 1 < in.length && in[pos] == '\\' && in[pos + 1] == 'u') {
                                pos += 2;
                                char low = hex4();
                                if (!Character.isLowSurrogate(low)) fail("high surrogate without a low surrogate");
                                sb.append(u).append(low);
                            } else {
                                fail("lone high surrogate");
                            }
                        } else if (Character.isLowSurrogate(u)) {
                            fail("lone low surrogate");
                        } else {
                            sb.append(u);
                        }
                        break;
                    }
                    default: pos--; fail("bad escape");
                }
            } else {
                sb.append(c);
            }
            if (sb.length() > MAX_STRING_CHARS) {
                throw new PolicyRejected(PolicyRejected.LIMIT, "string longer than " + MAX_STRING_CHARS + " characters");
            }
        }
    }

    private char hex4() throws PolicyRejected {
        if (pos + 4 > in.length) fail("short \\u escape");
        int v = 0;
        for (int i = 0; i < 4; i++) {
            int d = Character.digit(in[pos++], 16);
            if (d < 0 || in[pos - 1] > 0x7f) { pos--; fail("bad \\u escape"); }
            v = (v << 4) | d;
        }
        return (char) v;
    }

    private Object number() throws PolicyRejected {
        int start = pos;
        if (peek() == '-') pos++;
        if (pos >= in.length) fail("bad number");
        if (in[pos] == '0') {
            pos++;
        } else if (in[pos] >= '1' && in[pos] <= '9') {
            while (pos < in.length && isDigit(in[pos])) pos++;
        } else {
            fail("bad number");
        }
        boolean integral = true;
        if (pos < in.length && in[pos] == '.') {
            integral = false;
            pos++;
            if (pos >= in.length || !isDigit(in[pos])) fail("bad fraction");
            while (pos < in.length && isDigit(in[pos])) pos++;
        }
        if (pos < in.length && (in[pos] == 'e' || in[pos] == 'E')) {
            integral = false;
            pos++;
            if (pos < in.length && (in[pos] == '+' || in[pos] == '-')) pos++;
            if (pos >= in.length || !isDigit(in[pos])) fail("bad exponent");
            while (pos < in.length && isDigit(in[pos])) pos++;
        }
        if (pos - start > MAX_NUMBER_CHARS) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "number longer than " + MAX_NUMBER_CHARS + " characters");
        }
        String text = new String(in, start, pos - start);
        if (integral) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                pos = start;
                fail("integer out of range");
            }
        }
        double d;
        try {
            d = Double.parseDouble(text);
        } catch (NumberFormatException e) {
            pos = start;
            fail("bad number");
            return null;
        }
        if (Double.isInfinite(d) || Double.isNaN(d)) { pos = start; fail("number out of range"); }
        return d;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private void literal(String word) throws PolicyRejected {
        if (pos + word.length() > in.length) fail("bad literal");
        for (int i = 0; i < word.length(); i++) {
            if (in[pos + i] != word.charAt(i)) fail("bad literal");
        }
        pos += word.length();
    }

    private char peek() throws PolicyRejected {
        if (pos >= in.length) fail("unexpected end");
        return in[pos];
    }

    private void expect(char c) throws PolicyRejected {
        if (peek() != c) fail("expected " + c);
        pos++;
    }

    private void skipWs() {
        while (pos < in.length) {
            char c = in[pos];
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            pos++;
        }
    }

    private void fail(String why) throws PolicyRejected {
        throw new PolicyRejected(PolicyRejected.JSON_INVALID, why + " at offset " + pos);
    }

    private static String clip(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "…";
    }

    /** {@link #parse} for bytes this kernel wrote itself (canonical forms); null instead of an exception. */
    static Object parseQuiet(byte[] utf8) {
        try {
            return parse(utf8, Integer.MAX_VALUE);
        } catch (PolicyRejected e) {
            return null;
        }
    }

    // ---- writer -------------------------------------------------------------------------------------------------

    /**
     * Canonical bytes: no whitespace, object keys sorted ({@link String#compareTo}), integers in decimal, other
     * numbers as their exact decimal expansion ({@link BigDecimal}, so every JVM and ART prints the same bytes),
     * strings escaping only {@code "}, {@code \\} and controls. The digest of a table is SHA-256 over these bytes.
     */
    public static byte[] canonical(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, true, -1, 0);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Insertion-ordered output; {@code indent < 0} for compact. For reports and CLI output, not digests. */
    public static String write(Object value, int indent) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, false, indent, 0);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder sb, Object v, boolean sorted, int indent, int level) {
        if (v == null || v == NULL) {
            sb.append("null");
        } else if (v instanceof String) {
            quote(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v) ? "true" : "false");
        } else if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            sb.append(((Number) v).longValue());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                sb.append((long) d);
            } else {
                sb.append(new BigDecimal(d).stripTrailingZeros().toPlainString());
            }
        } else if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            List<String> keys = new ArrayList<>(m.keySet());
            if (sorted) Collections.sort(keys);
            sb.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, indent, level + 1);
                quote(sb, k);
                sb.append(indent >= 0 ? ": " : ":");
                write(sb, m.get(k), sorted, indent, level + 1);
            }
            if (!first) newline(sb, indent, level);
            sb.append('}');
        } else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            sb.append('[');
            boolean first = true;
            for (Object e : l) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, indent, level + 1);
                write(sb, e, sorted, indent, level + 1);
            }
            if (!first) newline(sb, indent, level);
            sb.append(']');
        } else {
            quote(sb, String.valueOf(v));
        }
    }

    private static void newline(StringBuilder sb, int indent, int level) {
        if (indent < 0) return;
        sb.append('\n');
        for (int i = 0; i < indent * level; i++) sb.append(' ');
    }

    /** Appends {@code s} as a JSON string literal. */
    public static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c < 0x20) {
                sb.append("\\u00");
                sb.append(Character.forDigit((c >> 4) & 0xf, 16)).append(Character.forDigit(c & 0xf, 16));
            } else sb.append(c);
        }
        sb.append('"');
    }
}
