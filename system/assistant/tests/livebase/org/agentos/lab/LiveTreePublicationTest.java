// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/** Exercises the actual host file-system path. Crash boundaries are recreated explicitly.
 * Power-loss testing on device remains separate. */
public final class LiveTreePublicationTest {
    private static int checks;

    private static void check(boolean result, String reason) {
        if (!result) throw new AssertionError(reason);
        checks++;
    }

    private interface Operation { void run() throws Exception; }

    private static void fails(Operation body, String why) throws Exception {
        try { body.run(); }
        catch (IOException | HotPatchRejected expected) { checks++; return; }
        throw new AssertionError(why);
    }

    private static byte[] text(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static void tree(Path root) throws Exception {
        String key = "src/control/one.ts";
        File work = root.resolve("workspace").toFile();
        Path file = work.toPath().resolve(key);
        LiveUiWorkspace.replaceTree(work, Map.of(key, text("old")));
        LiveUiWorkspace editor = new LiveUiWorkspace(work);
        editor.write(key, text("draft"));
        editor.write("src/nested/another/two.ts", text("another"));
        check(editor.delete("src/nested/another/two.ts"), "delete acknowledged");
        check(editor.snapshot().size() == 1 && Files.readString(file).equals("draft"), "ordinary writes");

        Path stage = Files.createDirectory(root.resolve("candidate"));
        LiveUiWorkspace.scratch(stage.toFile()).write(key, text("replacement"));
        fails(() -> EvolveKit.publishTree(stage.toFile(), work, true, dir -> {
            check(Files.readString(file).equals("replacement"), "replacement readable before injected error");
            throw new IOException("injected readback failure");
        }), "failed verification was accepted");
        check(Files.readString(file).equals("draft"), "old working tree restored on readback failure");
        check(Files.readString(stage.resolve(key)).equals("replacement"), "failed candidate kept out of service");

        Path parked = root.resolve(".workspace.previous");
        Files.move(work.toPath(), parked, StandardCopyOption.ATOMIC_MOVE);
        HotPatchSigner.syncDirectory(root);
        check(EvolveKit.recoverTree(work), "recover after first rename");
        check(!EvolveKit.recoverTree(work) && Files.readString(file).equals("draft"), "recovery is idempotent");

        Files.move(work.toPath(), parked, StandardCopyOption.ATOMIC_MOVE);
        Files.move(stage, work.toPath(), StandardCopyOption.ATOMIC_MOVE);
        HotPatchSigner.syncDirectory(root);
        check(!EvolveKit.recoverTree(work) && Files.readString(file).equals("replacement"), "published replacement wins");
        check(Files.readString(parked.resolve(key)).equals("draft"), "post-crash fallback preserved");
        LiveUiWorkspace.replaceTree(work, Map.of(key, text("final")));
        check(!Files.exists(parked) && Files.readString(file).equals("final"), "next swap retires verified fallback");

        Files.createDirectory(stage);
        Files.createSymbolicLink(stage.resolve("link"), file);
        fails(() -> EvolveKit.publishTree(stage.toFile(), work, true, target -> null), "staging symlink accepted");
        check(Files.readString(file).equals("final"), "sealing failure did not touch old data");
        Path sentinel = Files.createDirectory(root.resolve("outside"));
        Files.createSymbolicLink(parked, sentinel);
        fails(() -> LiveUiWorkspace.replaceTree(work, Map.of(key, text("bad"))), "parked symlink accepted");
        check(Files.readString(file).equals("final") && Files.isDirectory(sentinel), "foreign tree untouched");
        Files.delete(parked);
    }

    private static void history(Path root) throws Exception {
        File dir = root.resolve("history").toFile();
        String key = "src/old.ts";
        LiveUiHistory history = new LiveUiHistory(dir, 1);
        LiveUiHistory.Rev first = history.record("apply", "first", "base", "a", "committed",
                Map.of(key, text("old")), true, 1);
        Path index = history.indexFile().toPath(), good = root.resolve("previous-index");
        Files.move(index, good, StandardCopyOption.ATOMIC_MOVE);
        Files.createSymbolicLink(index, good);
        fails(() -> history.record("apply", "second", "base", "b", "committed",
                Map.of(key, text("new")), true, 2), "failed index publication was accepted");
        Files.delete(index);
        Files.move(good, index, StandardCopyOption.ATOMIC_MOVE);
        check(history.head().equals(first.revId), "in-memory view reloads old durable index");
        String sha = first.tree.get(key);
        LiveUiHistory restarted = new LiveUiHistory(dir, 1);
        check(restarted.head().equals(first.revId), "original head after reopening");
        check(java.util.Arrays.equals(restarted.readObject(sha), text("old")), "failed index publication cannot prune old object");
        Path old = history.objectsDir().toPath().resolve(sha);
        Files.writeString(old, "corrupt");
        fails(() -> restarted.record("apply", "retry", "base", "other", "committed",
                Map.of(key, text("old")), true, 3), "corrupt historical object silently replaced");
        check(Files.readString(old).equals("corrupt"), "damaged history is left for explicit recovery");
        Files.writeString(old, "old");
        restarted.record("apply", "new", "base", "c", "committed", Map.of(key, text("new")), true, 4);
        check(!Files.exists(old), "retire former object after successful publication");
    }

    private static void realKits(File apk, Path root) throws Exception {
        try (LiveBaseArchive base = LiveBaseArchive.open(apk, root.resolve("inspect").toFile())) {
            File links = root.resolve("published/links").toFile();
            File sources = root.resolve("published/sources").toFile();
            EvolveKit installed = EvolveKit.install(base.evolve, links, k -> {});
            LiveUiKit ui = LiveUiKit.install(base.liveui, sources, LiveUiCompiler.defaultPins());
            check(base.linkDigest.equals(installed.linkDigest()), "real link identity");
            check(ui.files.size() > 0, "real sources");
            Path linkTree = installed.dir.toPath(), sourceTree = ui.dir.toPath();
            Files.move(linkTree, linkTree.resolveSibling("." + base.baseBuildId + ".previous"), StandardCopyOption.ATOMIC_MOVE);
            Files.move(sourceTree, sourceTree.resolveSibling("." + base.baseBuildId + ".previous"), StandardCopyOption.ATOMIC_MOVE);
            check(base.linkDigest.equals(EvolveKit.open(installed.dir).linkDigest()), "parked link kit recovered");
            LiveUiKit recovered = LiveUiKit.open(ui.dir, LiveUiCompiler.defaultPins());
            check(recovered.baselineFiles().size() == ui.files.size(), "all restored source bytes match");
            check(base.sourceManifestSha.equals(HotPatchSigner.sha256Hex(Files.readAllBytes(
                    sourceTree.resolve(LiveUiKit.MANIFEST)))), "restored source manifest digest");
            for (String key : installed.table.ids.keySet()) {
                if (installed.table.id(key) >= MicroLinker.APP_BASE) {
                    String body = installed.moduleSource(key);
                    check(body != null && MicroLinker.parse(body).key.equals(key), "restored module " + key);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("publish-");
        try {
            tree(dir);
            history(dir);
            if (args.length == 1) realKits(new File(args[0]), dir);
            System.out.println("LiveTreePublicationTest: " + checks + " checks passed");
        } finally {
            EvolveKit.deleteTree(dir.toFile());
        }
    }
}
