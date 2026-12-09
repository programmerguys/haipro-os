// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.PolicyTrace;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

/** The trace ring: layout, wrap-around, torn slots, reopening a mapped file, a reader racing the writer. */
public final class PolicyTraceTest {
    public static void main(String[] args) {
        Check.test("records round-trip; header layout", () -> {
            PolicyTrace t = PolicyTrace.inMemory(8);
            t.record(123_456_789L, 42, 2, 1, 1, 0, 5, 0b1110, 0b0101);
            List<PolicyTrace.Record> r = PolicyTrace.decode(t.snapshot());
            Check.eq(1, r.size(), "one record");
            PolicyTrace.Record x = r.get(0);
            Check.eq(123_456_789L, x.tNanos, "t");
            Check.eq(2, x.event, "event");
            Check.eq(1, x.arg, "arg");
            Check.eq(1, x.before, "before");
            Check.eq(0, x.after, "after");
            Check.eq(5, x.rule, "rule");
            Check.eq(0b1110L, x.opsMask, "ops");
            Check.eq(0b0101, x.flags, "flags");
            Check.eq(42, x.tableSeqLow, "seq");
            Check.eq(64 + 8 * 32, t.snapshot().length, "64-byte header + 32-byte records");
            t.record(1, 1, 0, 0, 0, 0, -1, 0, 0);
            Check.eq(-1, PolicyTrace.decode(t.snapshot()).get(1).rule, "rule -1 survives");
        });
        Check.test("wrap-around keeps the newest `capacity` records, oldest first", () -> {
            PolicyTrace t = PolicyTrace.inMemory(8);
            for (int i = 0; i < 20; i++) t.record(i, 0, i % 8, i, 0, 0, i, 0, 0);
            List<PolicyTrace.Record> r = PolicyTrace.decode(t.snapshot());
            Check.eq(8, r.size(), "8 kept");
            Check.eq(12L, r.get(0).index, "oldest");
            Check.eq(19L, r.get(7).index, "newest");
            for (PolicyTrace.Record x : r) Check.eq((long) x.arg, x.index, "record matches its index");
        });
        Check.test("lap tags survive 255 laps of wrap", () -> {
            PolicyTrace t = PolicyTrace.inMemory(2);
            for (int i = 0; i < 2 * 600; i++) t.record(i, 0, 0, i, 0, 0, 0, 0, 0);
            List<PolicyTrace.Record> r = PolicyTrace.decode(t.snapshot());
            Check.eq(2, r.size(), "both slots valid");
            Check.eq(1199, r.get(1).arg, "newest");
        });
        Check.test("a torn slot (tag mismatch) is skipped, not read", () -> {
            PolicyTrace t = PolicyTrace.inMemory(8);
            for (int i = 0; i < 5; i++) t.record(i, 0, 0, i, 0, 0, 0, 0, 0);
            byte[] b = t.snapshot();
            b[64 + 2 * 32 + 29] = (byte) 255; // mid-write
            List<PolicyTrace.Record> r = PolicyTrace.decode(b);
            Check.eq(4, r.size(), "one skipped");
            for (PolicyTrace.Record x : r) Check.ok(x.index != 2, "record 2 skipped");
        });
        Check.test("mapped file: reopening keeps the records; a foreign file is re-initialized", () -> {
            File dir = Files.createTempDirectory("trace").toFile();
            File f = new File(dir, "ime.ring");
            PolicyTrace a = PolicyTrace.map(f, 16);
            for (int i = 0; i < 5; i++) a.record(i, 9, 1, i, 0, 0, 0, 0, 0);
            PolicyTrace b = PolicyTrace.map(f, 16);
            Check.eq(5L, b.written(), "kept");
            b.record(5, 9, 1, 5, 0, 0, 0, 0, 0);
            Check.eq(6, PolicyTrace.decode(Files.readAllBytes(f.toPath())).size(), "file readable by another process");
            Files.write(f.toPath(), new byte[64 + 16 * 32]);
            Check.eq(0L, PolicyTrace.map(f, 16).written(), "zeros: fresh ring");
            Check.eq(0L, PolicyTrace.map(f, 32).written(), "other capacity: fresh ring");
            for (File x : dir.listFiles()) x.delete();
            dir.delete();
        });
        Check.test("a reader copying the mapped file while the writer laps it never sees a torn record", () -> {
            File dir = Files.createTempDirectory("trace").toFile();
            File f = new File(dir, "race.ring");
            PolicyTrace t = PolicyTrace.map(f, 32);
            Thread w = new Thread(() -> {
                for (int i = 0; i < 400_000; i++) t.record(i * 7L, i, i % 8, i, i % 3, (i + 1) % 3, i % 16, i, i);
            });
            w.start();
            int reads = 0, seen = 0;
            while (w.isAlive() || reads == 0) {
                for (PolicyTrace.Record x : PolicyTrace.decode(Files.readAllBytes(f.toPath()))) {
                    seen++;
                    if (x.tNanos != x.index * 7 || x.arg != (int) x.index || x.flags != (int) x.index || x.opsMask != x.index) {
                        throw new AssertionError("torn record " + x.index + ": t=" + x.tNanos + " arg=" + x.arg);
                    }
                }
                reads++;
            }
            w.join();
            System.out.printf("       %d concurrent reads, %d records checked%n", reads, seen);
            for (File x : dir.listFiles()) x.delete();
            dir.delete();
        });
        Check.test("garbage is rejected", () -> {
            for (byte[] b : new byte[][] {new byte[0], new byte[63], "HPTRACE1".getBytes()}) {
                try {
                    PolicyTrace.decode(b);
                    throw new AssertionError("accepted");
                } catch (com.haipro.live.policy.PolicyRejected expected) {
                    // ok
                }
            }
        });
        Check.finish("PolicyTraceTest");
    }
}
