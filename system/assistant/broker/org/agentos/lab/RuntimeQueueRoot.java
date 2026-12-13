// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Build;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/**
 * Stock Android lacks the ROM's shared task directory policy. A dedicated emulator may opt
 * into the system Assistant's own CE storage. The directory must be provisioned before both
 * processes start. Never infer an alternate queue from an error opening production data.
 */
public final class RuntimeQueueRoot {
    private RuntimeQueueRoot() {}
    private static final File NORMAL = new File("/data/local/agentos/runtime");
    private static final File LAB = new File("/data/user/0/org.agentos.assistant/files/live-author-avd");
    public static File select() {
        if ("ranchu".equals(Build.HARDWARE) && !new File("/system_ext/bin/taku-runtime-start").exists()
                && Files.isDirectory(LAB.toPath(), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(new File(LAB, "use-private-queue").toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File root = new File(LAB, "runtime");
            if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || !Files.isDirectory(new File(root, "tasks").toPath(), LinkOption.NOFOLLOW_LINKS))
                throw new IllegalStateException("LIVE_AUTHOR_QUEUE_UNAVAILABLE");
            return root;
        }
        return NORMAL;
    }
    static boolean production(File root) { return NORMAL.equals(root); }
}
