// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Streaming Live UI, route B: {@link LiveUiStreamParser} (blocks found in a streamed reply split anywhere, many blocks
 * in a row, remove / reset, bad blocks isolated, what the chat shows), {@link LiveUiStreamQueue} (strict stream order
 * on one worker, batching while a cut is in flight, a failure costs one block, busy retries, one commit per round,
 * progress on the live data bus) and {@code liveui/stream/*} end to end with the real esbuild and the simulated
 * TakuAgent ({@link LiveUiHostTest.Rig}): each block is written, listed in the registry and hot-cut in; a block that
 * does not compile is left out alone; the round is one version, and one undo takes all of it back.
 */
final class LiveUiStreamHostTest {
    private LiveUiStreamHostTest() {}

    /** Timings for LiveUiHostTest's summary. */
    static final List<String> TIMINGS = new ArrayList<>();
    static void check(boolean value, String reason) { LiveUiHostTest.check(value, reason); }
    static void eq(Object expected, Object actual, String what) { LiveUiHostTest.eq(expected, actual, what); }

    static void run(File esbuild, String esbuildSha) throws Exception {
        parserSplits();
        parserBadBlocks();
        parserEdges();
        queueOrderAndBatching();
        queueFailures();
        endToEnd(esbuild, esbuildSha);
    }

    // ------------------------------------------------------------------------------------------------ parser

    /** Records every sink call as one line, in order. */
    static final class Recorder implements LiveUiStreamParser.Sink {
        final List<String> events = new ArrayList<>();
        final List<LiveUiStreamParser.Block> blocks = new ArrayList<>();
        @Override public void opened(LiveUiStreamParser.Header h) { events.add("open " + h.id); }
        @Override public void block(LiveUiStreamParser.Block b) { events.add(b.action() + " " + b.id() + "@" + b.target() + " #" + b.seq); blocks.add(b); }
        @Override public void rejected(String id, String code, String detail) { events.add("reject " + id + " " + code); }
        @Override public void finished(String status) { events.add("finished " + status); }
    }

    static final String HERO = "export default function Hero() { return null; }\n";
    static final String STATS = "export default function Stats() { return 1 << 2 > 3 ? null : null; }\n";
    static final String REPLY = "Here it comes.\n"
            + "<<<LIVEUI_BLOCK id=\"hero\" target=\"home\" action=\"upsert\">>>\n" + HERO + "<<<END_LIVEUI_BLOCK>>>\n"
            + "Next.\n"
            + "<<<LIVEUI_BLOCK action='upsert'   id='Stats_Card' extra=\"ignored\">>>\n```tsx\n" + STATS + "```\n<<<END_LIVEUI_BLOCK id=\"stats-card\">>>\n"
            + "<<<LIVEUI_BLOCK id=\"old\" action=\"remove\">>>\n"
            + "<<<LIVEUI_BLOCK action=\"reset\" />>>\n"
            + "<<<LIVEUI_BLOCK id=\"tail\">>>\n" + HERO.replace("Hero", "Tail") + "<<<END_LIVEUI_BLOCK>>>\n"
            + "Done. a <<< b, x << y <";
    static final List<String> REPLY_EVENTS = List.of("open hero", "upsert hero@home #1", "open stats-card", "upsert stats-card@home #2",
            "remove old@home #3", "reset @home #4", "open tail", "upsert tail@home #5", "finished completed");
    static final String REPLY_VISIBLE = "Here it comes.\n" + LiveUiStreamParser.marker("upsert", "hero") + "Next.\n"
            + LiveUiStreamParser.marker("upsert", "stats-card") + LiveUiStreamParser.marker("remove", "old") + LiveUiStreamParser.marker("reset", "")
            + LiveUiStreamParser.marker("upsert", "tail") + "Done. a <<< b, x << y <";

    /** Feeds [pieces] and finishes; returns what the chat showed. */
    static String feed(LiveUiStreamParser parser, List<String> pieces) {
        StringBuilder shown = new StringBuilder();
        for (String p : pieces) shown.append(parser.feed(p));
        shown.append(parser.finish("completed"));
        return shown.toString();
    }

    static void parserSplits() {
        // Whole, one char at a time, and cut at every single point: the same blocks, the same chat text.
        for (int mode = 0; mode < 2; mode++) {
            Recorder r = new Recorder();
            List<String> pieces = new ArrayList<>();
            if (mode == 0) pieces.add(REPLY); else for (char c : REPLY.toCharArray()) pieces.add(String.valueOf(c));
            eq(REPLY_VISIBLE, feed(new LiveUiStreamParser(r), pieces), "chat text (" + (mode == 0 ? "whole" : "char by char") + ")");
            eq(REPLY_EVENTS, r.events, "blocks in order (" + (mode == 0 ? "whole" : "char by char") + ")");
            eq(HERO, r.blocks.get(0).source, "hero source, byte for byte");
            eq(STATS, r.blocks.get(1).source, "a Markdown fence round the body is unwrapped");
            check(r.blocks.get(2).source == null && r.blocks.get(3).source == null, "remove and reset have no body");
            eq("ignored", r.blocks.get(1).header.attributes.get("extra"), "unknown attributes are kept, not fatal");
        }
        for (int cut = 1; cut < REPLY.length(); cut++) {
            Recorder r = new Recorder();
            String shown = feed(new LiveUiStreamParser(r), List.of(REPLY.substring(0, cut), REPLY.substring(cut)));
            if (!shown.equals(REPLY_VISIBLE) || !r.events.equals(REPLY_EVENTS)) {
                throw new AssertionError("cut at " + cut + ": " + r.events + " / " + shown);
            }
        }
        check(true, "every single cut point");
        // Random multi-way splits (chunks of 1…9 chars), fixed seed.
        Random random = new Random(20261215L);
        for (int round = 0; round < 3000; round++) {
            List<String> pieces = new ArrayList<>();
            for (int at = 0; at < REPLY.length(); ) {
                int len = Math.min(REPLY.length() - at, 1 + random.nextInt(9));
                pieces.add(REPLY.substring(at, at + len));
                at += len;
            }
            Recorder r = new Recorder();
            String shown = feed(new LiveUiStreamParser(r), pieces);
            if (!shown.equals(REPLY_VISIBLE) || !r.events.equals(REPLY_EVENTS)) throw new AssertionError("split " + pieces + ": " + r.events);
        }
        check(true, "3000 random multi-way splits");
        // Text that is not a marker is never held longer than the next chunk.
        Recorder r = new Recorder();
        LiveUiStreamParser p = new LiveUiStreamParser(r);
        eq("hello ", p.feed("hello <<"), "a trailing << waits for the next chunk");
        eq("<<x and more", p.feed("x and more"), "and is released when it is not a marker");
        eq("", p.feed("<<<LIVE"), "a marker prefix waits");
        eq("<<<LIVEly", p.feed("ly"), "and is text once it cannot be a marker");
        eq("<<<LIVEUI_BLOCKS are words", p.feed("<<<LIVEUI_BLOCKS are words>>> too").substring(0, 26), "a longer word is not a marker");
        eq("", p.finish("completed"), "nothing was held back");
    }

    static void parserBadBlocks() {
        Recorder r = new Recorder();
        String reply = "<<<LIVEUI_BLOCK id=\"9bad\">>>\nexport default 1;\n<<<END_LIVEUI_BLOCK>>>\n"            // bad id: body skipped
                + "<<<LIVEUI_BLOCK id=\"x\" action=\"explode\">>>\nwhatever\n<<<END_LIVEUI_BLOCK>>>\n"          // bad action
                + "<<<LIVEUI_BLOCK id=\"t\" target=\"Bad Target!\" action=\"remove\">>>\n"                      // bad bodyless header
                + "<<<LIVEUI_BLOCK id=\"a\">>>\nexport default function A() {}\n"                               // forgot its END
                + "<<<LIVEUI_BLOCK id=\"b\">>>\nexport default function B() {}\n<<<END_LIVEUI_BLOCK>>>\n"
                + "<<<LIVEUI_BLOCK id=\"empty\">>>\n\n  \n<<<END_LIVEUI_BLOCK>>>\n"
                + "<<<END_LIVEUI_BLOCK>>>\n"                                                                   // stray END: dropped
                + "<<<LIVEUI_BLOCK id=\"c\">>>\nexport default function C() {}\n<<<END_LIVEUI_BLOCK>>>\n"
                + "<<<LIVEUI_BLOCK id=\"cut\">>>\nexport default function Cut() {";                            // the turn ends first
        String shown = feed(new LiveUiStreamParser(r), List.of(reply));
        eq(List.of("reject 9bad LIVE_UI_STREAM_HEADER", "reject x LIVE_UI_STREAM_HEADER", "reject t LIVE_UI_STREAM_HEADER",
                "open a", "reject a LIVE_UI_STREAM_UNTERMINATED", "open b", "upsert b@home #1", "open empty", "reject empty LIVE_UI_STREAM_EMPTY",
                "open c", "upsert c@home #2", "open cut", "reject cut LIVE_UI_STREAM_UNTERMINATED", "finished completed"), r.events,
                "each bad block is reported and skipped; b and c, before and after them, go on");
        check(!shown.contains("export default") && !shown.contains("whatever"), "no source reaches the chat: " + shown);
        check(shown.contains(LiveUiStreamParser.marker("bad", "9bad")), "a bad block shows one short line");

        // Over the size limit: skipped without holding the body; the next block is fine.
        Recorder big = new Recorder();
        LiveUiStreamParser p = new LiveUiStreamParser(big);
        p.feed("<<<LIVEUI_BLOCK id=\"huge\">>>\n");
        String line = "// " + "x".repeat(1000) + "\n";
        for (int n = 0; n < 100; n++) p.feed(line);
        p.feed("<<<END_LIVEUI_BLOCK>>>\n<<<LIVEUI_BLOCK id=\"ok\">>>\n" + HERO + "<<<END_LIVEUI_BLOCK>>>");
        p.finish("completed");
        eq(List.of("open huge", "reject huge LIVE_UI_STREAM_TOO_LARGE", "open ok", "upsert ok@home #1", "finished completed"), big.events, "too large");

        // More than MAX_BLOCKS_PER_TURN: the rest are refused one by one.
        Recorder many = new Recorder();
        StringBuilder all = new StringBuilder();
        for (int n = 0; n <= LiveUiStreamParser.MAX_BLOCKS_PER_TURN; n++) all.append("<<<LIVEUI_BLOCK id=\"b").append(n).append("\">>>\n").append(HERO).append("<<<END_LIVEUI_BLOCK>>>\n");
        feed(new LiveUiStreamParser(many), List.of(all.toString()));
        eq(LiveUiStreamParser.MAX_BLOCKS_PER_TURN, many.blocks.size(), "at most MAX_BLOCKS_PER_TURN blocks");
        check(many.events.contains("reject b32 LIVE_UI_STREAM_LIMIT"), "the one over the limit is refused: " + many.events);
    }

    static void parserEdges() {
        // Muted (replay of a re-attached turn): the same chat text, nothing applied.
        Recorder r = new Recorder();
        LiveUiStreamParser p = new LiveUiStreamParser(r);
        p.mute(true);
        eq(REPLY_VISIBLE, feed(p, List.of(REPLY)), "muted: same chat text");
        eq(List.of(), r.events, "muted: nothing reaches the sink");
        // Plain text passes unchanged; after finish nothing more is taken.
        Recorder plain = new Recorder();
        LiveUiStreamParser q = new LiveUiStreamParser(plain);
        eq("no blocks here, a < b and c > d\n", q.feed("no blocks here, a < b and c > d\n"), "plain text is untouched");
        q.finish("interrupted");
        eq("", q.feed("<<<LIVEUI_BLOCK id=\"late\">>>"), "nothing after finish");
        eq(List.of("finished interrupted"), plain.events, "the end is reported with the turn's status");
        // CRLF and ids folded.
        Recorder crlf = new Recorder();
        feed(new LiveUiStreamParser(crlf), List.of("<<<LIVEUI_BLOCK  ID=HERO_Card >>>\r\nexport default function H() {}\r\n<<<END_LIVEUI_BLOCK>>>\r\nok"));
        eq(List.of("open hero-card", "upsert hero-card@home #1", "finished completed"), crlf.events, "unquoted, upper-case id folded; CRLF");
        eq("export default function H() {}\n", crlf.blocks.get(0).source, "CRLF normalised");
        eq("hero-card", LiveUiStreamParser.normalizeId(" Hero_Card "), "normalizeId");
    }

    // ------------------------------------------------------------------------------------------------ queue

    static LiveUiStreamParser.Block block(int seq, String id, String action, String source) {
        return new LiveUiStreamParser.Block(seq, LiveUiStreamParser.parseHeader(" id=\"" + id + "\" action=\"" + action + "\""), source);
    }

    /** A stand-in for LiveOsFamilies.dispatch: records calls, can hold the first apply, fails what it is told to. */
    static final class FakeBroker implements LiveUiStreamQueue.Dispatch {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<JSONObject> live = new CopyOnWriteArrayList<>();
        final List<String> appliedIds = new CopyOnWriteArrayList<>();
        final CountDownLatch firstApplyEntered = new CountDownLatch(1);
        volatile CountDownLatch holdFirstApply;
        volatile int busyLeft;
        volatile String throwFor;
        volatile java.util.Set<String> failIds = java.util.Set.of();

        @Override public JSONObject call(String action, JSONObject spec, String caller) throws Exception {
            if (action.equals("livedata/set")) { live.add(spec.getJSONObject("value")); return new JSONObject(); }
            calls.add(action);
            if (action.equals("liveui/stream/commit")) return new JSONObject().put("outcome", "noop").put("revId", "r1").put("summary", spec.getString("summary"));
            JSONArray blocks = spec.getJSONArray("blocks");
            if (firstApplyEntered.getCount() > 0) {
                firstApplyEntered.countDown();
                if (holdFirstApply != null) holdFirstApply.await(5, TimeUnit.SECONDS);
            }
            if (busyLeft > 0) { busyLeft--; throw new HotPatchRejected("LIVE_UI_BUSY", "busy"); }
            List<String> ids = new ArrayList<>();
            for (int n = 0; n < blocks.length(); n++) ids.add(blocks.getJSONObject(n).getString("id"));
            if (throwFor != null && ids.contains(throwFor)) throw new HotPatchRejected("HOTPATCH_NOT_ENABLED", "off");
            calls.set(calls.size() - 1, action + " " + ids);
            JSONArray results = new JSONArray();
            for (int n = 0; n < blocks.length(); n++) {
                JSONObject b = blocks.getJSONObject(n);
                String id = b.getString("id");
                boolean bad = failIds.contains(id);
                if (!bad) appliedIds.add(id);
                JSONObject r = new JSONObject().put("id", id).put("action", b.getString("action"))
                        .put("status", bad ? "failed" : b.getString("action").equals("remove") ? "removed" : "applied");
                if (bad) r.put("code", "LIVE_UI_COMPILE_FAILED");
                results.put(r);
            }
            return new JSONObject().put("outcome", "committed").put("results", results);
        }
    }

    static void queueOrderAndBatching() throws Exception {
        FakeBroker broker = new FakeBroker();
        broker.holdFirstApply = new CountDownLatch(1);
        LiveUiStreamQueue q = new LiveUiStreamQueue(broker, "thread-1", "turn-1", 1000, 1);
        LiveUiStreamParser parser = new LiveUiStreamParser(q);
        parser.feed("<<<LIVEUI_BLOCK id=\"hero\">>>\n" + HERO + "<<<END_LIVEUI_BLOCK>>>\n");
        check(broker.firstApplyEntered.await(5, TimeUnit.SECONDS), "the first block is applied at once, before the reply goes on");
        // While that cut is in flight, three more close: they go together, in stream order, in the next cut.
        parser.feed("<<<LIVEUI_BLOCK id=\"stats\">>>\n" + STATS + "<<<END_LIVEUI_BLOCK>>>\n<<<LIVEUI_BLOCK id=\"list\">>>\n");
        parser.feed(HERO + "<<<END_LIVEUI_BLOCK>>>\n<<<LIVEUI_BLOCK id=\"hero\" action=\"remove\">>>\n");
        broker.holdFirstApply.countDown();
        parser.finish("completed");
        check(q.awaitDone(5000), "lane finished");
        eq(List.of("liveui/stream/apply [hero]", "liveui/stream/apply [stats, list, hero]", "liveui/stream/commit"), broker.calls,
                "one worker, stream order, a batch while a cut was in flight, then exactly one commit");
        eq(List.of("hero", "stats", "list", "hero"), broker.appliedIds, "order kept across batches");
        check(q.committed() != null && q.committed().getString("summary").startsWith("streamed UI: "), "the round is recorded once: " + q.committed());
        JSONObject last = broker.live.get(broker.live.size() - 1);
        eq("done", last.getString("state"), "the board stops breathing at the end");
        check(broker.live.stream().anyMatch(v -> "stats".equals(v.opt("pending"))), "the block being written is published (placeholder)");
        eq("turn-1", last.getString("turn"), "progress names the turn");

        // A turn without blocks starts nothing: no dispatch, no commit, no progress.
        FakeBroker idle = new FakeBroker();
        LiveUiStreamQueue quiet = new LiveUiStreamQueue(idle, "thread-1", "turn-2", 1000, 1);
        LiveUiStreamParser plain = new LiveUiStreamParser(quiet);
        plain.feed("just words");
        plain.finish("completed");
        check(quiet.awaitDone(5000), "idle lane finished");
        eq(List.of(), idle.calls, "no blocks: nothing dispatched");
        eq(List.of(), idle.live, "no blocks: no progress published");
    }

    static void queueFailures() throws Exception {
        // A block that does not compile is skipped; the ones after it go on; a busy patcher is waited out.
        FakeBroker broker = new FakeBroker();
        broker.failIds = java.util.Set.of("broken");
        broker.busyLeft = 2;
        LiveUiStreamQueue q = new LiveUiStreamQueue(broker, "thread-1", "turn-3", 1000, 1);
        LiveUiStreamParser parser = new LiveUiStreamParser(q);
        parser.feed("<<<LIVEUI_BLOCK id=\"broken\">>>\nexport default function () { <\n<<<END_LIVEUI_BLOCK>>>\n");
        check(waitUntil(() -> broker.calls.size() >= 1 && broker.busyLeft == 0), "busy was retried");
        parser.feed("<<<LIVEUI_BLOCK id=\"good\">>>\n" + HERO + "<<<END_LIVEUI_BLOCK>>>\n");
        parser.feed("<<<LIVEUI_BLOCK id=\"9-bad-header\">>>\nx\n<<<END_LIVEUI_BLOCK>>>\n");
        parser.finish("completed");
        check(q.awaitDone(5000), "lane finished");
        eq(List.of("good"), broker.appliedIds, "only the good block went live");
        List<String> statuses = new ArrayList<>();
        for (JSONObject r : q.log()) statuses.add(r.optString("id") + ":" + r.optString("status") + (r.has("code") ? ":" + r.optString("code") : ""));
        Collections.sort(statuses);
        eq(List.of("9-bad-header:failed:LIVE_UI_STREAM_HEADER", "broken:failed:LIVE_UI_COMPILE_FAILED", "good:applied"), statuses, "each outcome logged");
        eq("liveui/stream/commit", broker.calls.get(broker.calls.size() - 1), "what went live is recorded");

        // The broker refusing a whole batch costs those blocks only; nothing live → no commit.
        FakeBroker off = new FakeBroker();
        off.throwFor = "a";
        LiveUiStreamQueue q2 = new LiveUiStreamQueue(off, "thread-1", "turn-4", 1000, 1);
        LiveUiStreamParser p2 = new LiveUiStreamParser(q2);
        p2.feed("<<<LIVEUI_BLOCK id=\"a\">>>\n" + HERO + "<<<END_LIVEUI_BLOCK>>>\n");
        p2.finish("completed");
        check(q2.awaitDone(5000), "lane finished");
        eq("HOTPATCH_NOT_ENABLED", q2.log().get(0).optString("code"), "the refusal is the block's result");
        check(!off.calls.contains("liveui/stream/commit"), "nothing went live: no version recorded " + off.calls);
        eq("done", off.live.get(off.live.size() - 1).getString("state"), "and the board stops breathing");
    }

    interface Condition { boolean holds() throws Exception; }
    static boolean waitUntil(Condition c) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) { if (c.holds()) return true; Thread.sleep(5); }
        return c.holds();
    }

    // ------------------------------------------------------------------------------------------------ end to end

    static final String KEY_REGISTRY = LiveUiActions.STREAM_REGISTRY;
    static String blockKey(String id) { return LiveUiActions.STREAM_BLOCKS + id + ".tsx"; }
    static final String CARD_BLOCK = "import React from 'react';\nimport {Pressable, Text, View} from 'react-native';\n\n"
            + "export default function Card({width}: {width: number}) {\n"
            + "  const rows: React.ReactNode[] = [];\n"
            + "  for (let i = 0; i < 3; i++) rows.push(<Pressable key={i} onPress={() => console.log('row', i)}><Text>{`NAME · ${i}`}</Text></Pressable>);\n"
            + "  return <View style={{width}}>{rows}</View>;\n}\n";
    static String card(String name) { return CARD_BLOCK.replace("Card(", name + "(").replace("NAME", name); }
    static final String BROKEN = "import React from 'react';\nimport {Text} from 'react-native';\nexport default function Broken() { return <Text>; }\n";

    static JSONObject upsert(String id, String content) throws Exception {
        return new JSONObject().put("id", id).put("action", "upsert").put("target", "home").put("content", content);
    }

    static JSONObject stream(LiveUiHostTest.Rig rig, JSONObject... blocks) throws Exception {
        return rig.call("liveui/stream/apply", new JSONObject().put("blocks", new JSONArray(List.of(blocks))).put("waitMs", 5000));
    }

    static List<String> statuses(JSONObject answer) throws Exception {
        List<String> out = new ArrayList<>();
        JSONArray rs = answer.getJSONArray("results");
        for (int n = 0; n < rs.length(); n++) {
            JSONObject r = rs.getJSONObject(n);
            out.add(r.getString("id") + ":" + r.getString("status") + (r.has("code") ? ":" + r.getString("code") : ""));
        }
        return out;
    }

    static List<String> order(LiveUiHostTest.Rig rig) throws Exception {
        String registry = rig.call("liveui/read", new JSONObject().put("path", KEY_REGISTRY)).getString("content");
        List<String> ids = new ArrayList<>();
        for (String[] e : LiveUiActions.parseStreamOrder(registry)) ids.add(e[0]);
        return ids;
    }

    static void endToEnd(File esbuild, String esbuildSha) throws Exception {
        String shipped = new String(Files.readAllBytes(new File("system/agent-app/src/livehome/streamBlocks/registry.ts").toPath()), StandardCharsets.UTF_8);
        eq(List.of(), LiveUiActions.parseStreamOrder(shipped).stream().map(e -> e[0]).collect(java.util.stream.Collectors.toList()),
                "the shipped registry is empty and carries the order line");
        eq(shipped, LiveUiActions.renderStreamRegistry(List.of()), "the broker renders the empty registry as the shipped file, byte for byte");

        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig();
        try {
            rig.service.enable();
            rig.service.installKit(LiveUiHostTest.evolveKitZip().getPath());
            Map<String, String> sources = new TreeMap<>(LiveUiHistoryHostTest.sources());
            sources.put(KEY_REGISTRY, shipped);
            rig.call("liveui/kit/install", new JSONObject().put("path",
                    LiveUiHostTest.writeZip(LiveUiHostTest.kitEntries(LiveUiHostTest.BASE, sources, Files.readAllBytes(esbuild.toPath()), esbuildSha)).getPath()));
            check(rig.call("liveui/status", new JSONObject()).getBoolean("ready"), "ready");
            eq(0, rig.call("liveui/status", new JSONObject()).getJSONObject("stream").getJSONArray("blocks").length(), "status: the board is empty");

            // 1. The first block: written, listed, compiled with the registry, hot-cut in. No version yet.
            long t0 = System.nanoTime();
            JSONObject s1 = stream(rig, upsert("hero", card("Hero")));
            double firstMs = (System.nanoTime() - t0) / 1e6;
            eq("committed", s1.getString("outcome"), "first block live " + s1);
            eq(List.of("hero:applied"), statuses(s1), "hero applied");
            eq(List.of("hero"), order(rig), "registry lists hero");
            eq(List.of(blockKey("hero"), KEY_REGISTRY), sorted(rig.overlayKeys()), "block and registry in the overlay");
            String registryModule = rig.service.moduleGet(new JSONObject().put("key", KEY_REGISTRY)).getString("source");
            check(registryModule.contains(blockKey("hero")), "the registry module depends on the block " + registryModule);
            for (String key : List.of(blockKey("hero"), KEY_REGISTRY)) {
                String module = rig.service.moduleGet(new JSONObject().put("key", key)).getString("source");
                LiveUiHermesHostTest.ir(module, false);
                eq(java.util.Set.of(), LiveUiHermesHostTest.ownCaptures(module), key + ": hermesc takes it, no per-iteration capture");
            }
            eq(0, rig.call("liveui/history", new JSONObject()).getInt("total"), "streaming does not fill the history");

            // 2. Three at once, the middle one broken: the build fails, each is tried alone, only the broken one is left out.
            JSONObject s2 = stream(rig, upsert("stats", card("Stats")), upsert("broken", BROKEN), upsert("list", card("List")));
            eq(List.of("stats:applied", "broken:failed:LIVE_UI_COMPILE_FAILED", "list:applied"), statuses(s2), "isolation " + s2);
            check(s2.getJSONArray("results").getJSONObject(1).has("errors"), "the compile errors come back for the broken block");
            eq(List.of("hero", "stats", "list"), order(rig), "stream order, without the broken block");
            check(!new File(rig.root, "evolve/liveui/workspace/" + blockKey("broken")).exists(), "the broken block is not left in the workspace");
            eq(List.of(blockKey("hero"), blockKey("list"), blockKey("stats"), KEY_REGISTRY), sorted(rig.overlayKeys()), "what was live stays live");

            // 3. The same id again: replaced in place, its slot kept.
            String heroModuleBefore = rig.service.moduleGet(new JSONObject().put("key", blockKey("hero"))).getString("source");
            eq(List.of("hero:applied"), statuses(stream(rig, upsert("hero", card("Hero").replace("width}}", "width, opacity: 0.9}}")))), "hero replaced");
            eq(List.of("hero", "stats", "list"), order(rig), "a replaced block keeps its place");
            check(!heroModuleBefore.equals(rig.service.moduleGet(new JSONObject().put("key", blockKey("hero"))).getString("source")), "new hero is live");

            // 4. remove; bad blocks refused up front without a build.
            JSONObject s4 = stream(rig, new JSONObject().put("id", "stats").put("action", "remove"),
                    new JSONObject().put("id", "Bad Id").put("content", HERO), upsert("nodefault", "export const x = 1;\n"),
                    upsert("elsewhere", HERO).put("target", "lock"));
            eq(List.of("Bad Id:failed:LIVE_UI_STREAM_ID", "nodefault:failed:LIVE_UI_STREAM_NO_DEFAULT", "elsewhere:failed:LIVE_UI_STREAM_TARGET", "stats:removed"),
                    statuses(s4), "remove + refusals " + s4);
            eq(List.of("hero", "list"), order(rig), "stats left the board");
            check(!new File(rig.root, "evolve/liveui/workspace/" + blockKey("stats")).exists(), "and the disk");

            // 5. The round ends: one version for all of it.
            JSONObject done = rig.call("liveui/stream/commit", new JSONObject().put("summary", "streamed UI: hero, list"));
            check(done.getBoolean("recorded"), "recorded " + done);
            JSONObject h = rig.call("liveui/history", new JSONObject());
            eq(1, h.getInt("total"), "one version for the whole round");
            eq("streamed UI: hero, list", h.getJSONArray("revisions").getJSONObject(0).getString("summary"), "its summary");
            check(h.getJSONObject("workspace").getBoolean("matchesHead"), "the workspace is that version");

            // 6. One undo takes the whole round back: the board is the shipped one, the blocks are gone.
            JSONObject u = rig.call("liveui/undo", new JSONObject().put("waitMs", 5000));
            eq("committed", u.getString("outcome"), "undo " + u);
            eq("factory", u.getString("head"), "back to the factory UI");
            eq(shipped, rig.call("liveui/read", new JSONObject().put("path", KEY_REGISTRY)).getString("content"), "registry is the shipped one");
            check(!new File(rig.root, "evolve/liveui/workspace/" + blockKey("hero")).exists(), "blocks gone");
            eq(List.of(), rig.overlayKeys(), "overlay empty");

            // 7. reset: every block leaves, the registry is the shipped file again (so it is not an edit at all).
            stream(rig, upsert("a", card("A")), upsert("b", card("B")));
            eq(List.of("a", "b"), order(rig), "two blocks");
            JSONObject reset = stream(rig, new JSONObject().put("action", "reset"));
            eq(List.of(":reset"), statuses(reset), "reset " + reset);
            eq(shipped, rig.call("liveui/read", new JSONObject().put("path", KEY_REGISTRY)).getString("content"), "reset → shipped registry");
            eq(List.of(), rig.overlayKeys(), "overlay empty after reset");

            // 8. A board that lost its order line is refused with a clear code, not guessed at.
            rig.write(KEY_REGISTRY, "export const streamBlocks = [];\n");
            JSONObject lost = stream(rig, upsert("z", card("Z")));
            eq(List.of("z:failed:LIVE_UI_STREAM_REGISTRY"), statuses(lost), "registry without its order line " + lost);
            TIMINGS.add("stream: first block live in " + Math.round(firstMs) + " ms (compile " + s1.opt("compileMs") + " ms, host)");
        } finally {
            rig.close();
        }
    }

    static List<String> sorted(List<String> in) { List<String> out = new ArrayList<>(in); Collections.sort(out); return out; }
}
