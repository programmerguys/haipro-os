// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import static org.agentos.lab.PolicyBusHarness.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PR A3, history retention (spec §1.6 "最近 16 版", §5.12 "裁剪边界"): exactly 16 kept, numeric order across digit
 * boundaries, non-canonical names and links never counted or deleted, the truth's seq protected, crash leftovers
 * converge; and the same through the bus (get/revert at the edge of what is kept).
 */
public final class LivePolicyHistoryTest {
    static byte[] body(long seq) { return utf8("{\"seq\":" + seq + "}"); }

    static List<Long> range(long hiInclusive, int n) {
        List<Long> out = new ArrayList<>();
        for (long s = hiInclusive; s > hiInclusive - n; s--) out.add(s);
        return out;
    }

    public static void main(String[] args) throws Exception {
        test("15, 16, 17 and 40 versions: never more than 16, always the newest", () -> {
            for (int total : new int[] {15, 16, 17, 40}) {
                Path root = fresh("history-" + total);
                LivePolicyHistory h = new LivePolicyHistory(root.toString(), new LivePolicyHosts.Jvm());
                for (long s = 1; s <= total; s++) h.record("t", s, body(s));
                List<Long> seqs = h.seqs("t");
                eq(Math.min(total, LivePolicyHistory.KEEP), seqs.size(), total + " versions → kept");
                eq(range(total, Math.min(total, 16)), seqs, total + ": the newest, newest first");
                eq(Math.min(total, 16), names(root.resolve("t")).size(), total + ": nothing else on disk");
            }
        });

        test("numeric order across 9→10, 99→100, 999→1000 (a lexicographic sort would prune the wrong ones)", () -> {
            for (long top : new long[] {20, 105, 1003, 100_000_000_000_000_007L}) {
                Path root = fresh("history-digits-" + Long.toString(top).length());
                LivePolicyHistory h = new LivePolicyHistory(root.toString(), new LivePolicyHosts.Jvm());
                for (long s = Math.max(1, top - 25); s <= top; s++) h.record("t", s, body(s));
                eq(range(top, 16), h.seqs("t"), "top " + top);
                eq("{\"seq\":" + top + "}", text(h.read("t", top, 100)), "content of the newest");
                check(h.read("t", top - 16, 100) == null, "the 17th newest is gone");
            }
        });

        test("non-canonical names, sub-directories and links are neither counted nor deleted; stale temporaries are", () -> {
            Path root = fresh("history-junk");
            Path dir = root.resolve("t");
            Files.createDirectories(dir);
            String[] junk = {"abc.json", "0012.json", "-1.json", "+5.json", "12.json.bak", "1e3.json", "0.json",
                "1000000000000000000.json", "README", ".keep"};
            for (String j : junk) Files.write(dir.resolve(j), utf8("junk"));
            Files.createDirectories(dir.resolve("5.json"));
            Path outside = root.resolve("outside.json");
            Files.write(outside, utf8("outside"));
            Files.createSymbolicLink(dir.resolve("7.json"), outside);
            Files.write(dir.resolve(".3.json.deadbeef.tmp"), utf8("a killed writer's temporary"));
            LivePolicyHistory h = new LivePolicyHistory(root.toString(), new LivePolicyHosts.Jvm());
            for (long s = 1; s <= 30; s++) if (s != 5 && s != 7) h.record("t", s, body(s));
            List<Long> seqs = h.seqs("t");
            eq(16, seqs.size(), "16 counted");
            eq(30L, seqs.get(0), "newest");
            check(!seqs.contains(5L) && !seqs.contains(7L), "the directory and the link are not versions");
            Set<String> left = names(dir);
            for (String j : junk) check(left.contains(j), "junk kept: " + j);
            check(left.contains("5.json") && left.contains("7.json"), "directory and link kept");
            check(Files.exists(outside), "link target untouched");
            check(!left.contains(".3.json.deadbeef.tmp"), "stale temporary removed");
            try {
                h.read("t", 7, 100);
                throw new AssertionError("read through a link");
            } catch (java.io.IOException refused) {
                check(true, "reading through the link is refused");
            }
        });

        test("the truth's seq is never pruned, even when it falls out of the newest 16", () -> {
            Path root = fresh("history-keep");
            LivePolicyHistory h = new LivePolicyHistory(root.toString(), new LivePolicyHosts.Jvm());
            Files.createDirectories(root.resolve("t"));
            for (long s = 1; s <= 20; s++) Files.write(root.resolve("t/" + s + ".json"), body(s));
            eq(3, h.prune("t", 2), "seqs 1, 3, 4 pruned; 2 protected");
            List<Long> seqs = h.seqs("t");
            eq(17, seqs.size(), "16 + the protected one");
            check(seqs.contains(2L) && !seqs.contains(1L) && !seqs.contains(3L), "2 kept, 1 and 3 gone: " + seqs);
        });

        test("a crash between writing and pruning leaves 17; the next record converges to 16", () -> {
            Path root = fresh("history-crash");
            Files.createDirectories(root.resolve("t"));
            for (long s = 1; s <= 17; s++) Files.write(root.resolve("t/" + s + ".json"), body(s));
            LivePolicyHistory h = new LivePolicyHistory(root.toString(), new LivePolicyHosts.Jvm());
            eq(17, h.seqs("t").size(), "17 before");
            h.record("t", 18, body(18));
            eq(range(18, 16), h.seqs("t"), "16 after");
            eq(0, h.prune("t", 18), "idempotent");
        });

        test("through the bus: 40 puts keep seqs 25..40; get/revert at the edge (24 gone, 25 there)", () -> {
            try (Rig r = new Rig("history-bus", true, true)) {
                for (int i = 1; i <= 40; i++) r.put(variant(imeTable(), "n" + i));
                eq(range(40, 16), r.bus.history.seqs(IME), "kept");
                eq(LivePolicyBus.SEQ_UNKNOWN, code(() -> r.bus.get(IME, 24L)), "24 gone");
                Map<String, Object> g = r.bus.get(IME, 25L);
                eq(25L, g.get("seq"), "25 there");
                eq("history", g.get("source"), "from history");
                eq("n25", map(map(g.get("table")).get("meta")).get("note"), "its content");
                eq(LivePolicyBus.SEQ_UNKNOWN, code(() -> r.bus.revert(IME, 24L, "t")), "cannot revert to a pruned version");
                Map<String, Object> back = r.bus.revert(IME, 25L, "t");
                eq(41L, back.get("seq"), "revert to 25 is seq 41");
                eq(range(41, 16), r.bus.history.seqs(IME), "25 itself now pruned, its content lives on as 41");
                eq("n25", map(map(r.bus.get(IME, null).get("table")).get("meta")).get("note"), "truth has 25's content");
            }
        });

        System.out.println("LivePolicyHistoryTest: " + checks + " checks passed");
    }
}
