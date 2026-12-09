// SPDX-License-Identifier: Apache-2.0
package android.os;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;

/** Host-test stand-in (dup/getFd/close only; never used on the JVM). */
public final class ParcelFileDescriptor implements Closeable {
    private ParcelFileDescriptor() {}
    public static ParcelFileDescriptor dup(FileDescriptor orig) throws IOException { throw new UnsupportedOperationException("host"); }
    public int getFd() { throw new UnsupportedOperationException("host"); }
    @Override public void close() throws IOException { }
}
