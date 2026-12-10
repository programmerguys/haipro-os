// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-6B, the broker's {@code fleet} group (loaded by name by {@link FusionActions}): the Mac Agent fleet the
 * home-screen widget draws, the hand-off of work to a Mac, and the answer path for a Mac's question.
 *
 * <ul>
 *   <li>{@code start}: registers the feed's {@code fleet} section ({@link FusionFleetView}) and republishes it when
 *       a delegated run changes ({@link RemoteDelegateManager#addListener}), when a phone task changes
 *       ({@link BroadcastNotifier#addTaskListener}), and when an online dot flips (re-checked every
 *       {@link #REFRESH_SECONDS} s; a feed touch only when the section really changed). It also registers the
 *       {@code delegate.answer} hook FM-1's {@code fusion/task/answer} calls for a delegated task: neither PR
 *       references the other's classes.</li>
 *   <li>{@code fusion/fleet/status}: the section plus every open ask (who, which run, the machine's own words, the
 *       options) and whether a hand-off can go now: what the widget shows, for the Agent (parity).</li>
 *   <li>{@code fusion/fleet/handoff {prompt, attachments?, nodeId?, title?}}: one {@code delegate/start} on the
 *       default (or named) machine, waking the main chat when it ends (FM-2's and FM-4's "交给 Mac").</li>
 * </ul>
 */
final class FusionFleetActions implements FusionActions.Group {
    static final String ANSWER_HOOK = "delegate.answer", ANSWER_UNSUPPORTED = "FUSION_ANSWER_UNSUPPORTED";
    static final long REFRESH_SECONDS = 30;
    static final int MAX_ATTACHMENTS = 8, MAX_ATTACHMENT_TEXT = 4000, MAX_HANDOFF_TITLE = 60;

    /** The broker objects this group uses; production reads {@link HaiproControl}, host tests stand their own in. */
    interface Delegates {
        RemoteDelegateManager manager() throws Exception;
        RemoteNodeBridge remote() throws Exception;
    }

    static final Delegates HAIPRO = new Delegates() {
        public RemoteDelegateManager manager() throws Exception { return HaiproControl.shared().delegates; }
        public RemoteNodeBridge remote() throws Exception { return HaiproControl.shared().remote; }
    };

    private final Delegates delegates;
    private final IntSupplier localTasks;
    private final LongSupplier clock;
    private final long refreshSeconds;
    private volatile FusionFleetView view;
    private volatile ScheduledExecutorService refresher;
    private volatile String published;

    FusionFleetActions(File haiproDirectory) {
        this(HAIPRO, FusionFleetView::localOpenTasks, System::currentTimeMillis, REFRESH_SECONDS);
    }

    FusionFleetActions(Delegates delegates, IntSupplier localTasks, LongSupplier clock, long refreshSeconds) {
        this.delegates = delegates;
        this.localTasks = localTasks;
        this.clock = clock;
        this.refreshSeconds = refreshSeconds;
    }

    @Override
    public void start(FusionFeed feed) throws Exception {
        RemoteDelegateManager manager = delegates.manager();
        RemoteNodeBridge remote = delegates.remote();
        if (remote == null) throw new IllegalStateException("HAIPRO_UNAVAILABLE");
        FusionFleetView fleet = new FusionFleetView(new FusionFleetView.Sources() {
            public JSONObject roster() throws Exception { return remote.nodes(new JSONObject()); }
            public JSONObject delegates(long now) throws Exception { return manager == null ? null : manager.fleet(now); }
            public JSONArray readyProviders(String nodeId) throws Exception { return manager == null ? new JSONArray() : manager.readyProviders(nodeId); }
        }, localTasks, clock);
        view = fleet;
        feed.register("fleet", () -> {
            JSONObject section = fleet.snapshot();
            published = section.toString();
            return section;
        });
        if (manager != null) manager.addListener(changed -> feed.touch("fleet"));
        BroadcastNotifier.SHARED.addTaskListener(task -> feed.touch("fleet"));
        FusionActions.hook(ANSWER_HOOK, spec -> answer(manager, spec));
        if (refreshSeconds > 0) {
            ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "fusion-fleet-refresh");
                thread.setDaemon(true);
                return thread;
            });
            // Online dots follow the background pulls, which no listener reports: a cheap re-check, a touch only on change.
            timer.scheduleWithFixedDelay(() -> refresh(feed), refreshSeconds, refreshSeconds, TimeUnit.SECONDS);
            refresher = timer;
        }
    }

    /** One re-check: touches the feed when the section differs from the one last published. */
    void refresh(FusionFeed feed) {
        FusionFleetView fleet = view;
        if (fleet == null) return;
        try {
            fleet.forgetRoster();
            if (!fleet.snapshot().toString().equals(published)) feed.touch("fleet");
        } catch (Exception failed) {
            System.err.println("HaiPro Fusion fleet refresh: " + failed.getMessage());
        }
    }

    /** Host tests only. */
    void stop() {
        ScheduledExecutorService timer = refresher;
        if (timer != null) timer.shutdownNow();
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        switch (action) {
            case "fusion/fleet/status": return status(spec);
            case "fusion/fleet/handoff": return handoff(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private JSONObject status(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of());
        FusionFleetView fleet = view;
        if (fleet == null) throw new IllegalStateException(FusionActions.GROUP_UNAVAILABLE);
        RemoteDelegateManager manager = delegates.manager();
        JSONObject section = fleet.snapshot();
        JSONArray asks = manager == null ? new JSONArray() : manager.fleet(clock.getAsLong()).getJSONArray("asks");
        String defaultNode = "";
        RemoteNodeBridge remote = delegates.remote();
        if (remote != null) defaultNode = remote.delegateDefaultNode();
        return new JSONObject().put("fleet", section).put("asks", asks)
                .put("handoff", new JSONObject().put("ready", section.optBoolean("ready") && manager != null).put("defaultNode", defaultNode));
    }

    /**
     * {@code fusion/fleet/handoff}: the prompt (with any attachments written under it as a short list: a Mac cannot
     * open the phone's files, so a file goes by its name) as one {@code delegate/start}; the main chat is the
     * conversation it wakes. The title is the prompt's first line unless given.
     */
    private JSONObject handoff(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("prompt", "attachments", "nodeId", "title"));
        RemoteDelegateManager manager = delegates.manager();
        if (manager == null) throw new IllegalStateException("DELEGATE_UNAVAILABLE");
        if (!(spec.opt("prompt") instanceof String prompt) || prompt.trim().isEmpty()) throw new IllegalArgumentException(FusionActions.INVALID);
        StringBuilder text = new StringBuilder(prompt.trim());
        if (spec.has("attachments")) {
            if (!(spec.opt("attachments") instanceof JSONArray list) || list.length() > MAX_ATTACHMENTS) throw new IllegalArgumentException(FusionActions.INVALID);
            if (list.length() > 0) text.append("\n\nAttachments:");
            for (int i = 0; i < list.length(); i++) text.append("\n- ").append(attachment(list.opt(i)));
        }
        if (text.length() > RemoteDelegateManager.MAX_PROMPT) throw new IllegalArgumentException(FusionActions.INVALID);
        String title = spec.has("title") ? spec.opt("title") instanceof String given ? given : null : firstLine(prompt);
        if (title == null) throw new IllegalArgumentException(FusionActions.INVALID);
        // The machine refuses a title that reads as an option of the runner.
        title = title.replaceAll("[\\u0000-\\u001f\\u007f]+", " ").trim().replaceFirst("^-+\\s*", "");
        if (title.isEmpty() || title.length() > RemoteDelegateManager.MAX_TITLE) throw new IllegalArgumentException(FusionActions.INVALID);
        JSONObject start = new JSONObject().put("title", title).put("prompt", text.toString());
        if (spec.has("nodeId")) {
            if (!(spec.opt("nodeId") instanceof String node) || !node.matches("[a-z0-9][a-z0-9_-]{0,31}")) throw new IllegalArgumentException(FusionActions.INVALID);
            start.put("nodeId", node);
        }
        String main = manager.mainThread == null ? null : manager.mainThread.get();
        if (main != null && main.matches("[a-f0-9-]{36}")) start.put("notifyThreadId", main);
        JSONObject card = manager.start(start);
        return new JSONObject().put("handedOff", true).put("task", card);
    }

    private static String attachment(Object raw) {
        if (!(raw instanceof JSONObject item)) throw new IllegalArgumentException(FusionActions.INVALID);
        for (java.util.Iterator<String> keys = item.keys(); keys.hasNext(); )
            if (!Set.of("kind", "title", "url", "text", "name").contains(keys.next())) throw new IllegalArgumentException(FusionActions.INVALID);
        String kind = item.optString("kind");
        String title = oneLine(item.optString("title"), 200);
        switch (kind) {
            case "link": {
                String url = item.optString("url");
                if (!url.matches("https?://\\S{1,2000}")) throw new IllegalArgumentException(FusionActions.INVALID);
                return (title.isEmpty() ? "" : title + " — ") + url;
            }
            case "text": {
                String body = item.optString("text");
                if (body.isEmpty() || body.length() > MAX_ATTACHMENT_TEXT) throw new IllegalArgumentException(FusionActions.INVALID);
                return (title.isEmpty() ? "Text" : title) + ":\n  " + body.replace("\n", "\n  ");
            }
            case "file": {
                String name = oneLine(item.optString("name"), 200);
                if (name.isEmpty()) throw new IllegalArgumentException(FusionActions.INVALID);
                return "File on the phone: " + name + (title.isEmpty() ? "" : " (" + title + ")");
            }
            default: throw new IllegalArgumentException(FusionActions.INVALID);
        }
    }

    private static String oneLine(String text, int max) {
        String line = text.replaceAll("\\s+", " ").trim();
        return line.length() <= max ? line : line.substring(0, max - 1) + "…";
    }

    private static String firstLine(String prompt) {
        String line = prompt.trim().split("\\R", 2)[0].trim();
        return line.length() <= MAX_HANDOFF_TITLE ? line : line.substring(0, MAX_HANDOFF_TITLE - 1) + "…";
    }

    /**
     * The {@code delegate.answer} hook: {@code {taskId: "dg_…", askId, optionId}} → {@link RemoteDelegateManager#answer}.
     * Other keys the caller (FM-1's {@code fusion/task/answer}) carries along are ignored; the three are validated
     * there. {@value #ANSWER_UNSUPPORTED} when there is no delegated work here or the machine's bridge does not take
     * answers.
     */
    static JSONObject answer(RemoteDelegateManager manager, JSONObject spec) throws Exception {
        if (manager == null) throw new IllegalStateException(ANSWER_UNSUPPORTED);
        try {
            return manager.answer(spec.optString("taskId"), spec.optString("askId"), spec.optString("optionId"));
        } catch (IllegalStateException refused) {
            if ("DELEGATE_ANSWER_UNSUPPORTED".equals(refused.getMessage())) throw new IllegalStateException(ANSWER_UNSUPPORTED);
            throw refused;
        }
    }
}
