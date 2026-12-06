package org.haipro.suite.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** Small, locale-aware text helpers shared by the suite. Pure Java, so they run in host tests. */
public final class Fmt {
    private Fmt() {}

    /** "刚刚 / 5 分钟前 / 3 小时前 / 2 天前" (or English); 0 or a future time reads as "—" / "just now". */
    public static String ago(long at, long now, boolean zh) {
        if (at <= 0) return "—";
        long s = Math.max(0, (now - at) / 1000);
        if (s < 45) return zh ? "刚刚" : "just now";
        long m = s / 60, h = m / 60, d = h / 24;
        if (m < 60) return zh ? Math.max(1, m) + " 分钟前" : Math.max(1, m) + " min ago";
        if (h < 24) return zh ? h + " 小时前" : h + " h ago";
        if (d < 30) return zh ? d + " 天前" : d + " d ago";
        return zh ? (d / 30) + " 个月前" : (d / 30) + " mo ago";
    }

    /** "3m 5s", "1h 02m", "12s". */
    public static String duration(long ms) {
        long s = Math.max(0, ms / 1000), m = s / 60, h = m / 60;
        if (h > 0) return String.format(Locale.ROOT, "%dh %02dm", h, m % 60);
        if (m > 0) return String.format(Locale.ROOT, "%dm %ds", m, s % 60);
        return s + "s";
    }

    /** At most {@code max} code points, with an ellipsis when cut; null becomes "". */
    public static String clip(String text, int max) {
        if (text == null) return "";
        String flat = text.strip();
        if (flat.codePointCount(0, flat.length()) <= max) return flat;
        return flat.substring(0, flat.offsetByCodePoints(0, Math.max(0, max - 1))) + "…";
    }

    public static String shortSha(String sha) {
        if (sha == null || sha.isEmpty()) return "—";
        return sha.length() > 8 ? sha.substring(0, 8) : sha;
    }

    public static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", n / (1024.0 * 1024));
    }

    /** "a, b ,, C" → [a, b, c]: trimmed, lower-cased, deduplicated, empty entries dropped (card tags). */
    public static List<String> tags(String raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw != null) for (String part : raw.split("[,，、\\s]+")) {
            String tag = part.strip().toLowerCase(Locale.ROOT);
            if (!tag.isEmpty()) out.add(tag);
        }
        return new ArrayList<>(out);
    }

    /** The first visible character of a title, upper-cased, for a monogram tile. */
    public static String monogram(String title) {
        String t = title == null ? "" : title.strip();
        if (t.isEmpty()) return "·";
        return new String(Character.toChars(t.codePointAt(0))).toUpperCase(Locale.ROOT);
    }
}
