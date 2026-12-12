// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * TakuAgent's restore contract (spec §3.4) as the native side sees it: the cell table of
 * {@code spec/live-state/cells.json} (the host test fails when the two differ) and the typed specs of the cells
 * native code writes itself. JS keeps its own codecs (src/state/cells.ts); native only uses this table to bound
 * sizes and to {@link StateCells#sweep sweep} expired values. A key the table does not know is still accepted with
 * the default bounds, because a JS hot update may add a cell before the next APK knows about it.
 */
public final class AgentCells {
    public static final String UNIT = "taku-agent";
    /** Relative to the app's files directory. */
    public static final String FILE = "live_state/agent.kv";

    public static final class Entry {
        public final String type;
        public final String key;
        public final String writer;
        public final String file;
        public final boolean envelope;
        public final int version;
        public final int minRead;
        public final int maxBytes;
        public final long ttlMs;
        public final String stage;
        public final boolean compare;
        private final Pattern pattern;

        Entry(String type, String key, String writer, String file, boolean envelope, int version, int minRead,
              int maxBytes, long ttlMs, String stage, boolean compare) {
            this.type = type;
            this.key = key;
            this.writer = writer;
            this.file = file;
            this.envelope = envelope;
            this.version = version;
            this.minRead = minRead;
            this.maxBytes = maxBytes;
            this.ttlMs = ttlMs;
            this.stage = stage;
            this.compare = compare;
            this.pattern = compile(key);
        }

        public boolean matches(String candidate) {
            return pattern.matcher(candidate).matches();
        }
    }

    private static final String AGENT = FILE;
    private static final String HOT_CUT = "hot_cut/state.kv";
    private static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;

    public static final List<Entry> ALL = Collections.unmodifiableList(Arrays.asList(
        new Entry("session.current", "session/current", "js", AGENT, true, 1, 1, 512, 0, "session", true),
        new Entry("nav.route", "nav/route", "js", AGENT, true, 1, 1, 10240, DAY, "route", true),
        new Entry("panel.open", "panel/<host>", "js", AGENT, true, 1, 1, 1024, 10 * MINUTE, "panel", true),
        new Entry("task.panel", "task-panel/<host>", "js", AGENT, true, 1, 1, 8192, 10 * MINUTE, "panel", true),
        new Entry("draft", "draft/<session>", "js", HOT_CUT, false, 0, 0, 16384, 0, "composer", true),
        new Entry("scroll", "scroll/<view>", "js", HOT_CUT, false, 0, 0, 16384, 7 * DAY, "composer", true),
        new Entry("composer.attachments", "composer/<session>/attachments", "js", AGENT, true, 1, 1, 2048, DAY, "composer", true),
        new Entry("composer.focus", "composer/<session>/focus", "js", AGENT, true, 1, 1, 256, 10 * MINUTE, "focus", true),
        new Entry("stream.cursor", "stream/<session>", "js", AGENT, true, 1, 1, 256, HOUR, "stream", true),
        new Entry("home.pager", "home/pager", "native", AGENT, true, 1, 1, 64, 10 * MINUTE, "native", true),
        new Entry("assistant.session", "assistant/session", "native", AGENT, true, 1, 1, 1024, HOUR, "native", true),
        new Entry("liveos.restore", "liveos/restore", "js", AGENT, true, 1, 1, 2048, HOUR, "diagnostics", false),
        // Fusion FM-0 (contract §3.1 #30): the notch's presentation and deadline (FM-1), the -1 page's tab (FM-5).
        new Entry("fusion.notch", "fusion/notch", "native", AGENT, true, 1, 1, 1024, HOUR, "native", true),
        new Entry("fusion.page", "fusion/page", "js", AGENT, true, 1, 1, 256, DAY, "panel", true)));

    /** The table entry for a concrete key of {@link #FILE}, or null. */
    public static Entry match(String key) {
        for (Entry entry : ALL) if (entry.file.equals(AGENT) && entry.matches(key)) return entry;
        return null;
    }

    /** The lifetime of a concrete key; 0 (keep) when the table does not know it. */
    public static long ttlFor(String key) {
        Entry entry = match(key);
        return entry == null ? 0 : entry.ttlMs;
    }

    /** The payload bound of a concrete key; the envelope maximum when the table does not know it. */
    public static int maxBytesFor(String key) {
        Entry entry = match(key);
        return entry == null ? Envelope.MAX_PAYLOAD_BYTES : entry.maxBytes;
    }

    /** {@code home/pager}: -1 for the Feed, n ≥ 0 for home page n. Payload {@code {"page":n}}. */
    public static final CellSpec<Integer> HOME_PAGER = new CellSpec<>("home.pager", 1, 1, 64, 10 * MINUTE,
        Codec.<Integer>builder(payload -> {
            Object page = StateJson.object(utf8(payload)).get("page");
            if (!(page instanceof Long)) throw new IllegalArgumentException("page");
            long n = (Long) page;
            if (n < -1 || n > 64) throw new IllegalArgumentException("page " + n);
            return (int) n;
        }, page -> {
            if (page < -1 || page > 64) throw new IllegalArgumentException("page " + page);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("page", (long) page);
            return StateJson.write(out).getBytes(StandardCharsets.UTF_8);
        }).build());

    /** {@code assistant/session}: {@code {id, mode, thread}} as strings (spec only in PR B1). */
    public static final CellSpec<Map<String, Object>> ASSISTANT_SESSION = new CellSpec<>("assistant.session", 1, 1, 1024, HOUR,
        Codec.<Map<String, Object>>builder(payload -> {
            Map<String, Object> value = StateJson.object(utf8(payload));
            if (!(value.get("id") instanceof String) || ((String) value.get("id")).isEmpty()) throw new IllegalArgumentException("id");
            for (String field : new String[] {"mode", "thread"}) {
                Object v = value.get(field);
                if (v != null && !(v instanceof String)) throw new IllegalArgumentException(field);
            }
            return value;
        }, value -> StateJson.write(value).getBytes(StandardCharsets.UTF_8)).build());

    /**
     * {@code fusion/notch}: the notch's presentation now (FM-1). The deadline survives a Home restart, and so does
     * {@code firstLit} (when the current task first lit), so "lit for at most litMaxMs from first light" (contract
     * §2.7.2) still holds after one. {@code lit} keeps the newest {@link #NOTCH_LIT_MAX} ids, newest last.
     */
    static final int NOTCH_LIT_MAX = 32;
    static final java.util.Set<String> NOTCH_PRESENTATIONS = new java.util.HashSet<>(Arrays.asList("idle", "line", "lit", "hint", "needs", "card"));
    public static final CellSpec<Map<String, Object>> FUSION_NOTCH = new CellSpec<>("fusion.notch", 1, 1, 1024, HOUR,
        Codec.<Map<String, Object>>builder(payload -> fusionNotch(StateJson.object(utf8(payload))),
            value -> StateJson.write(fusionNotch(value)).getBytes(StandardCharsets.UTF_8)).build());

    private static Map<String, Object> fusionNotch(Map<String, Object> value) {
        Object presentation = value.get("presentation");
        if (!(presentation instanceof String) || !NOTCH_PRESENTATIONS.contains(presentation)) throw new IllegalArgumentException("presentation");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("presentation", presentation);
        Object task = value.get("taskId");
        if (task != null) {
            if (!(task instanceof String) || ((String) task).isEmpty() || ((String) task).length() > 128) throw new IllegalArgumentException("taskId");
            out.put("taskId", task);
        }
        for (String key : new String[] {"until", "firstLit"}) {
            Object at = value.get(key);
            if (at == null) continue;
            if (!(at instanceof Long) || (Long) at < 0) throw new IllegalArgumentException(key);
            out.put(key, at);
        }
        List<Object> lit = new ArrayList<>();
        Object listed = value.get("lit");
        if (listed != null) {
            if (!(listed instanceof List)) throw new IllegalArgumentException("lit");
            for (Object id : (List<?>) listed) {
                if (!(id instanceof String) || ((String) id).isEmpty() || ((String) id).length() > 128) throw new IllegalArgumentException("lit");
                lit.add(id);
            }
        }
        // Newest last: past the cap the oldest go, so a task that just lit is never forgotten (and never relit).
        out.put("lit", lit.size() > NOTCH_LIT_MAX ? new ArrayList<>(lit.subList(lit.size() - NOTCH_LIT_MAX, lit.size())) : lit);
        return out;
    }

    /** Typed specs of the native cells, by type (the golden test walks these). */
    public static Map<String, CellSpec<?>> nativeSpecs() {
        Map<String, CellSpec<?>> out = new LinkedHashMap<>();
        out.put(HOME_PAGER.type, HOME_PAGER);
        out.put(ASSISTANT_SESSION.type, ASSISTANT_SESSION);
        out.put(FUSION_NOTCH.type, FUSION_NOTCH);
        return out;
    }

    private static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** {@code <name>} matches one path segment, or the rest of the key when it is the last token. */
    private static Pattern compile(String key) {
        StringBuilder regex = new StringBuilder();
        List<String> parts = new ArrayList<>();
        int at = 0;
        while (at < key.length()) {
            int open = key.indexOf('<', at);
            if (open < 0) {
                parts.add(key.substring(at));
                break;
            }
            if (open > at) parts.add(key.substring(at, open));
            int close = key.indexOf('>', open);
            parts.add(key.substring(open, close + 1));
            at = close + 1;
        }
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i);
            if (part.startsWith("<")) regex.append(i == parts.size() - 1 ? ".+" : "[^/]+");
            else regex.append(Pattern.quote(part));
        }
        return Pattern.compile(regex.toString());
    }

    private AgentCells() {}
}
