/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.quickstep.util;

/**
 * Shared continuous geometry for task Views and their remote window surfaces. Live-OS (C1): the overlap, minimum
 * page stride, rear-card scale drop and veil come from the {@code launcher.recents.params} table
 * ({@link TakuRecentsLivePolicy}); the built-in values are 0.82, 48 dp, 0.04 and 0.14. Each call reads one table.
 */
public final class TakuRecentsDepth {
    private TakuRecentsDepth() {}

    public static float pageSpacing(float width, float density) {
        TakuRecentsLivePolicy.Values v = TakuRecentsLivePolicy.values();
        return -Math.round(Math.min(width * v.deckOverlap, Math.max(0, width - v.minPageStrideDp * density)));
    }

    public static float distance(float offset, float width, float density) {
        return Math.abs(offset) / Math.max(1f, width + pageSpacing(width, density));
    }

    public static float rearDistance(float offset, float width, float density) {
        return offset < 0 ? distance(offset, width, density) : 0f;
    }

    public static float spread(float offset, float width, float density, float fullscreenProgress) {
        if (offset <= 0 || width <= 0) return 0f;
        TakuRecentsLivePolicy.Values v = TakuRecentsLivePolicy.values();
        float stride = Math.max(1f, width + pageSpacing(width, density));
        float d = offset / stride;
        // Right-hand cards fan outward continuously while retaining their fixed layer.
        // At one logical page, leave most of the middle card exposed. The zero derivative
        // at the center avoids a kink as a card crosses from the compressed left stack.
        float expansion = 2f * d * d / (d + 1f);
        return Math.max(0f, width * v.deckOverlap - stride) * expansion * (1f - fullscreenProgress);
    }

    public static float amount(float distance) {
        // Smooth at the focused card and bounded in the far stack; no integer page steps.
        float squared = distance * distance;
        return 3f * squared / (2f + squared);
    }

    public static float scale(float distance, float fullscreenProgress) {
        return 1f - TakuRecentsLivePolicy.values().rearScaleDrop * amount(distance) * (1f - fullscreenProgress);
    }

    public static float tint(float distance, float fullscreenProgress) {
        return TakuRecentsLivePolicy.values().rearTint * amount(distance) * (1f - fullscreenProgress);
    }
}
