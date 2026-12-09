// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The small strict JSON reader and writer the native cell codecs and the golden fixtures need. The kernel is pure
 * Java (no org.json on the host JDK), and cell payloads are tiny, so this stays deliberately minimal:
 * objects become {@link LinkedHashMap}, arrays {@link ArrayList}, integers {@link Long}, other numbers
 * {@link Double}. Duplicate keys, trailing data, nesting deeper than {@link #MAX_DEPTH} and lone surrogates in
 * escapes are refused with {@link IllegalArgumentException}.
 */
public final class StateJson {
    public static final int MAX_DEPTH = 32;

    private final String text;
    private int pos;

    private StateJson(String text) {
        this.text = text;
    }

    public static Object parse(String text) {
        StateJson p = new StateJson(text);
        p.ws();
        Object value = p.value(0);
        p.ws();
        if (p.pos != text.length()) throw p.fail("trailing data");
        return value;
    }

    /** Parses and requires an object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) throw new IllegalArgumentException("not an object");
        return (Map<String, Object>) value;
    }

    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, 0);
        return out.toString();
    }

    /** Structural equality with numbers compared by value (1 == 1.0). */
    public static boolean same(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) {
            return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        }
        if (a instanceof Map && b instanceof Map) {
            Map<?, ?> x = (Map<?, ?>) a, y = (Map<?, ?>) b;
            if (x.size() != y.size()) return false;
            for (Map.Entry<?, ?> e : x.entrySet()) {
                if (!y.containsKey(e.getKey()) || !same(e.getValue(), y.get(e.getKey()))) return false;
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<?> x = (List<?>) a, y = (List<?>) b;
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        return a == null ? b == null : a.equals(b);
    }

    // ------------------------------------------------------------------------------------------------ reader

    private Object value(int depth) {
        if (depth > MAX_DEPTH) throw fail("too deep");
        if (pos >= text.length()) throw fail("end of input");
        char c = text.charAt(pos);
        switch (c) {
            case '{': return object(depth);
            case '[': return array(depth);
            case '"': return string();
            case 't': return literal("true", Boolean.TRUE);
            case 'f': return literal("false", Boolean.FALSE);
            case 'n': return literal("null", null);
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                throw fail("unexpected " + c);
        }
    }

    private Map<String, Object> object(int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        pos++;
        ws();
        if (peek('}')) {
            pos++;
            return out;
        }
        while (true) {
            ws();
            if (!peek('"')) throw fail("key");
            String key = string();
            ws();
            expect(':');
            ws();
            if (out.containsKey(key)) throw fail("duplicate key " + key);
            out.put(key, value(depth + 1));
            ws();
            if (peek(',')) {
                pos++;
                continue;
            }
            expect('}');
            return out;
        }
    }

    private List<Object> array(int depth) {
        List<Object> out = new ArrayList<>();
        pos++;
        ws();
        if (peek(']')) {
            pos++;
            return out;
        }
        while (true) {
            ws();
            out.add(value(depth + 1));
            ws();
            if (peek(',')) {
                pos++;
                continue;
            }
            expect(']');
            return out;
        }
    }

    private String string() {
        pos++;
        StringBuilder out = new StringBuilder();
        while (true) {
            if (pos >= text.length()) throw fail("unterminated string");
            char c = text.charAt(pos++);
            if (c == '"') return out.toString();
            if (c < 0x20) throw fail("control character");
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (pos >= text.length()) throw fail("escape");
            char e = text.charAt(pos++);
            switch (e) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u': out.append(unicode()); break;
                default: throw fail("escape \\" + e);
            }
        }
    }

    private String unicode() {
        char high = hex4();
        if (!Character.isSurrogate(high)) return String.valueOf(high);
        if (!Character.isHighSurrogate(high) || !text.startsWith("\\u", pos)) throw fail("lone surrogate");
        pos += 2;
        char low = hex4();
        if (!Character.isLowSurrogate(low)) throw fail("lone surrogate");
        return new String(new char[] {high, low});
    }

    private char hex4() {
        if (pos + 4 > text.length()) throw fail("\\u");
        int v = 0;
        for (int i = 0; i < 4; i++) {
            int d = Character.digit(text.charAt(pos++), 16);
            if (d < 0) throw fail("\\u");
            v = v * 16 + d;
        }
        return (char) v;
    }

    private Object number() {
        int start = pos;
        if (peek('-')) pos++;
        if (peek('0')) pos++;
        else digits();
        boolean integral = true;
        if (peek('.')) {
            integral = false;
            pos++;
            digits();
        }
        if (peek('e') || peek('E')) {
            integral = false;
            pos++;
            if (peek('+') || peek('-')) pos++;
            digits();
        }
        String n = text.substring(start, pos);
        if (integral && n.length() <= 18) return Long.parseLong(n);
        double d = Double.parseDouble(n);
        if (Double.isInfinite(d)) throw fail("number out of range");
        return d;
    }

    private void digits() {
        int start = pos;
        while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') pos++;
        if (pos == start) throw fail("digit");
    }

    private Object literal(String word, Object value) {
        if (!text.startsWith(word, pos)) throw fail("literal");
        pos += word.length();
        return value;
    }

    private void ws() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') return;
            pos++;
        }
    }

    private boolean peek(char c) {
        return pos < text.length() && text.charAt(pos) == c;
    }

    private void expect(char c) {
        if (!peek(c)) throw fail("expected " + c);
        pos++;
    }

    private IllegalArgumentException fail(String what) {
        return new IllegalArgumentException("json: " + what + " at " + pos);
    }

    // ------------------------------------------------------------------------------------------------ writer

    private static void write(StringBuilder out, Object value, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("json: too deep");
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            quote(out, (String) value);
        } else if (value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("json: non-finite");
            if (d == Math.rint(d) && Math.abs(d) < 1e15) out.append((long) d);
            else out.append(d);
        } else if (value instanceof Number) {
            out.append(((Number) value).longValue());
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                if (!first) out.append(',');
                first = false;
                quote(out, String.valueOf(e.getKey()));
                out.append(':');
                write(out, e.getValue(), depth + 1);
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            boolean first = true;
            for (Object item : (List<?>) value) {
                if (!first) out.append(',');
                first = false;
                write(out, item, depth + 1);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("json: cannot write " + value.getClass().getSimpleName());
        }
    }

    private static void quote(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20 || Character.isSurrogate(c) && !validPair(s, i)) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
    }

    private static boolean validPair(String s, int i) {
        char c = s.charAt(i);
        if (Character.isHighSurrogate(c)) return i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
        return i > 0 && Character.isHighSurrogate(s.charAt(i - 1));
    }
}
