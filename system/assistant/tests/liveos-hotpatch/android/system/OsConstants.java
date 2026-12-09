// SPDX-License-Identifier: Apache-2.0
package android.system;

/** Host-test stand-in (Linux values; never used on the JVM). */
public final class OsConstants {
    private OsConstants() {}
    public static final int O_RDONLY = 0, O_WRONLY = 1, O_CREAT = 0100, O_EXCL = 0200, O_NOFOLLOW = 0400000, O_CLOEXEC = 02000000;
    public static final int EEXIST = 17;
    public static boolean S_ISLNK(int mode) { return (mode & 0170000) == 0120000; }
    public static boolean S_ISREG(int mode) { return (mode & 0170000) == 0100000; }
    public static boolean S_ISDIR(int mode) { return (mode & 0170000) == 0040000; }
}
