// SPDX-License-Identifier: Apache-2.0
package fixture;

/** Ordinary Java input. No dependency on the weaver, a registry, or a dispatch library. */
public class Measure {
    private final double gain;
    private static final int BASE = 4;
    private int count;

    public Measure(double gain) { this.gain = gain; }

    public double scaled(double x) { return this.gain * x; }
    public int scaled(int x) { return BASE + x; }
    public static float combine(float a, int b, double c) { return (float) (a + b + c); }
    public static int constant() { return BASE; }
    private double leaf(double x) { return Math.abs(x); }
    public double pair(double a, double b) { return leaf(a) + leaf(b); }

    public double varargs(double... args) { return args[0]; }
    public int tick() { return ++count; }
    public int write(int n) { return count = n; }
    public int current() { return count; }
    public int block() { count++; return count; }
    public synchronized int locked() { return 3; }
    public int dynamic() { return constant(); }
    public int indirectDynamic() { return dynamic(); }
    private int dirty() { return count++; }
    public int indirectDirty() { return dirty(); }
    public int reserved(int __liveMethod) { return __liveMethod + 1; }
    public double wrongScope(double gain) { return this.gain + gain; }

    @SuppressWarnings("static")
    public int staticShadow(int BASE) { return this.BASE + BASE; }

    public static class Inner {
        public double scaled(double x) { return x + 7; }
    }
}
