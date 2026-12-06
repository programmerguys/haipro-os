package org.haipro.pulse;

import android.widget.LinearLayout;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.json.JSONObject;

/**
 * One of HaiPro Pulse's four tabs: the broker reads it needs (fetched together on open, on refresh and every
 * 30 s) and how it draws them. Each source stands alone: one failing read shows its own code where its data
 * would be, never an empty list.
 */
abstract class Tab {
    final MainActivity deck;
    final Ink ink;
    final Ui ui;

    Tab(MainActivity deck) {
        this.deck = deck;
        this.ink = deck.ink;
        this.ui = deck.ui();
    }

    abstract String name();

    /** Method names and their flat arguments, fetched in parallel. */
    abstract String[] methods();

    abstract JSONObject args(String method, long now);

    abstract void render(LinearLayout page, Map<String, Envelope> replies, long now);

    // ---------------------------------------------------------------- helpers shared by the tabs

    static boolean zh() { return Ui.zh(); }

    static String t(String zh, String en) { return Ui.t(zh, en); }

    /** The failure block for a reply that did not come back ok; true when it was shown. */
    boolean failed(LinearLayout page, Envelope reply) {
        if (reply != null && reply.ok) return false;
        ui.add(page, ink.problem(reply == null ? "SOURCE_UNAVAILABLE" : reply.code, v -> deck.reload()), 10);
        return true;
    }

    void section(LinearLayout page, String name, String note) { ui.add(page, ink.section(name, note), 22); }

    /** Local clock time of an epoch-millisecond moment: {@code 09:30}, or {@code 12-08 09:30} when not today. */
    static String clock(long at, long now) {
        if (at <= 0) return "—";
        ZoneId zone = ZoneId.systemDefault();
        boolean today = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().equals(Instant.ofEpochMilli(now).atZone(zone).toLocalDate());
        return DateTimeFormatter.ofPattern(today ? "HH:mm" : "MM-dd HH:mm").format(Instant.ofEpochMilli(at).atZone(zone));
    }

    static JSONObject args(Object... pairs) { return org.haipro.suite.Broker.args(pairs); }
}
