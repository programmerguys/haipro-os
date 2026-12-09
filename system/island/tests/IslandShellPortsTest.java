/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandAccessPolicy;
import com.android.systemui.taku.island.IslandLockScreenPolicy;
import com.android.systemui.taku.island.IslandSourcePolicy;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.shell.ShellLivePolicy;
import com.haipro.live.shell.ShellPolicyDirectory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;

/**
 * C1: the real island policy classes, reading their decision / params tables through ShellLivePolicy, against the
 * code they replaced (ShellPortsReference, compiled in from system/live-kernel/tests). This catches what the kernel's
 * table-only test cannot: an input name spelt differently in the Java wiring than in the port, a dropped input, an
 * output mapped to the wrong constant. Then the live path: a SystemUI host over a real directory, a table renamed in
 * changes the answer, a bad or linked table changes nothing, deleting the file returns to the built-in table.
 */
public final class IslandShellPortsTest {
    private static int checks;

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) throw new AssertionError(what);
    }

    private static void eq(Object want, Object got, String what) {
        check(Objects.equals(want, got), what + ": expected <" + want + "> but was <" + got + ">");
    }

    private static boolean bit(int mask, int i) {
        return (mask & (1 << i)) != 0;
    }

    private static final String[] CATEGORIES = {null, "call", "alarm", "stopwatch", "media", "progress", "", "Call"};

    public static void main(String[] args) throws Exception {
        builtInTablesEqualTheOldCode();
        liveDirectory();
        System.out.println("PASS: " + checks + " island shell port checks");
    }

    private static void builtInTablesEqualTheOldCode() {
        for (int tier = -2; tier <= 7; tier++) {
            for (int m = 0; m < 128; m++) {
                boolean[] b = new boolean[7];
                for (int i = 0; i < 7; i++) b[i] = bit(m, i);
                eq(ShellPortsReference.exposure(b[0], tier, b[1], b[2], b[3], b[4], b[5], b[6]),
                    IslandLockScreenPolicy.exposure(b[0], tier, b[1], b[2], b[3], b[4], b[5], b[6]),
                    "exposure tier=" + tier + " mask=" + m);
            }
            eq(ShellPortsReference.openWhileLocked(tier), IslandLockScreenPolicy.openWhileLocked(tier), "open tier=" + tier);
            for (String category : CATEGORIES) {
                for (int m = 0; m < 4; m++) {
                    eq(ShellPortsReference.actionWhileLocked(tier, bit(m, 0), category, bit(m, 1)),
                        IslandLockScreenPolicy.actionWhileLocked(tier, bit(m, 0), category, bit(m, 1)),
                        "action tier=" + tier + " category=" + category + " mask=" + m);
                }
                eq(ShellPortsReference.actionWhileLocked(tier, true, category, false),
                    IslandLockScreenPolicy.actionWhileLocked(tier, true, category), "action/3 native");
                eq(ShellPortsReference.actionWhileLocked(tier, false, category, false),
                    IslandLockScreenPolicy.actionWhileLocked(tier, false, category), "action/3");
            }
        }
        for (String category : CATEGORIES) {
            for (int m = 0; m < 128; m++) {
                boolean[] b = new boolean[7];
                for (int i = 0; i < 7; i++) b[i] = bit(m, i);
                eq(ShellPortsReference.category(category, b[0], b[1], b[2], b[3], b[4], b[5], b[6]),
                    IslandSourcePolicy.category(category, b[0], b[1], b[2], b[3], b[4], b[5], b[6]),
                    "category=" + category + " mask=" + m);
            }
        }
        for (String method : ShellPortsReference.METHODS) {
            eq(ShellPortsReference.tier(method), IslandAccessPolicy.tier(method).name(), "tier " + method);
            eq(ShellPortsReference.targeted(method), IslandAccessPolicy.targeted(method), "targeted " + method);
        }
    }

    private static String table(String id, String kind, String body) {
        return "{\"schema\":\"haipro.policy/1\",\"id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"port\":{\"id\":\"" + id
            + "\",\"abi\":1},\"" + kind + "\":" + body + "}";
    }

    /** What the bus does: write a dot-temp file, then rename it into place (one complete file, one event). */
    private static void deliver(Path dir, PolicyHost host, String id, String json) throws IOException {
        Path tmp = dir.resolve("." + id + ".json.tmp");
        Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, dir.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        host.onFileEvent(id + ".json");
    }

    private static String receipt(Path dir, String id) throws IOException {
        return new String(Files.readAllBytes(dir.resolve(".status/" + id + ".json")), StandardCharsets.UTF_8);
    }

    private static void liveDirectory() throws Exception {
        Path dir = Files.createTempDirectory("shell-live-policy");
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            ShellPolicyDirectory io = new ShellPolicyDirectory(dir.resolve("live_policy").toFile(), scheduler, line -> {});
            io.prepare();
            Path root = io.root.toPath();
            PolicyHost host = new PolicyHost("systemui", io, 4242);
            check(ShellLivePolicy.attach(host), "attach");
            check(!ShellLivePolicy.attach(new PolicyHost("systemui", io)), "one host per process");
            String exposure = "systemui.island.lock-exposure";
            eq("builtin", ShellLivePolicy.port(exposure).source(), "starts on the built-in table");
            check(receipt(root, exposure).contains("\"builtin\""), "start-up receipt");
            check(!Files.exists(root.resolve(".status/launcher.recents.params.json")), "launcher port not registered in systemui");
            // An ordinary activity on a locked phone, allowed on the lock screen: FULL with the built-in table.
            eq(IslandLockScreenPolicy.FULL, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "built in");

            deliver(root, host, exposure, table(exposure, "decision",
                "{\"rows\":[{\"if\":{\"enabled\":false},\"out\":\"HIDDEN\"},{\"if\":{\"authenticated\":false},\"out\":\"GLYPH\"}],\"default\":\"FULL\"}"));
            eq("inbox", ShellLivePolicy.port(exposure).source(), "inbox table active");
            eq(IslandLockScreenPolicy.GLYPH, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "hot table");
            eq(IslandLockScreenPolicy.GLYPH, IslandLockScreenPolicy.exposure(true, 0, false, false, false, true, false, false), "hot table, call tier");
            check(receipt(root, exposure).contains("\"trial\""), "receipt says trial: " + receipt(root, exposure));

            // Refused: an output the port does not declare. The active table stays.
            deliver(root, host, exposure, table(exposure, "decision", "{\"rows\":[],\"default\":\"MAYBE\"}"));
            eq(IslandLockScreenPolicy.GLYPH, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "bad table ignored");
            check(receipt(root, exposure).contains("rejected"), "rejected receipt: " + receipt(root, exposure));

            // Refused: a symbolic link in place of the table.
            Path elsewhere = dir.resolve("elsewhere.json");
            Files.write(elsewhere, table(exposure, "decision", "{\"rows\":[],\"default\":\"HIDDEN\"}").getBytes(StandardCharsets.UTF_8));
            Files.delete(root.resolve(exposure + ".json"));
            host.onFileEvent(exposure + ".json"); // delete = policy/reset: back to built in
            eq("builtin", ShellLivePolicy.port(exposure).source(), "reset to built in");
            eq(IslandLockScreenPolicy.FULL, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "reset");
            Files.createSymbolicLink(root.resolve(exposure + ".json"), elsewhere);
            host.onFileEvent(exposure + ".json");
            eq(IslandLockScreenPolicy.FULL, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "link refused");
            check(receipt(root, exposure).contains("rejected"), "link rejected: " + receipt(root, exposure));
            Files.delete(root.resolve(exposure + ".json"));
            host.onFileEvent(exposure + ".json");

            // A params port: move `next` to the public tier and back.
            String access = "systemui.island.access";
            eq(IslandAccessPolicy.Tier.GLOBAL, IslandAccessPolicy.tier("next"), "next is global");
            deliver(root, host, access, table(access, "params", "{\"public\":\"capabilities, canShowIsland, next\",\"global\":\"\"}"));
            eq(IslandAccessPolicy.Tier.PUBLIC, IslandAccessPolicy.tier("next"), "next is public in the hot table");
            eq(null, IslandAccessPolicy.decide("next", false, false, false), "an untrusted caller may call next now");
            check(IslandAccessPolicy.targeted("tap"), "targeted keeps its default when the table leaves it out");
            deliver(root, host, access, table(access, "params", "{\"admin\":\"" + "x".repeat(1025) + "\"}"));
            eq(IslandAccessPolicy.Tier.PUBLIC, IslandAccessPolicy.tier("next"), "over-long value refused, table kept");
            Files.delete(root.resolve(access + ".json"));
            host.onFileEvent(access + ".json");
            eq(IslandAccessPolicy.Tier.GLOBAL, IslandAccessPolicy.tier("next"), "reset");

            // Source classification follows its table too.
            String category = "systemui.island.source-category";
            deliver(root, host, category, table(category, "decision", "{\"rows\":[{\"if\":{\"category\":\"stopwatch\"},\"out\":\"timer\"}],\"default\":\"none\"}"));
            eq("timer", IslandSourcePolicy.category("stopwatch", false, false, false, false, false, false, false), "stopwatch not ongoing");
            eq(null, IslandSourcePolicy.category("call", true, true, true, true, true, true, true), "calls dropped by the hot table");
        } finally {
            ShellLivePolicy.resetForTest();
            scheduler.shutdownNow();
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        eq(IslandLockScreenPolicy.FULL, IslandLockScreenPolicy.exposure(true, 4, false, false, false, true, false, false), "after reset");
    }
}
