package org.haipro.liveos.floatqa;

import java.util.ArrayList;
import java.util.List;

/** Minimize motion from the requested center, with a safe-area clamp and an exclusion gap. */
final class ButtonPlacement {
    record Box(int x, int y, int w, int h) {}
    private final int left, top, right, bottom, gap;
    private final List<Box> placed = new ArrayList<>();

    ButtonPlacement(int left, int top, int right, int bottom, int gap) {
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
        this.gap = gap;
    }

    private boolean fits(int x, int y, int w, int h) {
        if (x < left || y < top || x + w > right || y + h > bottom) return false;
        for (Box p : placed) {
            if (x < p.x + p.w + gap && x + w + gap > p.x &&
                    y < p.y + p.h + gap && y + h + gap > p.y) return false;
        }
        return true;
    }

    Box place(int targetX, int targetY, int w, int h) {
        List<Integer> xs = new ArrayList<>(), ys = new ArrayList<>();
        xs.add(Math.max(left, Math.min(right - w, targetX)));
        ys.add(Math.max(top, Math.min(bottom - h, targetY)));
        for (Box p : placed) {
            xs.add(p.x - w - gap);
            xs.add(p.x + p.w + gap);
            ys.add(p.y - h - gap);
            ys.add(p.y + p.h + gap);
        }
        Box best = null;
        long distance = Long.MAX_VALUE;
        for (int x : xs) for (int y : ys) {
            if (!fits(x, y, w, h)) continue;
            long dx = x - targetX, dy = y - targetY, d = dx * dx + dy * dy;
            if (d < distance) {
                best = new Box(x, y, w, h);
                distance = d;
            }
        }
        if (best != null) placed.add(best);
        return best;
    }
}
