// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTrace;
import com.haipro.live.policy.PortSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * DoD ⑧: JVM micro-benchmark (logic evidence only; device numbers belong to A2). Prints and writes
 * {@code <out>/bench.json}: dispatch p50/p95 (realistic event mix, with and without the trace ring) and
 * parse + validate p50/p95 of the built-in table.
 */
public final class PolicyBench {
    static double[] percentiles(long[] samples, double divisor) {
        long[] s = samples.clone();
        Arrays.sort(s);
        return new double[] {s[s.length / 2] / divisor, s[(int) (s.length * 0.95)] / divisor, s[(int) (s.length * 0.99)] / divisor};
    }

    static long[] dispatchSamples(FsmMachine m, int samples, int batch) {
        int[] ev = new int[64];
        long[] arg = new long[64];
        java.util.Random rnd = new java.util.Random(1);
        for (int i = 0; i < 64; i++) { ev[i] = rnd.nextInt(8); arg[i] = rnd.nextInt(2); }
        long[] out = new long[samples];
        for (int s = 0; s < samples; s++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < batch; i++) m.dispatch(ev[i & 63], arg[i & 63]);
            out[s] = System.nanoTime() - t0;
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        PortSpec port = Check.imePort();
        byte[] table = Check.read("tables/home.minusone.ime-focus.json");
        PolicySlot slot = PolicySlot.fixed(port, table);
        long[] sink = {0};
        FsmMachine plain = new FsmMachine(slot, (op, a) -> sink[0] += a + 1, null, null);
        FsmMachine traced = new FsmMachine(slot, (op, a) -> sink[0] += a + 1, null, PolicyTrace.inMemory(256));
        dispatchSamples(plain, 2_000, 1_000);
        dispatchSamples(traced, 2_000, 1_000);
        double[] d = percentiles(dispatchSamples(plain, 5_000, 1_000), 1_000.0);
        double[] dt = percentiles(dispatchSamples(traced, 5_000, 1_000), 1_000.0);
        for (int i = 0; i < 3_000; i++) PolicyParser.parse(table, port);
        long[] ps = new long[5_000];
        for (int i = 0; i < ps.length; i++) {
            long t0 = System.nanoTime();
            PolicyParser.parse(table, port);
            ps[i] = System.nanoTime() - t0;
        }
        double[] p = percentiles(ps, 1.0);
        String json = String.format(java.util.Locale.ROOT,
            "{%n  \"schema\": \"haipro.policy-bench/1\",%n  \"jvm\": \"%s %s\",%n  \"os\": \"%s %s\",%n"
                + "  \"dispatchNs\": { \"p50\": %.1f, \"p95\": %.1f, \"p99\": %.1f, \"samples\": 5000, \"batch\": 1000 },%n"
                + "  \"dispatchTracedNs\": { \"p50\": %.1f, \"p95\": %.1f, \"p99\": %.1f },%n"
                + "  \"parseValidateUs\": { \"p50\": %.1f, \"p95\": %.1f, \"p99\": %.1f, \"samples\": 5000, \"tableBytes\": %d },%n"
                + "  \"note\": \"JVM logic evidence only; device numbers come from A2 (Pixel 9, n>=20).\"%n}%n",
            System.getProperty("java.vm.name"), System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
            d[0], d[1], d[2], dt[0], dt[1], dt[2], p[0] / 1000, p[1] / 1000, p[2] / 1000, table.length);
        System.out.print(json);
        Path out = Paths.get(System.getProperty("bench.out", "bench.json"));
        Files.write(out, json.getBytes(StandardCharsets.UTF_8));
        if (sink[0] == 42) System.out.println();
        Check.test("dispatch p50 within the 2 µs JVM budget (spec §1.4)", () -> Check.ok(d[0] <= 2_000, "p50 " + d[0] + " ns"));
        Check.finish("PolicyBench");
    }
}
