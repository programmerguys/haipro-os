// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import static org.agentos.lab.PolicyBusHarness.*;

import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PortSpec;
import com.haipro.live.policy.Builtins;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/**
 * PR A3 (spec §5.4): put stamps a seq, delivery before truth (and every crash point in between), receipts that
 * time out, a host directory that appears later, same-digest idempotency, revert as a new seq, reset, the inbox,
 * concurrent writers, damaged truth and seq files.
 */
public final class LivePolicyBusTest {
    /** The spec table with a note: the built-in rules under another digest, so a host applies it. */
    static byte[] v1() throws Exception { return variant(imeTable(), "v1"); }

    public static void main(String[] args) throws Exception {
        test("put: validates, stamps seq 1, 2 with digest/origin/trial, delivers, host acks within the wait", () -> {
            try (Rig r = new Rig("put-stamps", true, true)) {
                Map<String, Object> same = r.put(imeTable());
                eq(Builtins.digest(IME), same.get("digest"), "the spec table has the built-in digest");
                eq("ignored", map(map(same.get("hosts")).get("agent")).get("state"), "host ignores what it already runs");
                r.bus.reset(IME);
                Map<String, Object> a = r.put(variant(imeTable(), "v1"));
                eq(2L, a.get("seq"), "next seq");
                Map<String, Object> agent = map(map(a.get("hosts")).get("agent"));
                eq("applied", agent.get("state"), "host answered applied");
                check(agent.get("ackMicros") instanceof Number && agent.get("applyMicros") instanceof Number, "ack and apply micros: " + agent);
                Map<String, Object> bus = map(r.truth().get("bus"));
                eq(2L, bus.get("seq"), "truth seq");
                eq(a.get("digest"), bus.get("digest"), "truth digest");
                eq("test", bus.get("origin"), "origin");
                eq("auto", map(bus.get("trial")).get("mode"), "default trial mode");
                eq(3000L, map(bus.get("trial")).get("ms"), "default trial ms");
                eq(2L, seqOf(r.hostInbox()), "host inbox holds seq 2");
                eq("2", text(read(r.root.resolve("seq"))).trim(), "seq file");
                Map<String, Object> b = r.bus.put(variant(imeTable(), "v2"), "pin", 1500, "second", "test");
                eq(3L, b.get("seq"), "third seq");
                Map<String, Object> rec = r.awaitActive(3);
                eq("pin", map(rec.get("active")).get("trial"), "host runs it pinned");
                eq("second", map(r.truth().get("bus")).get("note"), "note stamped");
                eq(List.of(3L, 2L, 1L), r.bus.history.seqs(IME), "history");
                check(!Files.exists(r.root.resolve("staged/" + IME + ".json")), "staged removed after the truth");
            }
        });

        test("put: an author's bus section is replaced, not trusted (seq, digest, origin)", () -> {
            try (Rig r = new Rig("author-bus", true, true)) {
                String forged = text(imeTable()).replaceFirst("\\{", "{\"bus\":{\"seq\":999999,\"origin\":\"evil\",\"trial\":{\"mode\":\"pin\",\"ms\":200}},");
                Map<String, Object> a = r.put(utf8(forged));
                eq(1L, a.get("seq"), "bus seq, not the author's");
                eq("test", map(r.truth().get("bus")).get("origin"), "bus origin");
                eq("pin", map(a.get("trial")).get("mode"), "author's trial kept when no override");
                eq(200L, map(a.get("trial")).get("ms"), "author's trial ms kept");
                eq("1", text(read(r.root.resolve("seq"))).trim(), "seq file stays 1");
            }
        });

        test("delivery before truth: at the moment of delivery the host has seq N and the truth is still N-1", () -> {
            try (Rig r = new Rig("fanout-first", true, true)) {
                r.put(v1());
                long[] seen = new long[3];
                r.bus.crash = point -> {
                    if (point.equals("delivered")) {
                        seen[0] = seqOf(r.hostInbox());
                        seen[1] = seqOf(r.truth());
                        seen[2] = Files.exists(r.root.resolve("staged/" + IME + ".json")) ? 1 : 0;
                    }
                };
                r.put(variant(imeTable(), "two"));
                eq(2L, seen[0], "host already has seq 2");
                eq(1L, seen[1], "truth still seq 1");
                eq(1L, seen[2], "staged holds the put in flight");
                eq(2L, seqOf(r.truth()), "truth after the put");
            }
        });

        for (String point : new String[] {"staged", "delivered", "truth", "history"}) {
            test("crash after '" + point + "': restart rolls the put forward, hosts agree, no seq reused", () -> {
                try (Rig r = new Rig("crash-" + point, true, true)) {
                    r.put(v1());
                    byte[] two = variant(imeTable(), "two");
                    String digest2 = PolicyParser.parse(two, PortSpec.parse(Builtins.port(IME))).digest;
                    r.bus.crash = p -> { if (p.equals(point)) throw new SimulatedCrash(p); };
                    try {
                        r.put(two);
                        throw new AssertionError("no crash");
                    } catch (SimulatedCrash expected) {
                        // the broker died here
                    }
                    r.restart();
                    eq(2L, seqOf(r.truth()), "truth rolled forward to seq 2");
                    eq(digest2, map(r.truth().get("bus")).get("digest"), "with the staged content");
                    check(r.bus.history.seqs(IME).contains(2L), "history has seq 2");
                    check(!Files.exists(r.root.resolve("staged/" + IME + ".json")), "staged cleared");
                    eq(2L, seqOf(r.hostInbox()), "host has seq 2 (delivered at restart when the crash came first)");
                    r.awaitActive(2);
                    eq(3L, r.put(variant(imeTable(), "three")).get("seq"), "next seq is 3, never 2 again");
                }
            });
        }

        test("crash after the seq reservation: restart skips the number, never reuses it", () -> {
            try (Rig r = new Rig("crash-seq", true, true)) {
                r.put(v1());
                r.bus.crash = p -> { if (p.equals("seq")) throw new SimulatedCrash(p); };
                try { r.put(variant(imeTable(), "lost")); } catch (SimulatedCrash expected) { /* died */ }
                r.restart();
                eq(1L, seqOf(r.truth()), "nothing left the bus: truth unchanged");
                eq(1L, seqOf(r.hostInbox()), "host unchanged");
                eq(3L, r.put(variant(imeTable(), "next")).get("seq"), "seq 2 was reserved durably and is skipped");
            }
        });

        test("power loss ate staged/: host holds a newer seq than the truth → resync under a fresh seq", () -> {
            try (Rig r = new Rig("crash-powerloss", true, true)) {
                Map<String, Object> one = r.put(v1());
                r.bus.crash = p -> { if (p.equals("delivered")) throw new SimulatedCrash(p); };
                try { r.put(variant(imeTable(), "orphan")); } catch (SimulatedCrash expected) { /* died */ }
                Files.delete(r.root.resolve("staged/" + IME + ".json")); // power loss: the unsynced staged file is gone
                r.awaitActive(2);
                r.restart();
                long resync = seqOf(r.truth());
                check(resync >= 3, "truth re-stamped above the host's seq: " + resync);
                eq(one.get("digest"), map(r.truth().get("bus")).get("digest"), "truth content wins over the host's");
                Map<String, Object> rec = r.awaitActive(resync);
                eq(one.get("digest"), map(rec.get("active")).get("digest"), "host back on the truth's content");
                eq("resync after restart", map(r.truth().get("bus")).get("note"), "noted");
            }
        });

        test("receipt timeout: a hung host still gets the table; put returns after the wait with state delivered", () -> {
            try (Rig r = new Rig("ack-timeout", true, true)) {
                r.host.paused = true;
                r.bus.ackWaitMs = 50;
                long t0 = System.nanoTime();
                Map<String, Object> a = r.put(v1());
                long ms = (System.nanoTime() - t0) / 1_000_000;
                Map<String, Object> agent = map(map(a.get("hosts")).get("agent"));
                eq("delivered", agent.get("state"), "delivered, unanswered");
                eq("timeout", agent.get("receipt"), "receipt timeout");
                check(ms < 1000, "returned promptly: " + ms + " ms");
                eq(1L, seqOf(r.truth()), "truth written anyway");
                r.host.paused = false;
                r.awaitActive(1);
                Map<String, Object> st = map(list(r.bus.status(IME).get("tables")).get(0));
                eq(true, map(map(st.get("hosts")).get("agent")).get("inSync"), "status catches up once the host answers");
            }
        });

        test("host directory missing: put records pending; once it exists, reconcile (timer, next put, restart) delivers", () -> {
            try (Rig r = new Rig("pending", false, false)) {
                Map<String, Object> a = r.put(v1());
                Map<String, Object> agent = map(map(a.get("hosts")).get("agent"));
                eq("pending", agent.get("state"), "pending");
                eq(LivePolicyHosts.DIR_MISSING, agent.get("code"), "code");
                eq(1L, seqOf(r.truth()), "truth written");
                Map<String, Object> st = map(map(map(list(r.bus.status(IME).get("tables")).get(0)).get("hosts")).get("agent"));
                eq(true, st.get("pending"), "status says pending");
                r.bus.reconcilePending();
                check(!Files.exists(r.agentDir), "still nothing to deliver into");
                r.startHost(); // the app runs for the first time and creates live_policy/
                r.bus.reconcilePending();
                eq(1L, seqOf(r.hostInbox()), "delivered after the directory appeared");
                r.awaitActive(1);
                check(r.bus.pending.isEmpty(), "pending cleared");
            }
            try (Rig r = new Rig("pending-restart", false, false)) {
                r.put(v1());
                r.startHost();
                r.restart();
                eq(1L, seqOf(r.hostInbox()), "broker start delivers what was pending");
            }
            try (Rig r = new Rig("pending-nextput", false, false)) {
                r.put(v1());
                r.startHost();
                r.bus.put(sysTable("{\"slots\":3}"), null, null, null, "t"); // a put for another table catches it up
                eq(1L, seqOf(r.hostInbox()), "the next put delivers what was pending");
            }
        });

        test("same digest is idempotent: no new seq, no history entry, host file untouched; trial change is a new seq", () -> {
            try (Rig r = new Rig("idempotent", true, true)) {
                Map<String, Object> a = r.put(variant(imeTable(), "v1"));
                r.awaitActive(1);
                Object inode = Files.getAttribute(r.agentDir.resolve(IME + ".json"), "unix:ino");
                // Same rules, different whitespace and key order: same canonical digest.
                Map<String, Object> reordered = json(v1());
                byte[] compact = utf8(com.haipro.live.policy.MiniJson.write(reordered, -1));
                Map<String, Object> b = r.put(compact);
                eq(true, b.get("unchanged"), "unchanged");
                eq(a.get("seq"), b.get("seq"), "same seq");
                eq(List.of(1L), r.bus.history.seqs(IME), "no history entry");
                eq(inode, Files.getAttribute(r.agentDir.resolve(IME + ".json"), "unix:ino"), "host file not rewritten");
                eq("1", text(read(r.root.resolve("seq"))).trim(), "seq not consumed");
                Map<String, Object> c = r.bus.put(v1(), "pin", null, null, "t");
                eq(2L, c.get("seq"), "pinning the same rules is a new seq (escape from quarantine)");
            }
        });

        test("revert: old content under a new seq; default = newest version unlike the truth; explicit to", () -> {
            try (Rig r = new Rig("revert", true, true)) {
                Map<String, Object> v1 = r.put(v1());
                Map<String, Object> v2 = r.put(pre143());
                Map<String, Object> back = r.bus.revert(IME, null, "t");
                eq(3L, back.get("seq"), "revert is seq 3");
                eq(1L, back.get("revertedTo"), "to seq 1");
                eq(v1.get("digest"), back.get("digest"), "v1 content");
                eq(v1.get("digest"), map(r.awaitActive(3).get("active")).get("digest"), "host runs v1 again");
                Map<String, Object> fwd = r.bus.revert(IME, 2L, "t");
                eq(4L, fwd.get("seq"), "seq 4");
                eq(v2.get("digest"), fwd.get("digest"), "v2 content");
                eq("revert to seq 2", map(r.truth().get("bus")).get("note"), "noted");
                eq(LivePolicyBus.SEQ_UNKNOWN, code(() -> r.bus.revert(IME, 999L, "t")), "unknown seq");
                eq("POLICY_ARG_INVALID", code(() -> r.bus.revert(IME, -1L, "t")), "negative seq");
            }
            try (Rig r = new Rig("revert-empty", true, true)) {
                eq(LivePolicyBus.SEQ_UNKNOWN, code(() -> r.bus.revert(IME, null, "t")), "nothing to revert to");
            }
        });

        test("reset: truth gone, host file gone, host back on built-in; a crash in between converges at restart", () -> {
            try (Rig r = new Rig("reset", true, true)) {
                r.put(pre143());
                r.awaitActive(1);
                Map<String, Object> res = r.bus.reset(IME);
                eq(true, res.get("hadTable"), "had a table");
                eq("reset", map(map(res.get("hosts")).get("agent")).get("state"), "host acked the reset");
                check(r.truth() == null, "truth deleted");
                check(r.hostInbox() == null, "host file deleted");
                eq("builtin", map(r.receipt().get("active")).get("source"), "host on its built-in table");
                eq(List.of(1L), r.bus.history.seqs(IME), "history kept");
                eq("builtin", r.bus.get(IME, null).get("source"), "get answers the built-in table");
            }
            try (Rig r = new Rig("reset-crash", true, true)) {
                r.put(pre143());
                r.awaitActive(1);
                r.bus.crash = p -> { if (p.equals("reset-truth")) throw new SimulatedCrash(p); };
                try { r.bus.reset(IME); } catch (SimulatedCrash expected) { /* died */ }
                check(r.truth() == null && r.hostInbox() != null, "truth gone, host file still there");
                r.restart();
                check(r.hostInbox() == null, "restart finished the reset on the host");
                long deadline = System.nanoTime() + 3_000_000_000L;
                while (!"builtin".equals(map(r.receipt().get("active")).get("source")) && System.nanoTime() < deadline) Thread.sleep(2);
                eq("builtin", map(r.receipt().get("active")).get("source"), "host on built-in");
            }
        });

        test("inbox/: a renamed-in .json is a put, answered in inbox/.results; junk is answered with a code", () -> {
            try (Rig r = new Rig("inbox", true, true)) {
                Path inbox = r.root.resolve("inbox");
                Path tmp = inbox.resolve(".drop.json.part");
                Files.write(tmp, variant(imeTable(), "from-mac"));
                Files.move(tmp, inbox.resolve("drop.json"), StandardCopyOption.ATOMIC_MOVE);
                Files.write(inbox.resolve("bad.json"), utf8("{not json"));
                Files.write(inbox.resolve(".hidden.json"), imeTable());
                Files.write(inbox.resolve("readme.txt"), utf8("ignored"));
                Path outside = r.base.resolve("outside.json");
                Files.write(outside, imeTable());
                Files.createSymbolicLink(inbox.resolve("link.json"), outside);
                eq(3, r.bus.scanInbox(), "three .json files processed");
                Map<String, Object> ok = json(read(inbox.resolve(".results/drop.json")));
                eq(true, ok.get("ok"), "drop ok");
                eq(1L, ok.get("seq"), "drop stamped seq 1");
                eq("inbox drop.json", map(r.truth().get("bus")).get("note"), "noted");
                eq("inbox", map(r.truth().get("bus")).get("origin"), "origin inbox");
                Map<String, Object> bad = json(read(inbox.resolve(".results/bad.json")));
                eq(false, bad.get("ok"), "bad refused");
                eq("POLICY_JSON_INVALID", bad.get("code"), "bad code");
                Map<String, Object> link = json(read(inbox.resolve(".results/link.json")));
                eq("POLICY_JSON_INVALID", link.get("code"), "a symbolic link is refused, not followed");
                check(Files.exists(outside), "the link target is untouched");
                Set<String> left = names(inbox);
                check(!left.contains("drop.json") && !left.contains("bad.json") && !left.contains("link.json"), "processed files removed: " + left);
                check(left.contains(".hidden.json") && left.contains("readme.txt"), "others left alone");
                eq(0, r.bus.scanInbox(), "nothing left");
                for (int i = 0; i < 40; i++) Files.write(inbox.resolve("n" + i + ".json"), utf8("[]"));
                eq(16, r.bus.scanInbox(), "bounded scan");
                while (r.bus.scanInbox() > 0) { /* drain */ }
                long results = names(inbox.resolve(".results")).stream().filter(n -> n.endsWith(".json") && !n.startsWith(".")).count();
                check(results <= LivePolicyBus.MAX_RESULTS, "results bounded: " + results);
            }
        });

        test("concurrent writers: 8 threads × 10 puts → seqs 1..80, each once; truth is seq 80; history 16", () -> {
            try (Rig r = new Rig("concurrent", true, true)) {
                Set<Long> seqs = ConcurrentHashMap.newKeySet();
                List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                CountDownLatch go = new CountDownLatch(1);
                List<Thread> threads = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    int tt = t;
                    Thread th = new Thread(() -> {
                        try {
                            go.await();
                            for (int i = 0; i < 10; i++) {
                                Map<String, Object> res = r.put(variant(imeTable(), "t" + tt + "-" + i));
                                check(seqs.add(num(res.get("seq"))), "seq handed out twice: " + res.get("seq"));
                            }
                        } catch (Throwable e) {
                            errors.add(e);
                        }
                    });
                    th.start();
                    threads.add(th);
                }
                go.countDown();
                for (Thread th : threads) th.join();
                if (!errors.isEmpty()) throw new AssertionError(errors.get(0));
                TreeSet<Long> sorted = new TreeSet<>(seqs);
                eq(80, sorted.size(), "80 distinct seqs");
                eq(1L, sorted.first(), "from 1");
                eq(80L, sorted.last(), "to 80");
                eq(80L, seqOf(r.truth()), "truth is the last");
                eq(16, r.bus.history.seqs(IME).size(), "history 16");
                eq(80L, r.bus.history.seqs(IME).get(0), "history newest 80");
                r.awaitActive(80);
            }
        });

        test("damaged truth file: reads fall back to history; the next mutation rewrites it; seq keeps rising", () -> {
            try (Rig r = new Rig("damaged-truth", true, true)) {
                r.put(v1());
                Map<String, Object> two = r.put(pre143());
                Files.write(r.root.resolve("tables/" + IME + ".json"), utf8("{\"schema\":\"haipro.pol"));
                eq(two.get("digest"), r.bus.get(IME, null).get("digest"), "get answers the newest history entry");
                eq(2L, r.bus.get(IME, null).get("seq"), "at seq 2");
                r.bus.reconcile(IME);
                eq(2L, seqOf(r.truth()), "reconcile rewrote the truth");
                eq(3L, r.put(variant(imeTable(), "after")).get("seq"), "seq 3");
            }
        });

        test("seq file garbage or missing: recovery recomputes from truth, history and staged", () -> {
            try (Rig r = new Rig("seq-garbage", true, true)) {
                for (int i = 0; i < 5; i++) r.put(variant(imeTable(), "n" + i));
                Files.write(r.root.resolve("seq"), utf8("not a number"));
                r.restart();
                eq(6L, r.put(variant(imeTable(), "after-garbage")).get("seq"), "continues after 5");
                Files.delete(r.root.resolve("seq"));
                r.restart();
                eq(7L, r.put(variant(imeTable(), "after-missing")).get("seq"), "continues after 6");
            }
        });

        System.out.println("LivePolicyBusTest: " + checks + " checks passed");
    }
}
