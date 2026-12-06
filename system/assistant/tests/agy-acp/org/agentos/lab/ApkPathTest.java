package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;

/** The Assistant APK path is asked once per install, not once per skill read. */
public final class ApkPathTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        Set<String> files = new HashSet<>(Set.of("/data/app/a/base.apk"));
        String[] installed = {"/data/app/a/base.apk"};
        int[] queries = {0};
        ApkPath apk = new ApkPath(() -> { queries[0]++; return installed[0]; }, files::contains);

        for (int i = 0; i < 10; i++) check(apk.get().equals("/data/app/a/base.apk"), "the installed path");
        check(queries[0] == 1, "ten reads, one package manager query: " + queries[0]);

        // install -r: the new APK lands in a new directory and the old one is deleted.
        files.remove("/data/app/a/base.apk"); files.add("/data/app/b/base.apk"); installed[0] = "/data/app/b/base.apk";
        check(apk.get().equals("/data/app/b/base.apk"), "a vanished path is asked again");
        check(apk.get().equals("/data/app/b/base.apk") && queries[0] == 2, "and then reused: " + queries[0]);

        ApkPath failing = new ApkPath(() -> { throw new java.io.IOException("Assistant package unavailable"); }, files::contains);
        try { failing.get(); check(false, "a failed query is not cached as a path"); }
        catch (java.io.IOException expected) { check(true, "failure surfaces"); }

        System.out.println("ApkPathTest: " + checks + " checks passed");
    }
}
