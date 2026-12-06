package org.agentos.lab;

import java.util.function.Predicate;

/**
 * Where an installed APK lives, asked of the package manager once and reused while that file is
 * still there. Every agy turn reads builtin skills and the reply contract out of the Assistant APK;
 * asking {@code pm path} for each read cost ~100 ms a subprocess, ten times per turn. An update or
 * reinstall moves the APK to a new directory and deletes the old one, so a path whose file is gone
 * is asked again.
 */
final class ApkPath {
    interface Query { String path() throws Exception; }

    private final Query query;
    private final Predicate<String> present;
    private volatile String path;

    ApkPath(Query query, Predicate<String> present) { this.query = query; this.present = present; }

    String get() throws Exception {
        String known = path;
        if (known != null && present.test(known)) return known;
        known = query.path();
        path = known;
        return known;
    }
}
