/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandStateCells;
import com.android.systemui.taku.island.IslandStore;
import com.haipro.live.state.StateCells;
import com.haipro.live.state.StateLog;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * C1, spec §3.5: SystemUI's state cells over a real StateLog file. Every case writes with one "process", drops it
 * without closing (as kill -9 does) and reads with a new one on the same file.
 */
public final class IslandStateCellsTest {
    private static int checks;
    private static long wall = 1_800_000_000_000L;

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) throw new AssertionError(what);
    }

    private static void eq(Object want, Object got, String what) {
        check(Objects.equals(want, got), what + ": expected <" + want + "> but was <" + got + ">");
    }

    private static IslandStateCells open(File file, int pid) {
        return new IslandStateCells(new StateCells(new StateLog(file, StateLog.INITIAL_CAPACITY), IslandStateCells.UNIT, pid,
            () -> wall, () -> false));
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("systemui-live-state").toFile();
        File file = new File(dir, "live_state/systemui.kv");
        file.getParentFile().mkdirs();
        try {
            run(file);
        } finally {
            for (File f : file.getParentFile().listFiles()) f.delete();
            file.getParentFile().delete();
            dir.delete();
        }
        System.out.println("PASS: " + checks + " SystemUI state cell checks");
    }

    private static void run(File file) {
        IslandStateCells a = open(file, 100);
        String key = "0|com.example.music|42|null|10123"; // a real-looking notification key, with '|'
        a.saveSelection(key, true);
        a.saveExpanded(key, 7);
        a.hide("0|com.example.maps|1|nav|10200", wall + 60_000);
        a.hide("0|com.example.old|1|x|10201", wall - 1); // its lifetime already ended
        Map<String, Long> alerts = new LinkedHashMap<>();
        alerts.put(key, 50_000L);
        alerts.put("stale", 1_000L);
        a.saveAlerts(7, alerts);
        a.saveFolded(Arrays.asList(key, "k2"));

        // kill -9: a is dropped without close; b opens the same file.
        IslandStateCells b = open(file, 200);
        eq(key, b.selection().key, "selection key");
        check(b.selection().explicit, "selection explicit");
        eq(key, b.expanded().key, "expanded key");
        eq(7L, b.expanded().seq, "expanded seq");
        eq(Set.of("0|com.example.maps|1|nav|10200"), b.hidden(wall), "hidden: only unexpired");
        eq(Map.of(key, 50_000L), b.alerts(7, 60_000L), "alerts inside the cooldown (age 10 s); 59 s old one dropped");
        eq(Map.of(), b.alerts(8, 60_000L), "another boot: nothing");
        eq(Map.of(), b.alerts(7, 49_000L), "from the future (elapsedRealtime restarted): nothing");
        eq(Map.of(), b.alerts(7, 50_000L + IslandStore.ALERT_COOLDOWN_MS), "cooldown over");
        eq(new HashSet<>(Arrays.asList(key, "k2")), b.folded(), "folded");
        check(IslandStateCells.hiddenCell(key).length() <= 200 && !IslandStateCells.hiddenCell(key).contains("|"), "hashed cell key");

        // Restore rules.
        eq(key, IslandStateCells.restoreSelection(b.selection(), List.of("a", key), false), "present: restored");
        eq(null, IslandStateCells.restoreSelection(b.selection(), List.of("a"), false), "notification gone: not restored");
        eq(null, IslandStateCells.restoreSelection(b.selection(), List.of(key), true), "head alerting: not restored");
        b.saveSelection(key, false);
        eq(null, IslandStateCells.restoreSelection(open(file, 300).selection(), List.of(key), false), "automatic: not restored");

        // Clearing and retention.
        b.clearExpanded();
        b.saveSelection(null, false);
        eq(2, b.retainHidden(new HashSet<>()), "retain drops hidden keys whose notification did not come back (expired one too)");
        b.saveFolded(new ArrayList<>());
        IslandStateCells c = open(file, 400);
        eq(null, c.expanded(), "expanded cleared");
        eq(null, c.selection(), "selection cleared");
        eq(Set.of(), c.hidden(wall), "hidden retained away");
        eq(Set.of(), c.folded(), "folded cleared");

        // Lifetimes: values older than 12 h read as absent and are swept.
        c.saveSelection("k", true);
        wall += IslandStateCells.LIFETIME_MS + 1;
        eq(null, open(file, 500).selection(), "selection past its lifetime");
        check(open(file, 600).sweep() >= 1, "sweep removes expired values");

        // AI runs: at most 8, each at most 4 KB (text cut, never split inside a surrogate pair).
        IslandStateCells d = open(file, 700);
        List<Map<String, Object>> runs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("key", "n" + i);
            run.put("state", "READY");
            run.put("text", i == 0 ? "😀".repeat(3000) : "draft " + i);
            runs.add(run);
        }
        eq(8, d.saveAiRuns(runs), "eight saved");
        List<Map<String, Object>> back = open(file, 800).aiRuns();
        eq(8, back.size(), "eight read back");
        Map<String, Object> big = null;
        for (Map<String, Object> run : back) if ("n0".equals(run.get("key"))) big = run;
        check(big != null, "the long run is kept, cut");
        String text = (String) big.get("text");
        check(text.length() > 0 && text.length() < 6000, "cut text: " + text.length());
        check(!Character.isHighSurrogate(text.charAt(text.length() - 1)), "no split surrogate pair");
        d.saveAiRuns(runs.subList(1, 3));
        eq(2, open(file, 900).aiRuns().size(), "replacing drops the others");
        d.clearAiRuns();
        eq(0, open(file, 1000).aiRuns().size(), "cleared");

        // The store's own cooldown export / restore.
        IslandStore<String> store = new IslandStore<>();
        long rev = store.begin("x");
        store.put("x", rev, 10_000, 10_000, 60, 0, IslandStore.TIER_ACTIVITY, true, "data");
        long version = store.alertsVersion();
        check(version > 0, "an alert bumps the version");
        eq(Map.of("x", 10_000L), store.recentAlerts(20_000), "recent alerts");
        eq(Map.of(), store.recentAlerts(10_000 + IslandStore.ALERT_COOLDOWN_MS), "cooldown over");
        IslandStore<String> restarted = new IslandStore<>();
        Map<String, Long> saved = new HashMap<>(store.recentAlerts(20_000));
        saved.put("future", 99_999L);
        restarted.restoreAlerts(saved, 20_000);
        eq(Map.of("x", 10_000L), restarted.recentAlerts(20_000), "restored, the future entry refused");
        long r2 = restarted.begin("x");
        restarted.put("x", r2, 25_000, 25_000, 60, 0, IslandStore.TIER_ACTIVITY, true, "data");
        eq(0L, restarted.get("x").alertUntil, "same alert within the cooldown after a restart stays quiet");
        long r3 = restarted.begin("y");
        restarted.put("y", r3, 25_000, 25_000, 60, 0, IslandStore.TIER_ACTIVITY, true, "data");
        check(restarted.get("y").alertUntil > 25_000, "a different notification still alerts");
        fusionLit(file);
    }

    /** FM-C1: the lit Fusion line's deadline round-trips through kill -9 and restores only for a present activity. */
    private static void fusionLit(File file) {
        String key = "0|org.agentos.agent|7|fusion|10001";
        IslandStateCells a = open(file, 1100);
        a.saveLit(key, wall, wall + 10_000);
        IslandStateCells b = open(file, 1200); // kill -9 between
        IslandStateCells.Lit lit = b.lit(wall + 3_000);
        check(lit != null, "lit line survives the restart");
        eq(key, lit.key, "lit key");
        eq(wall, lit.since, "lit since");
        eq(wall + 10_000, lit.until, "lit until: the same deadline, not another 10 s");
        eq(key, IslandStateCells.restoreLit(lit, List.of("other", key)).key, "activity present: picked up again");
        eq(null, IslandStateCells.restoreLit(lit, List.of("other")), "notification withdrawn while down: not restored");
        eq(null, IslandStateCells.restoreLit(null, List.of(key)), "nothing saved");
        eq(null, b.lit(wall + 10_000), "deadline reached: dark");
        eq(null, b.lit(wall - 1), "clock moved back past the moment it lit: dark");
        b.saveLit(key, wall, wall + 120_000);
        eq(null, open(file, 1300).lit(wall + 1), "a window longer than the cell lives is refused");
        b.saveLit("newer", wall, wall + 10_000);
        eq("newer", open(file, 1400).lit(wall + 1).key, "one lit line at a time: newer replaces");
        b.clearLit();
        eq(null, open(file, 1500).lit(wall + 1), "cleared");
        b.saveLit(key, wall, wall + 10_000);
        wall += 61_000;
        IslandStateCells c = open(file, 1600);
        eq(null, c.lit(wall), "past the cell's own lifetime");
        check(c.sweep() >= 1, "sweep removes the old lit cell");
    }
}
