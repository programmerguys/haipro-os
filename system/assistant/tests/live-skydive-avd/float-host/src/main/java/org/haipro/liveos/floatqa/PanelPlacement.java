package org.haipro.liveos.floatqa;

import java.util.List;

/**
 * An immutable upper edge and available height in screen pixels. The panel
 * spans the width of the display, so anchors exclude horizontal bands. Its
 * placement depends on the original targets, never on incoming content.
 */
record PanelPlacement(int top, int height) {
    static PanelPlacement choose(int safeTop, int safeBottom, int gap, int limit, int minimum,
                                 List<ButtonPlacement.Box> anchors, int index) {
        ButtonPlacement.Box anchor = anchors.get(index);
        int above = anchor.y() - gap;
        int below = anchor.y() + anchor.h() + gap;
        PanelPlacement best = null;
        int bestDistance = Integer.MAX_VALUE;
        // At most four anchors, possibly sharing or overlapping a band.
        // A free span starts at the safe top or immediately after a band.
        for (int i = -1; i < anchors.size(); i++) {
            int start = safeTop;
            if (i >= 0) {
                var edge = anchors.get(i);
                start = edge.y() + edge.h() + gap;
            }
            int end = safeBottom;
            for (var other : anchors) {
                if (other.y() + other.h() + gap > start) end = Math.min(end, other.y() - gap);
            }
            int height = Math.min(limit, end - start);
            if (height <= 0) continue;
            // Tie-break towards the anchor. A panel above its button ends
            // just short of the hit region, leaving the original tap valid.
            int distance = end <= above ? above - end : start - below;
            if (best == null || height > best.height || (height == best.height && distance < bestDistance)) {
                best = new PanelPlacement(end <= above ? end - height : start, height);
                bestDistance = distance;
            }
        }
        if (best != null && best.height >= minimum) return best;
        // On short, crowded screens the open panel may cover a sibling
        // until closed. Never move or cover the selected button itself.
        int upper = Math.min(limit, above - safeTop);
        int lower = Math.min(limit, safeBottom - below);
        if (upper > lower && upper > 0) return new PanelPlacement(above - upper, upper);
        if (lower > 0) return new PanelPlacement(below, lower);
        throw new IllegalArgumentException("No space for panel");
    }
}
