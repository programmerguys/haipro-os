// SPDX-License-Identifier: Apache-2.0
package android.system;

/** Host-test stand-in. */
public final class ErrnoException extends Exception {
    private static final long serialVersionUID = 1L;
    public final int errno;

    public ErrnoException(String functionName, int errno) { super(functionName); this.errno = errno; }
}
