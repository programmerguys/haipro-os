// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming Live UI, route B: finds live-UI blocks in an agent's streamed reply text ({@code agent_message_chunk}) as
 * the text arrives, so each block can go live (written into the liveui workspace and hot-cut in) while the agent is
 * still writing the next one. agy streams its reply token by token but sends a tool call's arguments in one piece, so
 * the reply text is the only channel that can show a screen growing block by block.
 *
 * <h2>Protocol</h2>
 * <pre>
 * &lt;&lt;&lt;LIVEUI_BLOCK id="hero" target="home" action="upsert"&gt;&gt;&gt;
 * import React from 'react';
 * export default function Hero() { … }
 * &lt;&lt;&lt;END_LIVEUI_BLOCK&gt;&gt;&gt;
 *
 * &lt;&lt;&lt;LIVEUI_BLOCK id="hero" action="remove"&gt;&gt;&gt;
 * &lt;&lt;&lt;LIVEUI_BLOCK action="reset"&gt;&gt;&gt;
 * </pre>
 * <ul>
 *   <li>{@code action}: {@code upsert} (default; the body is one whole TSX module with a default export, ended by
 *       {@code <<<END_LIVEUI_BLOCK>>>}), {@code remove} (the block {@code id} leaves the screen) or {@code reset}
 *       (every streamed block leaves). {@code remove} and {@code reset} have no body: they take effect at their header,
 *       and an {@code END} marker after them is accepted and ignored.</li>
 *   <li>{@code id}: {@code [a-z][a-z0-9-]{0,39}}; upper case and {@code _} are folded to lower case and {@code -}.
 *       The same id again replaces that block in place.</li>
 *   <li>{@code target}: where the block shows; {@code home} (default), the live desktop's streaming board.</li>
 * </ul>
 *
 * <p>Tolerance (models drift): a marker may be split across any number of chunks, anywhere, even inside
 * {@code <<<}; attribute order, spacing and quote style are free and unknown attributes are ignored; a body wrapped in
 * a Markdown code fence is unwrapped; an {@code END} marker may carry attributes ({@code <<<END_LIVEUI_BLOCK id="hero">>>})
 * and a stray one is dropped. A header that does not close within {@link #MAX_HEADER_CHARS} is plain text. A bad block
 * (bad header, a second header before the {@code END}, a body over {@link #MAX_BODY_CHARS}, the turn ending first, more
 * than {@link #MAX_BLOCKS_PER_TURN}) is reported to the {@link Sink} with a code and skipped; the stream goes on, and
 * blocks before and after it are unaffected.
 *
 * <p>What the chat shows: everything outside blocks, unchanged, plus one short line per block marker
 * ({@link #marker}) instead of its source, so the reply never fills with raw code. Text that might be the start of a
 * marker is held back until the next chunk decides (at most {@link #MAX_HEADER_CHARS} characters); {@link #finish}
 * releases what is left.
 *
 * <p>Pure and single-threaded: the runtime feeds it under the turn's monitor. It decides nothing about files or the
 * app; {@link LiveUiStreamQueue} carries blocks to {@code liveui/stream/*} ({@link LiveUiActions}).
 */
final class LiveUiStreamParser {
    static final String OPEN = "<<<LIVEUI_BLOCK";
    static final String END = "<<<END_LIVEUI_BLOCK";
    static final String CLOSE = ">>>";
    static final int MAX_HEADER_CHARS = 512;
    static final int MAX_BODY_CHARS = 96 * 1024;
    static final int MAX_BLOCKS_PER_TURN = 32;
    static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{0,39}");
    static final Pattern TARGET = Pattern.compile("[a-z][a-z0-9-]{0,23}");
    private static final Pattern ATTR = Pattern.compile("([A-Za-z_][A-Za-z0-9_-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'/>]+))");

    /** One block marker: what to do, to which block, where. */
    static final class Header {
        final String action, id, target;
        final Map<String, String> attributes;
        Header(String action, String id, String target, Map<String, String> attributes) {
            this.action = action; this.id = id; this.target = target; this.attributes = attributes;
        }
    }

    /** A complete block: an upsert with its TSX source, or a bodyless remove / reset. In stream order ({@code seq}). */
    static final class Block {
        final int seq;
        final Header header;
        final String source;
        Block(int seq, Header header, String source) { this.seq = seq; this.header = header; this.source = source; }
        String id() { return header.id; }
        String action() { return header.action; }
        String target() { return header.target; }
    }

    /** Where blocks go. Called on the feeding thread, in stream order; keep each call short (queue the work). */
    interface Sink {
        /** An upsert's header arrived: its body is streaming now (the app can show a placeholder). */
        default void opened(Header header) {}
        /** A complete block, in order. */
        void block(Block block);
        /** A block that will never be applied, with why ({@code id} may be "" when the header had none). */
        default void rejected(String id, String code, String detail) {}
        /** The turn ended ({@code status}: completed, interrupted, failed, …); no block follows. */
        default void finished(String status) {}
    }

    private enum State { TEXT, BODY, SKIP }

    private final Sink sink;
    private final StringBuilder pending = new StringBuilder();
    private State state = State.TEXT;
    private Header open;
    /** How far {@link #pending} was searched for an END marker in BODY / SKIP (kept linear in the body size). */
    private int scanned;
    private int seq;
    private int blocks;
    private boolean muted, finished;
    /** A marker ended right at the end of a chunk: the line break it owns may open the next one. */
    private boolean eatNewline;

    LiveUiStreamParser(Sink sink) { this.sink = sink; }

    /**
     * Replay: while muted the parser still turns the text into what the chat shows (so a re-attached turn projects
     * exactly what the live one did) but reports nothing to the sink, so no block is applied twice.
     */
    void mute(boolean muted) { this.muted = muted; }

    int blocks() { return blocks; }

    /** Text held back as a possible marker start, exactly what {@link #finish} would release now ("" inside a block). */
    String held() { return finished || state != State.TEXT ? "" : pending.toString(); }

    /** The next piece of the reply; returns what the chat shows for it (possibly "", text may be held back). */
    String feed(String text) {
        if (finished || text == null || text.isEmpty()) return "";
        pending.append(text);
        if (eatNewline) dropNewline();
        StringBuilder visible = new StringBuilder();
        drain(visible, false);
        return visible.toString();
    }

    /** The turn ended: releases held-back text, reports an unterminated block, then {@link Sink#finished}. */
    String finish(String status) {
        if (finished) return "";
        StringBuilder visible = new StringBuilder();
        drain(visible, true);
        if (state == State.BODY && open != null) reject(open.id, "LIVE_UI_STREAM_UNTERMINATED", "the reply ended before <<<END_LIVEUI_BLOCK>>>");
        state = State.TEXT;
        pending.setLength(0);
        finished = true;
        if (!muted) sink.finished(status == null ? "" : status);
        return visible.toString();
    }

    // ------------------------------------------------------------------------------------------------- scanning

    private void drain(StringBuilder visible, boolean last) {
        while (pending.length() > 0) {
            if (state == State.TEXT) { if (!text(visible, last)) return; }
            else if (!body(visible, last)) return;
        }
    }

    /** TEXT: passes plain text through, acts on markers. False when it must wait for more input. */
    private boolean text(StringBuilder visible, boolean last) {
        int at = pending.indexOf("<<<");
        if (at < 0) {
            // A trailing "<" or "<<" may be the start of a marker split across chunks.
            int keep = last ? 0 : trailing('<', 2);
            visible.append(pending, 0, pending.length() - keep);
            pending.delete(0, pending.length() - keep);
            return false;
        }
        visible.append(pending, 0, at);
        pending.delete(0, at);
        if (startsWith(OPEN)) return header(visible, last);
        if (startsWith(END)) {
            int close = pending.indexOf(CLOSE, END.length());
            if (close >= 0 && close <= END.length() + 64) { pending.delete(0, close + CLOSE.length()); dropNewline(); return true; }
            if (close < 0 && pending.length() <= END.length() + 64 && !last) return false;
            return literal(visible);
        }
        // "<<<" followed by text that could still become a marker: wait (unless the reply ended).
        if (!last && (OPEN.startsWith(pending.toString()) || END.startsWith(pending.toString()))) return false;
        return literal(visible);
    }

    private boolean header(StringBuilder visible, boolean last) {
        int close = pending.indexOf(CLOSE, OPEN.length());
        if (close < 0 || close > MAX_HEADER_CHARS) {
            if (close < 0 && pending.length() <= MAX_HEADER_CHARS && !last) return false;
            return literal(visible);
        }
        String inside = pending.substring(OPEN.length(), close);
        // "<<<LIVEUI_BLOCKS…" or another word that merely starts the same: not ours.
        if (!inside.isEmpty() && !Character.isWhitespace(inside.charAt(0)) && inside.charAt(0) != '/') return literal(visible);
        pending.delete(0, close + CLOSE.length());
        Header h;
        try {
            h = parseHeader(inside);
        } catch (IllegalArgumentException bad) {
            // A broken upsert header's body cannot be told from prose: skip to its END like any bad block.
            Map<String, String> attrs = attributes(inside);
            boolean bodyless = "remove".equalsIgnoreCase(attrs.getOrDefault("action", "")) || "reset".equalsIgnoreCase(attrs.getOrDefault("action", ""));
            reject(attrs.getOrDefault("id", ""), "LIVE_UI_STREAM_HEADER", bad.getMessage());
            visible.append(marker("bad", attrs.getOrDefault("id", "")));
            if (!bodyless) { state = State.SKIP; open = null; scanned = 0; }
            dropNewline();
            return true;
        }
        visible.append(marker(h.action, h.id));
        if (!h.action.equals("upsert")) {
            emit(h, null);
            dropNewline();
            return true;
        }
        if (blocks >= MAX_BLOCKS_PER_TURN) {
            reject(h.id, "LIVE_UI_STREAM_LIMIT", "more than " + MAX_BLOCKS_PER_TURN + " blocks in one reply");
            state = State.SKIP;
            open = null;
        } else {
            state = State.BODY;
            open = h;
            if (!muted) sink.opened(h);
        }
        scanned = 0;
        dropNewline();
        return true;
    }

    /** BODY / SKIP: collects (or drops) text up to the END marker. False when it must wait for more input. */
    private boolean body(StringBuilder visible, boolean last) {
        // Back off by a marker's length: one may straddle the end of what was searched last time.
        int from = Math.max(0, scanned - (END.length() + 2));
        int end = pending.indexOf(END, from);
        int reopen = pending.indexOf(OPEN, from);
        if (reopen >= 0 && (end < 0 || reopen < end)) {
            // A new header before this block's END: the model forgot it. This block is lost, the next one is not.
            if (state == State.BODY) reject(open.id, "LIVE_UI_STREAM_UNTERMINATED", "a new <<<LIVEUI_BLOCK began before <<<END_LIVEUI_BLOCK>>>");
            pending.delete(0, reopen);
            state = State.TEXT;
            open = null;
            return true;
        }
        if (end >= 0) {
            int close = pending.indexOf(CLOSE, end + END.length());
            if (close < 0 || close > end + END.length() + 64) {
                if (close < 0 && pending.length() - end <= END.length() + 64 && !last) { scanned = end; return false; }
                // "<<<END_LIVEUI_BLOCK" with no ">>>" near it: take it as the end anyway.
                close = end + END.length() - CLOSE.length();
            }
            String body = pending.substring(0, end);
            pending.delete(0, close + CLOSE.length());
            if (state == State.BODY) {
                String source = unwrap(body);
                if (source.isEmpty()) reject(open.id, "LIVE_UI_STREAM_EMPTY", "the block has no source");
                else emit(open, source);
            }
            state = State.TEXT;
            open = null;
            scanned = 0;
            dropNewline();
            return true;
        }
        scanned = pending.length();
        if (state == State.BODY && pending.length() > MAX_BODY_CHARS) {
            reject(open.id, "LIVE_UI_STREAM_TOO_LARGE", "the block is over " + MAX_BODY_CHARS + " characters");
            state = State.SKIP;
            open = null;
        }
        if (state == State.SKIP) {
            // Nothing of a skipped body is kept but a tail that may hold the start of its END marker.
            int keep = Math.min(pending.length(), END.length() + 2);
            pending.delete(0, pending.length() - keep);
            scanned = pending.length();
        }
        if (last) { if (state == State.SKIP) pending.setLength(0); }
        return false;
    }

    private boolean literal(StringBuilder visible) {
        visible.append(pending.charAt(0));
        pending.deleteCharAt(0);
        return true;
    }

    private void emit(Header h, String source) {
        blocks++;
        if (!muted) sink.block(new Block(++seq, h, source));
    }

    private void reject(String id, String code, String detail) {
        if (!muted) sink.rejected(id == null ? "" : id, code, detail);
    }

    private boolean startsWith(String marker) {
        return pending.length() >= marker.length() && pending.substring(0, marker.length()).equals(marker);
    }

    private int trailing(char c, int max) {
        int n = 0;
        while (n < max && n < pending.length() && pending.charAt(pending.length() - 1 - n) == c) n++;
        return n;
    }

    /** The line break right after a marker belongs to it, also when it comes in the next chunk. */
    private void dropNewline() {
        eatNewline = false;
        if (pending.length() > 0 && pending.charAt(0) == '\r') pending.deleteCharAt(0);
        if (pending.length() == 0) { eatNewline = true; return; }
        if (pending.charAt(0) == '\n') pending.deleteCharAt(0);
    }

    // ------------------------------------------------------------------------------------------------- pieces

    /** The header's attributes → a checked {@link Header}; throws IllegalArgumentException with why. */
    static Header parseHeader(String inside) {
        String text = inside.trim();
        if (text.endsWith("/")) text = text.substring(0, text.length() - 1);
        Map<String, String> attrs = attributes(text);
        String action = attrs.getOrDefault("action", "upsert").trim().toLowerCase(Locale.ROOT);
        if (!action.equals("upsert") && !action.equals("remove") && !action.equals("reset")) {
            throw new IllegalArgumentException("action must be upsert, remove or reset, not '" + clip(action) + "'");
        }
        String target = attrs.getOrDefault("target", "home").trim().toLowerCase(Locale.ROOT);
        if (!TARGET.matcher(target).matches()) throw new IllegalArgumentException("bad target '" + clip(target) + "'");
        String id = normalizeId(attrs.getOrDefault("id", ""));
        if (!action.equals("reset") && !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("id must match [a-z][a-z0-9-]{0,39}, not '" + clip(attrs.getOrDefault("id", "")) + "'");
        }
        return new Header(action, action.equals("reset") ? "" : id, target, attrs);
    }

    static Map<String, String> attributes(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = ATTR.matcher(text);
        while (m.find()) {
            String value = m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(4);
            out.putIfAbsent(m.group(1).toLowerCase(Locale.ROOT), value);
        }
        return out;
    }

    static String normalizeId(String id) {
        return id == null ? "" : id.trim().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** The body without surrounding blank lines or a Markdown code fence round all of it. */
    static String unwrap(String body) {
        String text = body.replace("\r\n", "\n").strip();
        if (text.startsWith("```")) {
            int firstLine = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstLine > 0 && lastFence > firstLine) text = text.substring(firstLine + 1, lastFence).strip();
            else if (firstLine > 0) text = text.substring(firstLine + 1).strip();
        }
        return text.isEmpty() ? "" : text + "\n";
    }

    /** The line the chat shows in place of a marker. */
    static String marker(String action, String id) {
        switch (action) {
            case "upsert": return "\n▦ 界面块「" + id + "」\n";
            case "remove": return "\n▦ 移除界面块「" + id + "」\n";
            case "reset": return "\n▦ 清空流式界面\n";
            default: return "\n▦ 界面块" + (id == null || id.isEmpty() ? "" : "「" + clip(id) + "」") + "格式有误，已跳过\n";
        }
    }

    private static String clip(String s) { return s == null ? "" : s.length() <= 40 ? s : s.substring(0, 40) + "…"; }
}
