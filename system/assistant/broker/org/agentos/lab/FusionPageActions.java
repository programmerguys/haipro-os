// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Fusion -1 page's group (Fusion contract §3.6, loaded by name by {@link FusionActions}): segments {@code rules}
 * and {@code apps}.
 *
 * <ul>
 *   <li>{@code fusion/rules/get}: "who may interrupt me", today's counts and the notch's two settings as the notch
 *       reports them in the feed ({@link FusionRulesView#read}, schema {@code haipro.fusion-rules/1}).</li>
 *   <li>{@code fusion/rules/set}: one change ({@link FusionRulesView#write}); answers the view after it.</li>
 *   <li>{@code fusion/rules/recent}: today's decisions without their content, so "which rule let this through" can
 *       be answered ({@link FusionRulesView#recent}).</li>
 *   <li>{@code fusion/apps/list}: apps installed on their own. None yet: what Taku makes lives in the Assistant's
 *       Panel directory, which the page and the Agent read through the gateway's {@code panels} action.</li>
 * </ul>
 *
 * <p>The group publishes no feed section and shows nothing by itself: the page pulls. Once a minute, on a thread of
 * its own, it lets the view count the hub's new decisions, so today's numbers are right even when the hub's
 * in-memory record has turned over since the page was last open.
 */
final class FusionPageActions implements FusionActions.Group {
    static final String APPS_SCHEMA = "haipro.fusion-apps/1";
    static final long TALLY_EVERY_SECONDS = 60;

    private final FusionRulesView view;
    private final boolean ticking;
    private ScheduledExecutorService timer;

    FusionPageActions(File haiproDirectory) throws IOException {
        this(new FusionRulesView(new HaiproStateFile(haiproDirectory, "fusion-rules", FusionRulesView.VERSION), FusionPageActions::liveHub,
                System::currentTimeMillis, ZoneId.systemDefault()), true);
    }

    /** Host tests: a view over a stand-in hub and clock, without the timer. */
    FusionPageActions(FusionRulesView view, boolean ticking) {
        this.view = view;
        this.ticking = ticking;
    }

    /** The broker's hub, read at each call: it is attached before the Live-OS families load, and may be absent. */
    private static FusionRulesView.Hub liveHub() {
        try {
            AmbientEventHub hub = HaiproControl.shared().ambient;
            return hub == null ? null : FusionRulesView.over(hub);
        } catch (IOException haiproUnavailable) {
            return null;
        }
    }

    @Override
    public synchronized void start(FusionFeed feed) {
        // The notch's group publishes the `budget` section; the view shows what it reports.
        if (feed != null) view.attach(feed::current);
        if (!ticking || timer != null) return;
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "haipro-fusion-rules");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> {
            try { view.tally(); }
            catch (Exception | LinkageError failed) { System.err.println("HaiPro Fusion rules tally: " + failed.getMessage()); }
        }, TALLY_EVERY_SECONDS, TALLY_EVERY_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        switch (action) {
            case "fusion/rules/get":
                if (spec.length() != 0) throw new IllegalArgumentException(FusionActions.INVALID);
                return view.read();
            case "fusion/rules/set": return view.write(spec);
            case "fusion/rules/recent": return view.recent(spec);
            case "fusion/apps/list":
                if (spec.length() != 0) throw new IllegalArgumentException(FusionActions.INVALID);
                return new JSONObject().put("schema", APPS_SCHEMA).put("apps", new JSONArray()).put("panels", "gateway action `panels` (list / get / open)");
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }
}
