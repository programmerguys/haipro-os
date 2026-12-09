// SPDX-License-Identifier: Apache-2.0
package com.haipro.live;

/**
 * The Live-OS kernel's version. This tree is pure Java (no Android imports) and is compiled into both the broker
 * jar ({@code system/assistant/build.sh}) and TakuAgent ({@code modules/taku-agent/android/build.gradle}), so the
 * policy kernel (PR A1, {@code com.haipro.live.policy}) and StateCells (PR B1, {@code com.haipro.live.state})
 * run the same code on both sides. It also keeps the build globs non-empty before those packages land.
 */
public final class LiveKernel {
    /** Bumped when a kernel wire format changes in a way the other side must know about. */
    public static final int VERSION = 1;
    public static final String NAME = "haipro.live-kernel/" + VERSION;

    private LiveKernel() {}
}
