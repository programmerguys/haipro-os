package org.agentos.lab;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.ToolProvider;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real file catalog, broker chat input and ACP prompt. Only the remote decision and selection store are substituted. */
public final class BrokerSkillHintTest {
    private static int checks;
    private static final String A = "a".repeat(64), B = "b".repeat(64);
    private static final String APP = "taku-app-development", LIVE = "haipro-live-os";
    private static final String BUILD = "帮我做一个记分 App", EDIT = "修改主屏";
    private static final String MAIN = "78bf2145-79fa-4b72-b2b1-bbc129b5a434";
    private static final String COMPOSER = "a676cf22-6047-4041-98ee-18c4d8447bc4";
    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private final File home, task;
    private final AtomicReference<JSONArray> selected = new AtomicReference<>(new JSONArray());
    private final BrokerSkillHint.Catalog catalog;

    BrokerSkillHintTest(Path dir) throws Exception {
        home = Files.createDirectory(dir.resolve("skills")).toFile();
        task = Files.createDirectory(dir.resolve("task")).toFile();
        install(APP);
        install(LIVE);
        catalog = () -> SkillIndex.scan(home);
    }

    private Path install(String name) throws Exception {
        Path folder = Files.createDirectories(home.toPath().resolve(name));
        return Files.writeString(folder.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: advisory\n---\n");
    }

    private static JSONObject answer(String revision, Object skill) throws Exception {
        return new JSONObject().put("revision", revision).put("output", new JSONObject().put("skill", skill));
    }

    private AgyAcpChat.PreparedInput turn(String prompt, BrokerSkillHint.Program program) throws Exception {
        return turn(prompt, catalog, program);
    }

    private AgyAcpChat.PreparedInput turn(String prompt, BrokerSkillHint.Catalog source, BrokerSkillHint.Program program) throws Exception {
        BrokerSkillHint hints = new BrokerSkillHint(home, source, thread -> selected.get(), program, () -> MAIN);
        return AgyAcpChat.input(task, new JSONObject().put("prompt", prompt).put("secret", "attachment")
                .put("conversationId", MAIN).put("composerRequestId", COMPOSER), MAIN, hints);
    }

    private static void noProgram(String target) { throw new AssertionError("unexpected invocation of " + target); }
    private static final BrokerSkillHint.Program NEVER = (target, facts) -> { noProgram(target); return null; };

    private static void verify(AgyAcpChat.PreparedInput prepared, String origin, String revision, String skill) throws Exception {
        JSONObject receipt = prepared.hint;
        check(receipt.length() == 3 && receipt.getString("origin").equals(origin)
                && receipt.get("revision").equals(revision == null ? JSONObject.NULL : revision)
                && receipt.get("skill").equals(skill == null ? JSONObject.NULL : skill), "wrong receipt " + receipt);
        JSONArray input = prepared.content;
        if (skill == null) {
            check(input.length() == (origin.equals("selected") ? 2 : 1), "unexpected hint");
        } else {
            JSONObject hint = input.getJSONObject(1);
            check(input.length() == 2 && hint.getString("type").equals("skillHint") && hint.getString("name").equals(skill)
                    && hint.getString("path").endsWith("/" + skill + "/SKILL.md"), "actual block " + hint);
        }
    }

    private static String prompt(AgyAcpChat.PreparedInput turn) throws Exception {
        JSONArray blocks = AgyAcpPrompt.prompt(List.of("context"), turn.content, false, AgyAcpPrompt.DISK);
        check(blocks.getJSONObject(0).getString("text").equals("context")
                && blocks.getJSONObject(1).getString("text").equals(turn.content.getJSONObject(0).getString("text")), "main prompt unchanged");
        return blocks.getJSONObject(2).getString("text");
    }

    private void delivery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AgyAcpChat.PreparedInput first = turn(BUILD, (target, facts) -> {
            check(target.equals("agy.skillHint") && facts.length() == 3 && facts.get("prompt").equals(BUILD)
                    && facts.get("builtin").equals(APP) && facts.getJSONArray("skills").similar(new JSONArray(List.of(LIVE, APP))),
                    "minimal request " + facts);
            calls.incrementAndGet();
            return answer(A, LIVE);
        });
        verify(first, "program", A, LIVE);
        String hint = prompt(first);
        check(hint.contains(LIVE) && hint.contains("ignore this note") && !hint.contains("build and install"), "advisory ACP prompt");
        JSONArray follower = AgyAcpChat.followerInput(task, new JSONObject().put("prompt", EDIT));
        check(follower.length() == 1 && follower.getJSONObject(0).getString("text").equals(EDIT), "no second decision for follower");
        verify(turn(BUILD, (target, facts) -> answer(B, JSONObject.NULL)), "program", B, null);
        check(prompt(first).equals(hint) && calls.get() == 1, "retry reuses the captured decision");
        AgyAcpChat.PreparedInput builtin = turn(BUILD, (target, facts) -> null);
        verify(builtin, "builtin", null, APP);
        check(prompt(builtin).contains("app to build and install"), "original app hint text");
        verify(turn(EDIT, (target, facts) -> { throw new java.io.IOException("timeout"); }), "builtin", null, null);
        for (JSONObject invalid : List.of(answer("bad", LIVE), answer(A, "other"), answer(A, "../" + LIVE), answer(A, 1),
                answer(A, false), answer(A, ""), answer(A, null), answer(A, new JSONObject()),
                answer(A, LIVE).put("output", new JSONObject().put("skill", LIVE).put("path", "/other")))) {
            verify(turn(BUILD, (target, facts) -> invalid), "builtin", null, APP);
        }
        verify(turn(EDIT, () -> { throw new java.io.IOException("missing"); }, NEVER), "unavailable", null, null);
    }

    private void selectionAndCancellation() throws Exception {
        JSONArray picked = new JSONArray().put(catalog.refresh().getJSONObject(0));
        selected.set(picked);
        AgyAcpChat.PreparedInput explicit = turn(BUILD, NEVER);
        verify(explicit, "selected", null, null);
        check(prompt(explicit).startsWith("Use the Taku skill") && prompt(explicit).contains(LIVE), "selected skill wins");
        selected.set(new JSONArray());
        verify(turn(BUILD, (target, facts) -> { selected.set(picked); return answer(A, APP); }), "selected", null, null);
        selected.set(new JSONArray());
        Path cancel = task.toPath().resolve("cancel");
        verify(turn(BUILD, (target, facts) -> { Files.createFile(cancel); return answer(A, LIVE); }), "cancelled", null, null);
        verify(turn(EDIT, NEVER), "cancelled", null, null);
        Files.delete(cancel);
    }

    private AgyAcpChat.PreparedInput scoped(JSONObject request, BrokerSkillHint.Program program) throws Exception {
        BrokerSkillHint scoped = new BrokerSkillHint(home, catalog, thread -> selected.get(), program, ThreadActivity::mainThread);
        return AgyAcpChat.input(task, request, request.getString("conversationId"), scoped);
    }

    /** Use the production hub and main-thread lookup, isolated from any device or account. */
    private void mainComposer() throws Exception {
        String main = MAIN, other = "75568d44-7106-4730-98fd-10c5c07a067d";
        JSONObject request = new JSONObject().put("conversationId", main).put("prompt", BUILD)
                .put("composerRequestId", COMPOSER).put("foreground", "Taku Agent");
        HaiproControl control = new HaiproControl(null, null, null, null);
        AmbientEventStore store = new AmbientEventStore(new HaiproStateFile(task, "ambient", AmbientEventStore.VERSION),
                System::currentTimeMillis);
        control.ambient = new AmbientEventHub(store, null, java.time.ZoneId.of("UTC"));
        java.lang.reflect.Field shared = HaiproControl.class.getDeclaredField("shared");
        shared.setAccessible(true);
        Object previous = shared.get(null);
        try {
            shared.set(null, control);
            verify(scoped(request, NEVER), "builtin", null, APP);
            store.saveConfig(store.config().put("followMainThread", false).put("targetThreadId", other), 0);
            control.ambient.control("ambient/main-thread", new JSONObject().put("threadId", main));
            check(main.equals(ThreadActivity.mainThread()), "main is the reported user chat, independent from the ambient target");
            verify(scoped(request, (target, facts) -> answer(A, LIVE)), "program", A, LIVE);
            verify(scoped(new JSONObject(request.toString()).put("steerOf", "turn-1"), (target, facts) -> answer(A, LIVE)),
                    "program", A, LIVE);
            verify(scoped(new JSONObject(request.toString()).put("conversationId", other), NEVER), "builtin", null, APP);
            verify(scoped(new JSONObject(request.toString()).put("composerRequestId", "invalid"), NEVER), "builtin", null, APP);
            verify(scoped(new JSONObject().put("conversationId", main).put("prompt", BUILD), NEVER), "builtin", null, APP);
            for (String key : List.of("kind", "eventWake", "sessionSend", "background", "botTrigger", "panelUpdate",
                    "memoryNudge", "memoryId", "pollSendIntentId", "diningRideKey", "diningBookingKey")) {
                verify(scoped(new JSONObject(request.toString()).put(key, true), NEVER), "builtin", null, APP);
            }
            selected.set(new JSONArray().put(catalog.refresh().getJSONObject(0)));
            verify(scoped(request, NEVER), "selected", null, null);
            selected.set(new JSONArray());
            verify(scoped(request, (target, facts) -> {
                control.ambient.mainThread(new JSONObject().put("threadId", other));
                return answer(A, LIVE);
            }), "builtin", null, APP);
            control.ambient.mainThread(new JSONObject().put("threadId", ""));
            verify(scoped(request, NEVER), "builtin", null, APP);
        } finally {
            shared.set(null, previous);
        }
    }

    private void ownership() throws Exception {
        for (String defect : List.of("enabled", "nativeRecognized", "duplicate", "path", "name")) {
            verify(turn(BUILD, () -> {
                JSONArray rows = catalog.refresh();
                JSONObject live = rows.getJSONObject(0);
                switch (defect) {
                    case "name": live.put("name", "with\nnewline"); break;
                    case "path": live.put("path", "/outside/SKILL.md"); break;
                    case "duplicate": rows.put(new JSONObject(live.toString()).put("path", "/other")); break;
                    default: live.put(defect, false);
                }
                return rows;
            }, (target, facts) -> {
                check(facts.getJSONArray("skills").similar(new JSONArray(List.of(APP))), "excluded " + defect);
                return answer(A, LIVE);
            }), "builtin", null, APP);
        }
        JSONArray stale = catalog.refresh();
        Path file = home.toPath().resolve(LIVE).resolve("SKILL.md");
        verify(turn(BUILD, () -> stale, (target, facts) -> {
            Files.writeString(file, "---\nname: changed\ndescription: another\n---\n");
            return answer(A, LIVE);
        }), "builtin", null, APP);
        install(LIVE);
        verify(turn(BUILD, (target, facts) -> {
            Files.delete(file);
            return answer(A, LIVE);
        }), "builtin", null, APP);
        install(LIVE);
        verify(turn(BUILD, () -> stale, (target, facts) -> {
            stale.getJSONObject(0).put("enabled", false);
            return answer(A, LIVE);
        }), "builtin", null, APP);
        JSONArray disable = catalog.refresh();
        verify(turn(BUILD, () -> disable, (target, facts) -> {
            disable.getJSONObject(1).put("enabled", false);
            return null;
        }), "builtin", null, null);
        JSONArray linked = catalog.refresh();
        Path outside = Files.move(file, task.toPath().resolve("redirect.md"));
        Files.createSymbolicLink(file, outside);
        try {
            verify(turn(BUILD, () -> linked, (target, facts) -> {
                check(facts.getJSONArray("skills").similar(new JSONArray(List.of(APP))), "symlink excluded from facts");
                return answer(A, LIVE);
            }), "builtin", null, APP);
        } finally {
            Files.delete(file);
            Files.move(outside, file);
        }
    }

    private void inFlight() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<String> active = new AtomicReference<>(A);
        BrokerSkillHint.Program inFlight = (target, facts) -> {
            String captured = active.get();
            if (captured.equals(A)) {
                started.countDown();
                if (!release.await(4, TimeUnit.SECONDS)) throw new AssertionError("blocked by other input");
            }
            return answer(captured, captured.equals(A) ? LIVE : APP);
        };
        FutureTask<AgyAcpChat.PreparedInput> old = new FutureTask<>(() -> turn(EDIT, inFlight));
        new Thread(old, "old-skill-call").start();
        try {
            check(started.await(3, TimeUnit.SECONDS), "old request running");
            active.set(B);
            verify(turn(EDIT, inFlight), "program", B, APP);
        } finally { release.countDown(); }
        verify(old.get(3, TimeUnit.SECONDS), "program", A, LIVE);
    }

    private void writeReceipt() throws Exception {
        File info = new File(task, "runtime-info.json");
        JSONObject hint = new JSONObject().put("origin","program").put("revision",A);
        JSONObject entry = new JSONObject().put("turnId","t1").put("skillHint",hint);
        Files.writeString(info.toPath(),entry.toString());
        AgyAcpChat.confirmHintWrite(task, "t2", A);
        AgyAcpChat.confirmHintWrite(task, "t1", B);
        check(!TaskBroker.read(info).contains("promptWritten"), "wrong version or turn may not confirm delivery");
        AgyAcpChat.confirmHintWrite(task, "t1", A);
        check(new JSONObject(TaskBroker.read(info)).getJSONObject("skillHint").getBoolean("promptWritten"),
                "confirmed against the exact carrier version");
        Files.writeString(info.toPath(),entry.put("carrierTaskId","x").toString());
        AgyAcpChat.confirmHintWrite(task, "t1", A);
        check(!TaskBroker.read(info).contains("promptWritten"), "folded requests cannot claim a second write");
    }

    private void limits() throws Exception {
        String limit = "文".repeat(1365) + "x";
        verify(turn(limit, (target, facts) -> answer(A, LIVE)), "program", A, LIVE);
        verify(turn(limit + "x", NEVER), "builtin", null, null);
        verify(turn(BUILD + " " + "z".repeat(4096), NEVER), "builtin", null, APP);
        for (int i = 0; i < 126; i++) install("skill-" + i);
        verify(turn(EDIT, (target, facts) -> answer(A, LIVE)), "program", A, LIVE);
        install("extra");
        verify(turn(BUILD, NEVER), "builtin", null, APP);
    }

    // Run the same pre-swap entry against an incomplete staged class path, not a flag or a
    // substitute verification routine. An older return type must be refused even if the name
    // and parameter list match. No production client is initialized by these checks.
    private void stagedLinkage(Path root) throws Exception {
        File scratch = Files.createDirectory(root.resolve("selftest")).toFile();
        check(OtaSelfTest.run(scratch).startsWith(OtaUpdateManager.SELFTEST_OK), "full broker passes pre-swap linkage");
        Path older = Files.createDirectory(root.resolve("older"));
        Path source = Files.writeString(older.resolve("BrokerProgramClient.java"),
                "package org.agentos.lab; import org.json.JSONObject; final class BrokerProgramClient {"
                + "static Object invoke(String target, JSONObject facts) { throw new AssertionError(); }}");
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-d", older.toString(),
                source.toString()) == 0, "compile incompatible client");
        for (boolean missing : List.of(true, false)) {
            List<URL> urls = new ArrayList<>();
            if (!missing) urls.add(older.toUri().toURL());
            for (String item : System.getProperty("java.class.path").split(File.pathSeparator))
                urls.add(new File(item).toURI().toURL());
            try (URLClassLoader staged = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader()) {
                @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                    if (missing && name.equals(BrokerProgramClient.class.getName())) throw new ClassNotFoundException(name);
                    return super.findClass(name);
                }
            }) {
                var run = staged.loadClass(OtaSelfTest.class.getName()).getDeclaredMethod("run", File.class);
                run.setAccessible(true);
                try {
                    run.invoke(null, scratch);
                    throw new AssertionError("incomplete broker accepted");
                } catch (InvocationTargetException refused) {
                    Throwable cause = refused.getCause();
                    check((missing ? cause instanceof ClassNotFoundException : cause instanceof NoSuchMethodException)
                            && cause.getMessage().contains("BrokerProgramClient"), "refused missing or stale client: " + cause);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("broker-hints").toRealPath();
        try {
            BrokerSkillHintTest suite = new BrokerSkillHintTest(root);
            suite.stagedLinkage(root);
            suite.delivery();
            suite.selectionAndCancellation();
            suite.mainComposer();
            suite.ownership();
            suite.inFlight();
            suite.writeReceipt();
            suite.limits();
            System.out.println("BrokerSkillHintTest: " + checks + " checks passed");
        } finally { SkillUninstall.deleteTree(root); }
    }
}
