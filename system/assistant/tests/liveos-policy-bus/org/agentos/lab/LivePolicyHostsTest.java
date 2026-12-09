// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import static org.agentos.lab.PolicyBusHarness.*;

import com.haipro.live.policy.PolicyRejected;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * PR A3, the transports (spec §5.12 A3): a host directory replaced by a link, owned by someone else or swapped in
 * the middle of a delivery; receipts that are torn, foreign or oversize; hosts.json strictness; the sysprop adapter
 * (write, read back, roll back, revert, reset, drift); the in-process host.
 */
public final class LivePolicyHostsTest {
    /** File ops that report another owner for one path (a non-root test cannot chown). */
    static final class FakeOwner extends LivePolicyHosts.Jvm {
        volatile String path;
        volatile int uid;

        @Override public LivePolicyHosts.Stat lstat(String p) throws IOException {
            LivePolicyHosts.Stat s = super.lstat(p);
            if (s != null && p.equals(path)) return new LivePolicyHosts.Stat(s.dir, s.link, s.regular, uid, s.gid, s.mode, s.dev, s.ino, s.size);
            return s;
        }
    }

    /** File ops that swap the host directory around the rename of a delivery. */
    static final class Swapper extends LivePolicyHosts.Jvm {
        volatile Path dir, replacement;
        volatile boolean before, after, asLink;

        @Override public void rename(String from, String to) throws IOException {
            if (dir != null && from.startsWith(dir + "/.") && before) swap();
            super.rename(from, to);
            if (dir != null && to.startsWith(dir + "/") && after) swap();
        }

        private void swap() throws IOException {
            Files.move(dir, dir.resolveSibling(dir.getFileName() + ".moved"));
            if (asLink) Files.createSymbolicLink(dir, replacement);
            else Files.move(replacement, dir);
            dir = null;
        }
    }

    public static void main(String[] args) throws Exception {
        test("host dir is a symbolic link: refused (DIR_UNSAFE), nothing written where it points", () -> {
            try (Rig r = new Rig("dir-symlink", false, false)) {
                Path decoy = r.base.resolve("system-dir");
                Files.createDirectories(decoy);
                Files.createSymbolicLink(r.agentDir, decoy);
                Map<String, Object> agent = map(map(r.put(variant(imeTable(), "x")).get("hosts")).get("agent"));
                eq("failed", agent.get("state"), "failed");
                eq(LivePolicyHosts.DIR_UNSAFE, agent.get("code"), "code");
                eq(0, names(decoy).size(), "nothing in the link target");
                eq(1L, seqOf(r.truth()), "the truth still records the put (the host is out of sync, status says so)");
                Map<String, Object> st = map(map(map(list(r.bus.status(IME).get("tables")).get(0)).get("hosts")).get("agent"));
                eq("unreadable", st.get("state"), "status: host directory unsafe");
                eq(LivePolicyHosts.TRACE_UNAVAILABLE, code(() -> r.bus.trace(IME, "agent", 10)), "no trace through a link");
                Map<String, Object> reset = map(map(r.bus.reset(IME).get("hosts")).get("agent"));
                eq(LivePolicyHosts.DIR_UNSAFE, reset.get("code"), "no delete through a link either");
            }
        });

        test("host dir owned by another uid than its parent, or by root: refused", () -> {
            FakeOwner ops = new FakeOwner();
            try (Rig r = new Rig("dir-owner", true, false, ops)) {
                ops.path = r.agentDir.toString();
                ops.uid = 4242;
                Map<String, Object> agent = map(map(r.put(variant(imeTable(), "x")).get("hosts")).get("agent"));
                eq(LivePolicyHosts.DIR_UNSAFE, agent.get("code"), "foreign owner");
                check(String.valueOf(agent.get("detail")).contains("4242"), "detail names the uid: " + agent);
                ops.uid = 0;
                ops.path = r.agentDir.toString();
                agent = map(map(r.put(variant(imeTable(), "y")).get("hosts")).get("agent"));
                eq(LivePolicyHosts.DIR_UNSAFE, agent.get("code"), "root-owned (not an app directory)");
                eq(0, names(r.agentDir).size(), "nothing written");
                ops.path = null;
                r.bus.reconcile(IME);
                eq(2L, seqOf(r.hostInbox()), "once the owner is right, reconcile delivers the truth");
            }
        });

        test("host dir swapped for a link just before the rename: DIR_CHANGED, the link target stays empty", () -> {
            Swapper ops = new Swapper();
            try (Rig r = new Rig("swap-before", true, false, ops)) {
                Path decoy = r.base.resolve("decoy");
                Files.createDirectories(decoy);
                ops.dir = r.agentDir;
                ops.replacement = decoy;
                ops.before = true;
                ops.asLink = true;
                Map<String, Object> agent = map(map(r.put(variant(imeTable(), "x")).get("hosts")).get("agent"));
                eq(LivePolicyHosts.DIR_CHANGED, agent.get("code"), "changed");
                eq(0, names(decoy).size(), "decoy empty");
                Path moved = r.agentDir.resolveSibling("live_policy.moved");
                // The JVM fallback cannot pin the directory, so the temporary file stays behind in the moved one (on
                // the phone the pinned /proc/self/fd path removes it). Either way it is a dot-file hosts ignore, and
                // never the table name.
                check(names(moved).stream().allMatch(n -> n.startsWith(".") && n.endsWith(".tmp")), "only a dot temporary: " + names(moved));
            }
        });

        test("host dir replaced right after the rename: DIR_CHANGED, and nothing is deleted by name in the new one", () -> {
            Swapper ops = new Swapper();
            try (Rig r = new Rig("swap-after", true, false, ops)) {
                Path fresh = r.base.resolve("fresh");
                Files.createDirectories(fresh);
                Files.write(fresh.resolve(IME + ".json"), utf8("someone else's file"));
                ops.dir = r.agentDir;
                ops.replacement = fresh;
                ops.after = true;
                Map<String, Object> agent = map(map(r.put(variant(imeTable(), "x")).get("hosts")).get("agent"));
                eq(LivePolicyHosts.DIR_CHANGED, agent.get("code"), "changed");
                eq("someone else's file", text(read(r.agentDir.resolve(IME + ".json"))), "the new directory's file is untouched");
            }
        });

        test("torn, foreign, oversize, linked receipts read as 'unreadable' with a code; never an exception", () -> {
            try (Rig r = new Rig("receipts", true, true)) {
                r.put(variant(imeTable(), "v1"));
                Map<String, Object> good = r.awaitActive(1);
                r.host.paused = true;
                Path receipt = r.agentDir.resolve(".status/" + IME + ".json");
                byte[] valid = read(receipt);
                LivePolicyHosts.Jvm ops = new LivePolicyHosts.Jvm();
                int unreadable = 0, readable = 0;
                for (int cut = 0; cut < valid.length; cut++) {
                    Files.write(receipt, Arrays.copyOf(valid, cut));
                    Map<String, Object> m = LivePolicyHosts.readReceipt(ops, receipt.toString(), IME);
                    if (m != null && "unreadable".equals(m.get("state"))) {
                        unreadable++;
                        eq(LivePolicyHosts.RECEIPT_UNREADABLE, m.get("code"), "code at cut " + cut);
                    } else {
                        readable++;
                    }
                }
                eq(valid.length, unreadable + readable, "every truncation answered");
                check(readable <= 1, "a truncated receipt is never taken for a valid one (only the whole file can parse): " + readable);
                Random rnd = new Random(7);
                for (int i = 0; i < 500; i++) {
                    byte[] m = valid.clone();
                    for (int k = 0; k < 1 + rnd.nextInt(6); k++) m[rnd.nextInt(m.length)] = (byte) rnd.nextInt(256);
                    Files.write(receipt, m);
                    LivePolicyHosts.readReceipt(ops, receipt.toString(), IME); // must not throw
                }
                Files.write(receipt, utf8(text(valid).replace("\"id\": \"" + IME + "\"", "\"id\": \"other\"")));
                eq("unreadable", LivePolicyHosts.readReceipt(ops, receipt.toString(), IME).get("state"), "another id");
                Files.write(receipt, utf8(text(valid).replace("haipro.policy-status/1", "haipro.policy-status/9")));
                eq("unreadable", LivePolicyHosts.readReceipt(ops, receipt.toString(), IME).get("state"), "another schema");
                byte[] big = new byte[LivePolicyHosts.MAX_RECEIPT_BYTES + 10];
                Arrays.fill(big, (byte) ' ');
                Files.write(receipt, big);
                eq("unreadable", LivePolicyHosts.readReceipt(ops, receipt.toString(), IME).get("state"), "oversize");
                Files.delete(receipt);
                Path elsewhere = r.base.resolve("elsewhere.json");
                Files.write(elsewhere, valid);
                Files.createSymbolicLink(receipt, elsewhere);
                eq("unreadable", LivePolicyHosts.readReceipt(ops, receipt.toString(), IME).get("state"), "a link is not followed");
                Files.delete(receipt);
                check(LivePolicyHosts.readReceipt(ops, receipt.toString(), IME) == null, "absent → null");

                // A put while the host's receipt is torn: times out cleanly, then the host's fresh receipt counts.
                Files.write(receipt, Arrays.copyOf(valid, valid.length / 2));
                r.bus.ackWaitMs = 30;
                Map<String, Object> agent = map(map(r.put(variant(imeTable(), "v2")).get("hosts")).get("agent"));
                eq("delivered", agent.get("state"), "delivered, receipt unreadable meanwhile");
                Map<String, Object> st = map(map(map(list(r.bus.status(IME).get("tables")).get(0)).get("hosts")).get("agent"));
                eq("unreadable", st.get("state"), "status reports the torn receipt");
                r.host.paused = false;
                r.awaitActive(2);
                st = map(map(map(list(r.bus.status(IME).get("tables")).get(0)).get("hosts")).get("agent"));
                eq(true, st.get("inSync"), "and recovers when the host writes again");
                check(good != null, "had a good receipt to start with");
            }
        });

        test("ackOf: a receipt names the seq (offer or active), or an unnamed refusal after the delivery; else no answer", () -> {
            Map<String, Object> r = json(utf8("{\"schema\":\"haipro.policy-status/1\",\"id\":\"x\",\"active\":{\"seq\":4,\"state\":\"trial\",\"applyMicros\":12},"
                + "\"lastOffer\":{\"seq\":4,\"result\":\"applied\",\"atMs\":1000}}"));
            eq("applied", LivePolicyBus.ackOf(r, 4, 999, false).get("state"), "named");
            eq(12L, LivePolicyBus.ackOf(r, 4, 999, false).get("applyMicros"), "apply micros");
            check(LivePolicyBus.ackOf(r, 5, 999, false) == null, "older receipt is no answer for seq 5");
            Map<String, Object> refused = json(utf8("{\"schema\":\"haipro.policy-status/1\",\"id\":\"x\",\"active\":{\"seq\":4,\"state\":\"committed\"},"
                + "\"lastOffer\":{\"result\":\"rejected\",\"code\":\"POLICY_PORT_ABI\",\"atMs\":2000}}"));
            eq("POLICY_PORT_ABI", LivePolicyBus.ackOf(refused, 5, 1999, false).get("code"), "unnamed refusal after the delivery");
            check(LivePolicyBus.ackOf(refused, 5, 2500, false) == null, "an unnamed refusal from before the delivery is no answer");
            check(LivePolicyBus.ackOf(LivePolicyHosts.unreadable("x"), 5, 0, false) == null, "unreadable is no answer");
            check(LivePolicyBus.ackOf(null, 5, 0, false) == null, "absent is no answer");
        });

        test("hosts.json: strict; a bad file falls back to the built-in host list and says so in status", () -> {
            String[][] bad = {
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[],\"extra\":1}", "POLICY_FIELD_UNKNOWN"},
                {"{\"schema\":\"haipro.policy-hosts/2\",\"hosts\":[]}", "POLICY_SCHEMA_UNSUPPORTED"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"provider\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"file\",\"dir\":\"rel/dir\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"file\",\"dir\":\"/data/../system\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"file\",\"dir\":\"/data/x/\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"file\",\"dir\":\"/data/x\",\"mode\":1}]}", "POLICY_FIELD_UNKNOWN"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"a\",\"transport\":\"inproc\"},{\"id\":\"a\",\"transport\":\"inproc\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"A b\",\"transport\":\"inproc\"}]}", "POLICY_ARG_INVALID"},
                {"{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":[{\"id\":\"s\",\"transport\":\"sysprop\",\"prefix\":\"ro.secure.\"}]}", "POLICY_ARG_INVALID"},
                {"[]", "POLICY_JSON_INVALID"},
                {"{", "POLICY_JSON_INVALID"},
            };
            for (String[] c : bad) {
                try {
                    LivePolicyHosts.parse(utf8(c[0]));
                    throw new AssertionError("accepted " + c[0]);
                } catch (PolicyRejected r) {
                    eq(c[1], r.code, c[0]);
                }
            }
            eq(5, LivePolicyHosts.parse(utf8(Rig.hostsJson("/data/user/0/x/files/live_policy").replace("]}",
                ",{\"id\":\"systemui\",\"transport\":\"file\",\"dir\":\"/data/user_de/0/com.android.systemui/files/live_policy\"},{\"id\":\"launcher\",\"transport\":\"file\",\"dir\":\"/data/l\"}]}"))).size(), "valid file");
            try (Rig r = new Rig("hosts-bad", true, false)) {
                Files.write(r.root.resolve("hosts.json"), utf8(bad[0][0]));
                r.restart();
                check(r.bus.hostsError != null && r.bus.hostsError.startsWith("POLICY_FIELD_UNKNOWN"), "error kept: " + r.bus.hostsError);
                eq(List.of("agent", "systemui", "launcher", "system_server", "broker"), new java.util.ArrayList<>(r.bus.hosts.keySet()), "built-in hosts");
                check(String.valueOf(r.bus.status(null).get("hostsError")).startsWith("POLICY_FIELD_UNKNOWN"), "status shows it");
            }
        });

        test("sysprop: every declared param written and read back; revert restores; status shows live values and drift", () -> {
            try (Rig r = new Rig("sysprop", true, false)) {
                Map<String, Object> a = r.bus.put(sysTable("{\"package\":\"com.example.home\",\"scale\":1.5}"), null, null, null, "t");
                Map<String, Object> h = map(map(a.get("hosts")).get("system_server"));
                eq("applied", h.get("state"), "applied");
                check(h.get("ackMicros") instanceof Number, "ack timed");
                eq("com.example.home", r.props.get("persist.haipro.policy.home.package"), "string");
                eq("1.5", r.props.get("persist.haipro.policy.home.scale"), "float");
                eq("true", r.props.get("persist.haipro.policy.home.own_group"), "bool default written");
                eq("2", r.props.get("persist.haipro.policy.home.slots"), "int default written");
                Map<String, Object> b = r.bus.put(sysTable("{\"package\":\"com.other\",\"own_group\":false,\"slots\":5}"), null, null, null, "t");
                eq("applied", map(map(b.get("hosts")).get("system_server")).get("state"), "second applied");
                eq("1", r.props.get("persist.haipro.policy.home.scale"), "scale back to its default");
                r.bus.revert(SYS, null, "t");
                eq("com.example.home", r.props.get("persist.haipro.policy.home.package"), "revert: old package");
                eq("true", r.props.get("persist.haipro.policy.home.own_group"), "revert: old flag");
                Map<String, Object> st = map(map(map(list(r.bus.status(SYS).get("tables")).get(0)).get("hosts")).get("system_server"));
                eq(true, st.get("inSync"), "in sync");
                eq(false, st.get("drift"), "no drift");
                r.props.values.put("persist.haipro.policy.home.slots", "7"); // someone ran setprop
                st = map(map(map(list(r.bus.status(SYS).get("tables")).get(0)).get("hosts")).get("system_server"));
                eq(true, st.get("drift"), "drift seen");
                eq(LivePolicyHosts.TRACE_UNAVAILABLE, code(() -> r.bus.trace(SYS, "system_server", 5)), "no trace in system_server");
            }
        });

        test("sysprop: a write that does not read back rolls every key back (POLICY_SYSPROP_READBACK)", () -> {
            try (Rig r = new Rig("sysprop-readback", true, false)) {
                r.bus.put(sysTable("{\"package\":\"com.first\"}"), null, null, null, "t");
                r.props.drop.add("persist.haipro.policy.home.slots");
                Map<String, Object> h = map(map(r.bus.put(sysTable("{\"package\":\"com.second\",\"slots\":6}"), null, null, null, "t").get("hosts")).get("system_server"));
                eq("rejected", h.get("state"), "rejected");
                eq(LivePolicyHosts.SYSPROP_READBACK, h.get("code"), "code");
                eq("com.first", r.props.get("persist.haipro.policy.home.package"), "package restored");
                r.props.drop.clear();
                r.props.fail.add("persist.haipro.policy.home.scale");
                h = map(map(r.bus.put(sysTable("{\"package\":\"com.third\"}"), null, null, null, "t").get("hosts")).get("system_server"));
                eq(LivePolicyHosts.SYSPROP_READBACK, h.get("code"), "a throwing setprop also rolls back");
                eq("com.first", r.props.get("persist.haipro.policy.home.package"), "still the first");
                Map<String, Object> st = map(map(map(list(r.bus.status(SYS).get("tables")).get(0)).get("hosts")).get("system_server"));
                eq(false, st.get("inSync"), "status: not in sync with the truth");
                eq(1L, st.get("seq"), "host still on seq 1");
                r.props.fail.clear();
                r.restart();
                eq("com.third", r.props.get("persist.haipro.policy.home.package"), "the restart reconcile writes the truth");
            }
        });

        test("sysprop: a value the properties cannot hold is refused before it becomes truth; reset clears the keys", () -> {
            try (Rig r = new Rig("sysprop-value", true, false)) {
                String longName = "com." + "x".repeat(100);
                eq(LivePolicyHosts.SYSPROP_VALUE, code(() -> r.bus.put(sysTable("{\"package\":\"" + longName + "\"}"), null, null, null, "t")), "92+ chars");
                eq(LivePolicyHosts.SYSPROP_VALUE, code(() -> r.bus.put(sysTable("{\"package\":\"a\\nb\"}"), null, null, null, "t")), "newline");
                check(!Files.exists(r.root.resolve("tables/" + SYS + ".json")), "no truth");
                r.bus.put(sysTable("{\"package\":\"com.ok\"}"), null, null, null, "t");
                check(!r.props.values.isEmpty(), "written");
                Map<String, Object> res = map(map(r.bus.reset(SYS).get("hosts")).get("system_server"));
                eq("reset", res.get("state"), "reset");
                check(r.props.values.isEmpty(), "every key cleared: " + r.props.values);
            }
        });

        test("inproc: the broker's own PolicyHost answers synchronously; status, trace, reset", () -> {
            try (Rig r = new Rig("inproc", true, false)) {
                Map<String, Object> a = r.bus.put(demoTable("v1"), null, null, null, "t");
                Map<String, Object> h = map(map(a.get("hosts")).get("broker"));
                eq("applied", h.get("state"), "applied at once");
                LivePolicyHosts.InprocTransport t = (LivePolicyHosts.InprocTransport) r.bus.hosts.get("broker");
                eq(a.get("digest"), t.slot(DEMO).current().digest, "the broker's slot runs it");
                Map<String, Object> st = map(map(map(list(r.bus.status(DEMO).get("tables")).get(0)).get("hosts")).get("broker"));
                eq(true, st.get("inSync"), "in sync");
                eq(0L, r.bus.trace(DEMO, "broker", 10).get("total"), "an empty ring decodes");
                eq("reset", map(map(r.bus.reset(DEMO).get("hosts")).get("broker")).get("state"), "reset");
                eq("builtin", t.slot(DEMO).source(), "back to built-in");
            }
        });

        System.out.println("LivePolicyHostsTest: " + checks + " checks passed");
    }
}
