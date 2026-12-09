/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package android.os;

/** Host-test stand-in with the constants and signatures ShellPolicyDirectory uses; it never watches anything. */
public abstract class FileObserver {
    public static final int CLOSE_WRITE = 0x00000008;
    public static final int MOVED_FROM = 0x00000040;
    public static final int MOVED_TO = 0x00000080;
    public static final int DELETE = 0x00000200;

    public FileObserver(String path, int mask) {}

    public abstract void onEvent(int event, String path);

    public void startWatching() {}

    public void stopWatching() {}
}
