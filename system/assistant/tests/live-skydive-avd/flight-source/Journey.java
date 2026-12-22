package org.haipro.liveos.journey;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Function;

/** One synthetic, single-time-zone journey. All pages use the same immutable values. */
final class Journey {
    final String from, to, origin, destination, originCode, destinationCode,
            originTerminal, destinationTerminal, flight, depart, arrive, date, duration;
    final boolean overnight;

    Journey(Function<String,String> source) {
        from = read(source, "from", "杭州", "[\\p{IsHan}A-Za-z]{1,6}");
        to = read(source, "to", "成都", "[\\p{IsHan}A-Za-z]{1,6}");
        origin = airport(read(source, "origin", "萧山", "[\\p{IsHan}A-Za-z]{1,12}"));
        destination = airport(read(source, "destination", "天府", "[\\p{IsHan}A-Za-z]{1,12}"));
        originCode = read(source, "originCode", "HGH", "[A-Z]{3}");
        destinationCode = read(source, "destinationCode", "TFU", "[A-Z]{3}");
        originTerminal = read(source, "originTerminal", "T4", "[A-Za-z0-9]{1,4}");
        destinationTerminal = read(source, "destinationTerminal", "T2", "[A-Za-z0-9]{1,4}");
        flight = read(source, "flight", "DEMO826", "[A-Za-z0-9-]{3,10}");
        LocalDate day = LocalDate.parse(read(source, "date", "2027-01-08", "[0-9]{4}-[0-9]{2}-[0-9]{2}"));
        date = day.format(DateTimeFormatter.ofPattern("uuuu年M月d日  E", Locale.SIMPLIFIED_CHINESE));
        depart = read(source, "depart", "10:20", "[0-9]{2}:[0-9]{2}");
        arrive = read(source, "arrive", "13:05", "[0-9]{2}:[0-9]{2}");
        int diff = (LocalTime.parse(arrive).toSecondOfDay() - LocalTime.parse(depart).toSecondOfDay()) / 60;
        if (diff == 0) throw new IllegalArgumentException("Zero duration");
        overnight = diff < 0;
        if (overnight) diff += 24 * 60;
        duration = (diff >= 60 ? diff / 60 + "小时" : "") + (diff % 60 > 0 ? diff % 60 + "分钟" : "");
    }

    private static String read(Function<String,String> source, String key, String fallback, String pattern) {
        String value = source.apply(key);
        if (value == null) return fallback;
        if (value.length() > 24 || !value.matches(pattern)) throw new IllegalArgumentException(key);
        return value;
    }

    private static String airport(String value) {
        return value.endsWith("机场") ? value : value + "机场";
    }
}
