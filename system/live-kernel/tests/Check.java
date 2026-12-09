// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;

/** Tiny assertion harness for the plain-JDK host tests (no JUnit on this path, same as system/island). */
final class Check {
    interface Body { void run() throws Exception; }

    static int passed, failed;

    private Check() {}

    static Path spec() {
        return Paths.get(System.getProperty("spec", "../../spec/live-policy"));
    }

    static Path kernel() {
        return Paths.get(System.getProperty("kernel", "java"));
    }

    static byte[] read(String rel) {
        try {
            return Files.readAllBytes(spec().resolve(rel));
        } catch (IOException e) {
            throw new AssertionError("cannot read " + rel + ": " + e);
        }
    }

    static String text(String rel) {
        return new String(read(rel), StandardCharsets.UTF_8);
    }

    static PortSpec imePort() {
        try {
            return PortSpec.parse(read("ports/home.minusone.ime-focus.json"));
        } catch (PolicyRejected e) {
            throw new AssertionError(e.getMessage());
        }
    }

    static PolicyTable table(PortSpec port, byte[] bytes) {
        try {
            return PolicyParser.parse(bytes, port);
        } catch (PolicyRejected e) {
            throw new AssertionError(e.getMessage());
        }
    }

    static PolicyTable newTable(PortSpec port) { return table(port, read("tables/home.minusone.ime-focus.json")); }
    static PolicyTable oldTable(PortSpec port) { return table(port, read("fixtures/home.minusone.ime-focus.pre143.json")); }
    static PolicySlot newSlot() { return PolicySlot.fixed(newTable(imePort())); }
    static PolicySlot oldSlot() { return PolicySlot.fixed(oldTable(imePort())); }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(what + ": expected <" + expected + "> but was <" + actual + ">");
    }

    static void ok(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static String rejects(byte[] bytes, PortSpec port) {
        try {
            PolicyParser.parse(bytes, port);
            return null;
        } catch (PolicyRejected r) {
            return r.code;
        }
    }

    static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  ok   " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("  FAIL " + name + ": " + t);
            if (!(t instanceof AssertionError)) t.printStackTrace(System.out);
        }
    }

    static void finish(String suite) {
        System.out.println(suite + ": " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
