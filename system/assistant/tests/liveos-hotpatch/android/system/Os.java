// SPDX-License-Identifier: Apache-2.0
package android.system;

import java.io.FileDescriptor;

/** Host-test stand-in: compiles AndroidFs; never called on the JVM (HotInboxDelivery.platformFs picks NioFs). */
public final class Os {
    private Os() {}
    private static UnsupportedOperationException host() { return new UnsupportedOperationException("android.system.Os on the host"); }
    public static StructStat lstat(String path) throws ErrnoException { throw host(); }
    public static StructStat fstat(FileDescriptor fd) throws ErrnoException { throw host(); }
    public static FileDescriptor open(String path, int flags, int mode) throws ErrnoException { throw host(); }
    public static void close(FileDescriptor fd) throws ErrnoException { throw host(); }
    public static int write(FileDescriptor fd, byte[] bytes, int offset, int count) throws ErrnoException { throw host(); }
    public static int read(FileDescriptor fd, byte[] bytes, int offset, int count) throws ErrnoException { throw host(); }
    public static void fsync(FileDescriptor fd) throws ErrnoException { throw host(); }
    public static void fchown(FileDescriptor fd, int uid, int gid) throws ErrnoException { throw host(); }
    public static void fchmod(FileDescriptor fd, int mode) throws ErrnoException { throw host(); }
    public static void mkdir(String path, int mode) throws ErrnoException { throw host(); }
    public static void rename(String from, String to) throws ErrnoException { throw host(); }
    public static byte[] getxattr(String path, String name) throws ErrnoException { throw host(); }
    public static void setxattr(String path, String name, byte[] value, int flags) throws ErrnoException { throw host(); }
}
