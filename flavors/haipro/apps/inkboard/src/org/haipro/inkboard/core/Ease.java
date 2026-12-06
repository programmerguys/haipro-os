package org.haipro.inkboard.core;

/** The shared easing curves of Renma's InkBoard ({@code inkboard_v2_schema.ease}); input clamped to 0..1. */
public final class Ease {
    private Ease() {}

    public static double apply(String name, double p) {
        p = p <= 0 ? 0 : p >= 1 ? 1 : p;
        switch (name == null ? "" : name) {
            case "linear": return p;
            case "inQuad": return p * p;
            case "outQuad": return 1 - (1 - p) * (1 - p);
            case "inOutQuad": return p < 0.5 ? 2 * p * p : 1 - Math.pow(-2 * p + 2, 2) / 2;
            case "outCubic": return 1 - Math.pow(1 - p, 3);
            case "outBack": {
                double c1 = 1.70158, c3 = c1 + 1;
                return 1 + c3 * Math.pow(p - 1, 3) + c1 * Math.pow(p - 1, 2);
            }
            case "inOutCubic":
            default: return p < 0.5 ? 4 * p * p * p : 1 - Math.pow(-2 * p + 2, 3) / 2;
        }
    }
}
