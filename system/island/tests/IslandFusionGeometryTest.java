/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandFusionGeometry;
import com.android.systemui.taku.island.IslandFusionGeometry.Box;
import com.android.systemui.taku.island.IslandFusionGeometry.Frame;
import com.android.systemui.taku.island.IslandFusionGeometry.HintFrame;
import com.android.systemui.taku.island.IslandFusionGeometry.Line;
import com.android.systemui.taku.island.IslandFusionGeometry.Spec;
import com.android.systemui.taku.island.IslandFusionParams;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.shell.ShellLivePolicy;
import com.haipro.live.shell.ShellPolicyDirectory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * FM-C1, contract 2.4–2.6: the island-native line, hint and plate as host-run geometry and timelines. The numbers are
 * read from spec/fusion/tokens.json and the built-in systemui.island.fusion.params table, not restated here.
 */
public final class IslandFusionGeometryTest {
    private static int checks;
    private static final float D = 2.625f; // Pixel 9: 420 dpi
    private static final float CX = 540f, CY = 61f;

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) throw new AssertionError(what);
    }

    private static void near(double want, double got, String what) {
        check(Math.abs(want - got) < 1e-3, what + ": expected " + want + " but was " + got);
    }

    private static void box(Box b, double l, double t, double r, double bottom, String what) {
        near(l, b.left, what + " left");
        near(t, b.top, what + " top");
        near(r, b.right, what + " right");
        near(bottom, b.bottom, what + " bottom");
    }

    private static int argb(String text) {
        text = text.trim();
        if (text.startsWith("#")) return 0xFF000000 | Integer.parseInt(text.substring(1), 16);
        String[] p = text.substring(text.indexOf('(') + 1, text.indexOf(')')).split(",");
        int a = Math.round(Float.parseFloat(p[3].trim()) * 255);
        return a << 24 | Integer.parseInt(p[0].trim()) << 16 | Integer.parseInt(p[1].trim()) << 8 | Integer.parseInt(p[2].trim());
    }

    public static void main(String[] args) throws Exception {
        JSONObject tokens = new JSONObject(new String(Files.readAllBytes(Paths.get("../../spec/fusion/tokens.json")), StandardCharsets.UTF_8));
        defaults(tokens);
        params();
        livePort();
        positions();
        hintWidth();
        sweep();
        progress();
        flashes();
        resumeAndOff();
        hiddenDoesNotReplay();
        hint();
        eyes();
        curves();
        System.out.println("PASS: " + checks + " island Fusion geometry checks");
    }

    /** The Java defaults are the tokens: a token change that is not carried here fails. */
    private static void defaults(JSONObject tokens) throws Exception {
        Spec s = new Spec(1);
        JSONObject g = tokens.getJSONObject("notch").getJSONObject("geometry");
        JSONObject halo = tokens.getJSONObject("notch").getJSONObject("halo");
        JSONObject t = tokens.getJSONObject("timing");
        Object[][] pairs = {
            {s.lineWidth, g.getDouble("lineWidth")}, {s.lineHeight, g.getDouble("lineHeight")}, {s.lineRadius, g.getDouble("lineRadius")},
            {s.lineOffsetY, g.getDouble("lineOffsetY")}, {s.sweepFraction, g.getDouble("sweepFraction")},
            {s.progressMinFraction, g.getDouble("progressMinFraction")}, {s.haloWidth, g.getDouble("haloWidth")},
            {s.haloHeight, g.getDouble("haloHeight")}, {s.haloOffsetY, g.getDouble("haloOffsetY")},
            {s.haloOpacityRunning, halo.getDouble("opacityRunning")}, {s.haloOpacityDone, halo.getDouble("opacityDone")},
            {s.windowWidth, g.getDouble("windowWidth")}, {s.windowHeight, g.getDouble("windowHeight")},
            {s.windowOffsetX, g.getDouble("windowOffsetX")}, {s.windowOffsetY, g.getDouble("windowOffsetY")},
            {s.hintHeight, g.getDouble("hintHeight")}, {s.hintMinWidth, g.getDouble("hintMinWidth")},
            {s.hintMaxWidth, g.getDouble("hintMaxWidth")}, {s.hintTextPadding, g.getDouble("hintTextPadding")},
            {s.hintRadius, g.getDouble("hintRadius")}, {s.hintOffsetY, g.getDouble("hintOffsetY")},
            {s.hintTextCenterY, g.getDouble("hintTextCenterY")}, {s.hintCheck, g.getDouble("hintCheck")},
            {s.hintCheckGap, g.getDouble("hintCheckGap")}, {s.capsuleHeight, g.getDouble("capsuleHeight")},
            {s.plateWidth, g.getDouble("plateWidth")}, {s.plateHeight, g.getDouble("plateHeight")}, {s.plateRadius, g.getDouble("plateRadius")},
            {s.eyeWidth, g.getDouble("eyeWidth")}, {s.eyeHeight, g.getDouble("eyeHeight")}, {s.eyeRadius, g.getDouble("eyeRadius")},
            {s.eyeGap, g.getDouble("eyeGap")}, {s.eyeSquash, t.getDouble("idleBlinkSquash")}, {s.eyeShift, t.getDouble("idleThinkShift")},
            {(float) s.lineFadeMs, t.getDouble("lineFade")}, {(float) s.sweepMs, t.getDouble("lineSweep")},
            {(float) s.progressMs, t.getDouble("lineProgress")}, {(float) s.flashMs, t.getDouble("flash")},
            {(float) s.flashHoldMs, t.getDouble("flashHold")}, {(float) s.haloFadeMs, t.getDouble("haloFade")},
            {(float) s.morphMs, t.getDouble("notchMorph")}, {(float) s.contentInDelayMs, t.getDouble("cardContentInDelay")},
            {(float) s.contentInMs, t.getDouble("cardContentIn")}, {(float) s.contentOutMs, t.getDouble("cardContentOut")},
            {(float) s.reducedFadeMs, t.getDouble("reducedFade")}, {(float) s.blinkPeriodMs, t.getDouble("idleBlinkPeriod")},
            {(float) s.blinkMs, t.getDouble("idleThinkDuration")}, {IslandFusionGeometry.EXIT_FACTOR, t.getDouble("exitFactor")},
            {(float) s.flashHoldMs, t.getDouble("reducedFlashHold")},
        };
        for (int i = 0; i < pairs.length; i++) near(((Number) pairs[i][1]).doubleValue(), ((Number) pairs[i][0]).doubleValue(), "token " + i);
        JSONObject motion = tokens.getJSONObject("motion");
        for (int i = 0; i < 4; i++) {
            near(motion.getJSONArray("ease").getDouble(i), s.ease[i], "ease " + i);
            near(motion.getJSONArray("drawer").getDouble(i), s.drawer[i], "drawer " + i);
        }
        JSONObject light = tokens.getJSONObject("color").getJSONObject("light");
        check(s.brand == argb(light.getString("brand")), "brand");
        check(s.green == argb(light.getString("green")), "green");
        check(s.error == argb(light.getString("error")), "error");
        check(s.brand == argb(tokens.getJSONObject("notch").getJSONObject("color").getString("line")), "the line is brand");
        near(10_000, IslandFusionGeometry.LIT_MS, "lit window is the contract's doneLitMs default");
    }

    /** The built-in table draws the tokens: applying it changes nothing; nativeLine on, idlePlate off. */
    private static void params() {
        IslandFusionParams p = IslandFusionParams.current();
        check(p.nativeLine, "nativeLine defaults on");
        check(!p.idlePlate, "idlePlate defaults off (waiting for the designer)");
        check(p == IslandFusionParams.current(), "same table: no re-parse");
        Spec tokens = new Spec(D);
        Spec applied = p.apply(new Spec(D));
        near(tokens.lineWidth, applied.lineWidth, "line width");
        near(tokens.lineHeight, applied.lineHeight, "line height");
        near(tokens.lineRadius, applied.lineRadius, "line radius");
        near(tokens.lineOffsetY, applied.lineOffsetY, "line offset");
        near(tokens.haloOffsetY, applied.haloOffsetY, "halo offset follows the line");
        near(tokens.sweepMs, applied.sweepMs, "sweep");
        near(tokens.flashMs, applied.flashMs, "flash");
        near(tokens.flashHoldMs, applied.flashHoldMs, "flash hold");
        near(tokens.morphMs, applied.morphMs, "morph");
    }

    /**
     * The port is SystemUI's (host `systemui`): a table the bus renames in turns the native line off (and with it the
     * capabilities) or changes geometry at once; a bad value changes nothing; deleting it returns to the built-in.
     */
    private static void livePort() throws Exception {
        Path dir = Files.createTempDirectory("island-fusion-policy");
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        String id = IslandFusionParams.PORT;
        try {
            ShellPolicyDirectory io = new ShellPolicyDirectory(dir.resolve("live_policy").toFile(), scheduler, line -> {});
            io.prepare();
            Path root = io.root.toPath();
            PolicyHost host = new PolicyHost("systemui", io, 4343);
            check(ShellLivePolicy.attach(host), "attach");
            check(Files.exists(root.resolve(".status/" + id + ".json")), "the fusion port registers in SystemUI's host");
            check("builtin".equals(ShellLivePolicy.port(id).source()), "built-in until a table arrives");
            IslandFusionParams before = IslandFusionParams.current();
            deliver(root, host, id, "{\"nativeLine\":false,\"idlePlate\":true,\"lineWidthDp\":96}");
            IslandFusionParams hot = IslandFusionParams.current();
            check(hot != before, "a new table is parsed once");
            check(!hot.nativeLine && hot.idlePlate, "switches follow the hot table");
            near(96, hot.apply(new Spec(D)).lineWidth, "geometry override");
            near(2, hot.apply(new Spec(D)).lineHeight, "left-out keys keep the built-in default");
            near(1300, hot.apply(new Spec(D)).sweepMs, "left-out timing keeps the built-in default");
            check(hot == IslandFusionParams.current(), "same table: cached");
            deliver(root, host, id, "{\"lineWidthDp\":1000}");
            check(IslandFusionParams.current() == hot, "out-of-range value refused, table kept");
            Files.delete(root.resolve(id + ".json"));
            host.onFileEvent(id + ".json");
            check(IslandFusionParams.current().nativeLine, "reset to the built-in table");
        } finally {
            ShellLivePolicy.resetForTest();
            scheduler.shutdownNow();
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void deliver(Path dir, PolicyHost host, String id, String params) throws Exception {
        String json = "{\"schema\":\"haipro.policy/1\",\"id\":\"" + id + "\",\"kind\":\"params\",\"port\":{\"id\":\"" + id
            + "\",\"abi\":1},\"params\":" + params + "}";
        Path tmp = dir.resolve("." + id + ".json.tmp");
        Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, dir.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        host.onFileEvent(id + ".json");
    }

    private static void positions() {
        Spec s = new Spec(D);
        box(IslandFusionGeometry.line(s, CX, CY), CX - 38 * D, CY + 15 * D, CX + 38 * D, CY + 17 * D, "line");
        Box halo = IslandFusionGeometry.halo(s, CX, CY);
        near(CX, halo.centerX(), "halo centre x");
        near(CY + 17 * D, halo.centerY(), "halo centre y: 1 dp below the line's centre");
        near(76 * D, halo.width(), "halo width");
        near(10 * D, halo.height(), "halo height");
        box(IslandFusionGeometry.window(s, CX, CY), CX - 52 * D, CY + 6 * D, CX + 52 * D, CY + 30 * D, "line window");
        Box window = IslandFusionGeometry.window(s, CX, CY);
        Box line = IslandFusionGeometry.line(s, CX, CY);
        check(window.contains(line.left, line.top) && window.contains(line.right, line.bottom), "window holds the line");
        check(window.contains(halo.left, halo.top) && window.contains(halo.right, halo.bottom), "window holds the halo");
        box(IslandFusionGeometry.plate(s, CX, CY), CX - 62 * D, CY - 18 * D, CX + 62 * D, CY + 18 * D, "plate");
        Box[] eyes = IslandFusionGeometry.eyes(s, CX, CY, 1, 0);
        box(eyes[0], CX - 11 * D, CY - 6 * D, CX - 6 * D, CY + 6 * D, "left eye");
        box(eyes[1], CX + 6 * D, CY - 6 * D, CX + 11 * D, CY + 6 * D, "right eye");
        Box squashed = IslandFusionGeometry.eyes(s, CX, CY, .12f, 3)[0];
        near(12 * D * .12, squashed.height(), "blink squash");
        near(CY, squashed.centerY(), "blink about the eye's centre");
        near(CX - 11 * D + 3 * D, squashed.left, "glance shift");
        Box target = IslandFusionGeometry.cameraTarget(s, CX, CY);
        check(target.width() >= 44 * D && target.height() >= 44 * D, "camera target at least 44 dp");
        check(target.contains(CX, CY), "camera target holds the camera");
        Box view = IslandFusionGeometry.view(s, CX, CY);
        box(view, CX - 62 * D, CY - 24 * D, CX + 62 * D, CY + 30 * D, "view: plate, window and target");
        Box clipped = IslandFusionGeometry.clipped(view, 52 * D);
        near(0, clipped.top, "clipped to the bar's top");
        near(52 * D, clipped.bottom, "clipped to the bar's bottom");
        check(IslandFusionGeometry.lineFits(s, CY, 52 * D), "Pixel-9-like bar holds the line");
        check(!IslandFusionGeometry.lineFits(s, CY, 16 * D + CY), "a bar that ends inside the line");
        Box hint = IslandFusionGeometry.hint(s, CX, CY, 200 * D);
        box(hint, CX - 100 * D, CY - 18 * D, CX + 100 * D, CY + 52 * D, "hint");
        near(CY + 28 * D, IslandFusionGeometry.hintTextCenterY(s, CY), "hint text centre");
        // Board (.nhintw: 34 px band, align-items flex-start, 20 px line): the text line sits at the band's top, so its
        // centre is 36 + 10 below the hint's top, cy + 28 (contract 2.4 says "centred"; 2.6 and the board say this).
        near(hint.top + 36 * D + 10 * D, IslandFusionGeometry.hintTextCenterY(s, CY), "text line at the top of the lower 34 dp band");
        Box seed = IslandFusionGeometry.hintSeed(s, CX, CY);
        box(seed, CX - 16 * D, CY - 16 * D, CX + 16 * D, CY + 16 * D, "hint seed");
        box(IslandFusionGeometry.morph(seed, hint, 0), seed.left, seed.top, seed.right, seed.bottom, "morph 0");
        box(IslandFusionGeometry.morph(seed, hint, 1), hint.left, hint.top, hint.right, hint.bottom, "morph 1");
        near(16 * D, IslandFusionGeometry.morphRadius(s, 0), "seed radius");
        near(26 * D, IslandFusionGeometry.morphRadius(s, 1), "hint radius");
    }

    private static void hintWidth() {
        Spec s = new Spec(D);
        near(184 * D, IslandFusionGeometry.hintWidth(s, 10 * D, false), "short text: 184 floor");
        near(250 * D, IslandFusionGeometry.hintWidth(s, 198 * D, false), "text + 52");
        near(250 * D, IslandFusionGeometry.hintWidth(s, 173 * D, true), "text + 52 + check 18 + gap 7");
        near(320 * D, IslandFusionGeometry.hintWidth(s, 900 * D, false), "320 ceiling");
        near(268 * D, IslandFusionGeometry.hintTextRoom(s, false), "text room without check");
        near(243 * D, IslandFusionGeometry.hintTextRoom(s, true), "text room with check");
    }

    private static void sweep() {
        Spec s = new Spec(D);
        Line line = new Line(s);
        line.update("sweep", Float.NaN, "brand", false, false, 0);
        Frame f = line.frame(0, true);
        near(0, f.start, "sweep starts at the left");
        near(.36, f.width, "lit segment is 36 % of the track");
        near(0, f.lineAlpha, "fades in from 0");
        check(f.animating && f.track, "sweeping, on a backing");
        near(1, line.frame(200, true).lineAlpha, "faded in by 200 ms");
        near(.26, line.frame(300, true).haloAlpha, "running halo 26 % by 300 ms");
        near(.64, line.frame(1300, true).start, "at the right after 1300 ms");
        near(IslandFusionGeometry.bezier(s.ease, .5f) * .64, line.frame(650, true).start, "half way on the ease curve");
        near(IslandFusionGeometry.bezier(s.ease, .5f) * .64, line.frame(1950, true).start, "and back the same way");
        near(0, line.frame(2600, true).start, "back at the left after 2600 ms");
        check(line.frame(26_000_000L, true).animating, "sweeps forever");
        check(line.frame(500, true).color == s.brand, "steady colour brand");
        check(!line.frame(500, false).track, "no track without a black backing");
        Line reduced = new Line(s);
        reduced.update("sweep", Float.NaN, "brand", true, false, 0);
        Frame r = reduced.frame(500, true);
        near(1, r.width, "reduced motion: full width");
        near(0, r.start, "reduced motion: still");
        check(!r.animating, "reduced motion: no frames after the 120 ms fade");
        near(1, reduced.frame(120, true).lineAlpha, "reduced fade is 120 ms");
        Line valueless = new Line(s);
        valueless.update("progress", Float.NaN, "brand", false, false, 0);
        near(.36, valueless.frame(10, true).width, "progress without a value sweeps");
    }

    private static void progress() {
        Spec s = new Spec(D);
        Line line = new Line(s);
        line.update("progress", .03f, "brand", false, false, 0);
        near(.08, line.frame(0, true).width, "8 % floor, no grow-in on appearance");
        near(0, line.frame(0, true).start, "from the left");
        line.update("progress", .5f, "brand", false, false, 1000);
        near(.08, line.frame(1000, true).width, "change starts from the current width");
        near(.08 + (.5 - .08) * IslandFusionGeometry.bezier(s.ease, .5f), line.frame(1150, true).width, "300 ms ease");
        near(.5, line.frame(1300, true).width, "arrived");
        check(!line.frame(1300, true).animating, "still once arrived");
        line.update("progress", 1f, "brand", false, false, 1400);
        near(1, line.frame(1700, true).width, "done = full");
        line.update("solid", Float.NaN, "brand", false, false, 2000);
        near(1, line.frame(2300, true).width, "solid: full width, not moving");
        check(!line.frame(2400, true).animating, "solid does not animate");
    }

    private static void flashes() {
        Spec s = new Spec(D);
        Line lit = new Line(s);
        lit.update("sweep", Float.NaN, "brand", false, false, 0);
        lit.update("lit", Float.NaN, "green", false, false, 5000);
        check(lit.frame(5000, true).color == s.green, "done: green at once");
        check(lit.frame(5549, true).color == s.green, "green held 550 ms");
        int mid = lit.frame(5775, true).color;
        check(mid != s.green && mid != s.brand, "550–1000 ms crosses to brand");
        check(lit.frame(6000, true).color == s.brand, "brand at 1 s");
        near(1, lit.frame(5300, true).width, "full width with the flash");
        near(.42, lit.frame(5300, true).haloAlpha, "done halo 42 % by 300 ms");
        check(!lit.frame(6000, true).animating, "still after the flash");
        lit.update("lit", Float.NaN, "green", false, false, 7000);
        check(lit.frame(7000, true).color == s.brand, "the same state again does not flash again");

        Line plain = new Line(s);
        plain.update("lit", Float.NaN, "brand", false, false, 0);
        check(plain.frame(0, true).color == s.brand, "brand never flashes");

        Line fail = new Line(s);
        fail.update("sweep", Float.NaN, "brand", false, false, 0);
        fail.update("sweep", Float.NaN, "error", false, false, 3000);
        check(fail.frame(3100, true).color == s.error, "failure flashes red");
        check(fail.frame(4000, true).color == s.brand, "and returns to brand after 1 s");
        check(fail.frame(4000, true).width > .3 && fail.frame(4000, true).width < .4, "keeps sweeping meanwhile");

        Line reduced = new Line(s);
        reduced.update("lit", Float.NaN, "green", true, false, 0);
        check(reduced.frame(549, true).color == s.green, "reduced motion: green held 550 ms");
        check(reduced.frame(550, true).color == s.brand, "reduced motion: then brand at once");
    }

    private static void resumeAndOff() {
        Spec s = new Spec(D);
        Line resumed = new Line(s);
        resumed.update("lit", Float.NaN, "green", false, true, 100);
        Frame f = resumed.frame(100, true);
        check(f.color == s.brand, "picked up after a restart: no second flash");
        near(1, f.lineAlpha, "already visible");
        near(.42, f.haloAlpha, "already at the done halo");
        check(!f.animating, "nothing to animate");

        Line off = new Line(s);
        off.update("sweep", Float.NaN, "brand", false, false, 0);
        float start = off.frame(650, true).start;
        off.update("off", Float.NaN, "brand", false, false, 650);
        near(start, off.frame(650, true).start, "fading out where it was");
        near(1, off.frame(650, true).lineAlpha, "fade-out starts from full");
        check(off.frame(650 + 140, true).lineAlpha > 0, "the line's exit is not shortened by EXIT_FACTOR");
        near(0, off.frame(650 + 200, true).lineAlpha, "exit = lineFadeMs, 200 ms");
        near(0, off.frame(650 + 300, true).haloAlpha, "halo out in 300 ms");
        check(!off.frame(1000, true).visible(), "gone");
        check(!off.frame(1000, true).animating, "and idle");
        off.update("sweep", Float.NaN, "brand", false, false, 2000);
        near(0, off.frame(2000, true).lineAlpha, "a new line fades in again");
    }

    /** QA ②: covering the line (shade, heads-up, keyguard) and showing it again is not a new state — no flash. */
    private static void hiddenDoesNotReplay() {
        Spec s = new Spec(D);
        Line lit = new Line(s);
        lit.update("sweep", Float.NaN, "brand", false, false, false, 0);
        lit.update("lit", Float.NaN, "green", false, false, false, 1000);
        check(lit.frame(1000, true).color == s.green, "done flashes once");
        lit.update("lit", Float.NaN, "green", true, false, false, 1200);
        near(1, lit.frame(1200, true).lineAlpha, "hide fades from full");
        near(0, lit.frame(1400, true).lineAlpha, "hidden after the 200 ms fade");
        check(!lit.frame(1500, true).visible(), "nothing drawn once the 300 ms halo fade ends");
        lit.update("lit", Float.NaN, "green", false, false, false, 4000);
        check(lit.frame(4000, true).color == s.brand, "shown again: no second green flash");
        check(lit.frame(4100, true).color == s.brand, "and none a moment later");
        near(1, lit.frame(4000, true).width, "full width at once, no regrow");
        near(1, lit.frame(4200, true).lineAlpha, "fades back in over 200 ms");
        check(!lit.frame(4300, true).animating, "then still");
        // Hidden in the middle of the flash: showing again does not restart it.
        Line mid = new Line(s);
        mid.update("lit", Float.NaN, "green", false, false, false, 0);
        mid.update("lit", Float.NaN, "green", true, false, false, 300);
        mid.update("lit", Float.NaN, "green", false, false, false, 600);
        check(mid.frame(1000, true).color == s.brand, "the flash ends on its own clock, 1 s after the state changed");
        // A red failure, hidden and shown: no replay either.
        Line fail = new Line(s);
        fail.update("sweep", Float.NaN, "error", false, false, false, 0);
        fail.update("sweep", Float.NaN, "error", true, false, false, 2000);
        fail.update("sweep", Float.NaN, "error", false, false, false, 3000);
        check(fail.frame(3000, true).color == s.brand, "error does not re-flash on show");
        // A real change while hidden flashes at the moment it happened, not when the line reappears.
        Line changed = new Line(s);
        changed.update("sweep", Float.NaN, "brand", false, false, false, 0);
        changed.update("sweep", Float.NaN, "brand", true, false, false, 500);
        changed.update("lit", Float.NaN, "green", true, false, false, 1000);
        changed.update("lit", Float.NaN, "green", false, false, false, 3000);
        check(changed.frame(3000, true).color == s.brand, "a change made while hidden is not replayed later");
        changed.update("lit", Float.NaN, "green", true, false, false, 3200);
        changed.update("lit", Float.NaN, "green", false, false, false, 3400);
        check(changed.frame(3400, true).color == s.brand, "nor on a second show");
        // A real end and a new done line still flash.
        Line again = new Line(s);
        again.update("lit", Float.NaN, "green", false, false, false, 0);
        again.update("off", Float.NaN, "brand", false, false, false, 2000);
        again.update("lit", Float.NaN, "green", false, false, false, 5000);
        check(again.frame(5000, true).color == s.green, "a new done state after a real off flashes");
        // Hidden → shown with an in-flight change: the width still lands right.
        Line prog = new Line(s);
        prog.update("progress", .2f, "brand", false, false, false, 0);
        prog.update("progress", .2f, "brand", true, false, false, 100);
        prog.update("progress", .6f, "brand", true, false, false, 500);
        prog.update("progress", .6f, "brand", false, false, false, 900);
        near(.6, prog.frame(900, true).width, "the value reached while hidden shows at once");
    }

    private static void hint() {
        Spec s = new Spec(D);
        HintFrame a = IslandFusionGeometry.hint(s, 0, 1800, false);
        near(0, a.morph, "grows from the camera");
        near(0, a.contentAlpha, "no text yet");
        near(0, IslandFusionGeometry.hint(s, 100, 1800, false).contentAlpha, "text waits 100 ms");
        near(.5, IslandFusionGeometry.hint(s, 220, 1800, false).contentAlpha, "then 240 ms in");
        near(1, IslandFusionGeometry.hint(s, 320, 1800, false).morph, "shape done at 320 ms");
        near(IslandFusionGeometry.bezier(s.drawer, .5f), IslandFusionGeometry.hint(s, 160, 1800, false).morph, "on the drawer curve");
        HintFrame held = IslandFusionGeometry.hint(s, 1799, 1800, false);
        check(held.morph == 1 && held.contentAlpha == 1 && !held.done, "held until ms");
        near(0, IslandFusionGeometry.hint(s, 1800 + 160, 1800, false).contentAlpha, "text out in 160 ms");
        check(!IslandFusionGeometry.hint(s, 1800 + 200, 1800, false).done, "shape still leaving at 200 ms");
        HintFrame end = IslandFusionGeometry.hint(s, 1800 + 224, 1800, false);
        check(end.done && end.morph == 0, "shape back in 320 × 0.7 = 224 ms");
        HintFrame r = IslandFusionGeometry.hint(s, 60, 1800, true);
        near(1, r.morph, "reduced motion: no morph");
        near(.5, r.contentAlpha, "reduced motion: 120 ms fade");
        check(IslandFusionGeometry.hint(s, 1920, 1800, true).done, "reduced motion: out in 120 ms");
    }

    private static void eyes() {
        Spec s = new Spec(D);
        near(1, IslandFusionGeometry.eyes(s, 1000, false, false)[0], "open between blinks");
        near(1, IslandFusionGeometry.eyes(s, (long) (5200 * .93), false, false)[0], "open until 94 % of the period");
        near(.12, IslandFusionGeometry.eyes(s, (long) (5200 * .97), false, false)[0], "shut to 12 % at 97 %");
        near(.12, IslandFusionGeometry.eyes(s, 5200 + (long) (5200 * .97), false, false)[0], "every 5.2 s");
        near(1, IslandFusionGeometry.eyes(s, 5200, false, false)[0], "open again at 100 %");
        near(-3, IslandFusionGeometry.eyes(s, 0, true, false)[1], "thinking starts 3 dp left");
        near(3, IslandFusionGeometry.eyes(s, 900, true, false)[1], "3 dp right after 0.9 s");
        near(-3, IslandFusionGeometry.eyes(s, 1800, true, false)[1], "and back: alternate, continuous");
        near(0, IslandFusionGeometry.eyes(s, 450, true, false)[1], "ease-in-out passes the middle at half time");
        near(1, IslandFusionGeometry.eyes(s, (long) (5200 * .97), false, true)[0], "reduced motion: eyes still");
        near((long) Math.floor(5200 * .94) - 1000, IslandFusionGeometry.eyesIdleFor(s, 1000, false), "idle until the next blink");
        near(0, IslandFusionGeometry.eyesIdleFor(s, (long) (5200 * .95), false), "moving during a blink");
        near(0, IslandFusionGeometry.eyesIdleFor(s, 1000, true), "thinking moves every frame");
    }

    private static void curves() {
        Spec s = new Spec(D);
        near(0, IslandFusionGeometry.bezier(s.ease, 0), "ease 0");
        near(1, IslandFusionGeometry.bezier(s.ease, 1), "ease 1");
        float last = -1;
        for (int i = 0; i <= 100; i++) {
            float y = IslandFusionGeometry.bezier(s.drawer, i / 100f);
            check(y >= last - 1e-4, "drawer is monotonic at " + i);
            last = y;
        }
        // Independent check: sample the parametric curve densely and read y at the x nearest 0.5.
        float bestX = 2, bestY = 0;
        for (int i = 0; i <= 200_000; i++) {
            double u = i / 200_000.0, v = 1 - u;
            double x = 3 * v * v * u * .22 + 3 * v * u * u * .36 + u * u * u;
            if (Math.abs(x - .5) < Math.abs(bestX - .5)) {
                bestX = (float) x;
                bestY = (float) (3 * v * v * u * 1 + 3 * v * u * u * 1 + u * u * u);
            }
        }
        near(bestY, IslandFusionGeometry.bezier(s.drawer, .5f), "drawer(0.5) matches the sampled curve");
        check(IslandFusionGeometry.mix(0xFF000000, 0xFFFFFFFF, .5f) == 0xFF808080, "ARGB mix");
        check(IslandFusionGeometry.mix(s.green, s.brand, 0) == s.green && IslandFusionGeometry.mix(s.green, s.brand, 1) == s.brand, "mix ends");
    }
}
