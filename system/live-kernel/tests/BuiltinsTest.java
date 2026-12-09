// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.PolicyCli;
import com.haipro.live.policy.PortSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** DoD ⑦: Builtins.java is exactly what gen-builtins makes from spec/, and its tables are the spec's tables. */
public final class BuiltinsTest {
    public static void main(String[] args) {
        Check.test("gen-builtins --check: Builtins.java matches spec/", () -> {
            Path file = Check.kernel().resolve("com/haipro/live/policy/Builtins.java");
            String have = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            Check.ok(have.equals(PolicyCli.generateBuiltins(Check.spec())), "Builtins.java is stale: run `scripts/haipro live policy gen-builtins`");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int code = PolicyCli.run(new String[] {"gen-builtins", "--check", "--spec", Check.spec().toString(), "--out", file.toString()},
                new java.io.PrintStream(out), System.err);
            Check.eq(0, code, "CLI --check exit: " + out);
        });
        Check.test("gen-builtins --check catches drift", () -> {
            Path tmp = Files.createTempFile("Builtins", ".java");
            Files.write(tmp, "stale".getBytes(StandardCharsets.UTF_8));
            int code = PolicyCli.run(new String[] {"gen-builtins", "--check", "--spec", Check.spec().toString(), "--out", tmp.toString()},
                new java.io.PrintStream(new java.io.ByteArrayOutputStream()), System.err);
            Files.delete(tmp);
            Check.eq(1, code, "drift exit");
        });
        Check.test("built-in table and port equal the spec files", () -> {
            String id = "home.minusone.ime-focus";
            PortSpec port = PortSpec.parse(Builtins.port(id));
            Check.eq(Check.newTable(Check.imePort()).digest, Builtins.digest(id), "digest constant");
            Check.eq(Builtins.digest(id), Check.table(port, Builtins.table(id)).digest, "embedded table");
            Check.ok(java.util.Arrays.equals(Check.imePort().canonicalBytes(), port.canonicalBytes()), "embedded port");
            Check.eq(null, Builtins.table("nope"), "unknown id");
        });
        Check.finish("BuiltinsTest");
    }
}
