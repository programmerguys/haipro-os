package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Wires the HaiPro work-item board, heartbeat and remote-node bridge into the broker. One entry point,
 * the `haipro` native op, serves every caller; NativeBridge admits only root, system and shell (the Agent
 * and ADB), and the open-access provider maps `workitems/*`, `heartbeat/*` and `remote/*` to it behind the
 * `taku.root` scope, so an ordinary third-party app reaches none of it unless the user granted root access
 * in the App Permission Center.
 *
 * <p>State lives under {@code <runtime>/haipro/} as owner-only files: {@code workitems.json} (board and
 * heartbeat), {@code remote.json} (dispatches and replay guard) and the root-written node config
 * {@code remote-nodes.json}. A heartbeat timer checks the cron schedule every 15 seconds.
 */
final class HaiproControl {
    static final Set<String> ACTIONS = Set.of("workitems/list", "workitems/get", "workitems/add", "workitems/update", "workitems/done",
            "heartbeat/status", "heartbeat/evaluate", "heartbeat/configure",
            "remote/nodes", "remote/tasks", "remote/dispatch", "remote/ingest");

    private static volatile HaiproControl shared;
    final WorkItemStore items;
    final HeartbeatEvaluator heartbeat;
    final RemoteNodeBridge remote;
    private final RemoteNodeBridge.Publisher publisher;

    HaiproControl(WorkItemStore items, HeartbeatEvaluator heartbeat, RemoteNodeBridge remote, RemoteNodeBridge.Publisher publisher) {
        this.items = items;
        this.heartbeat = heartbeat;
        this.remote = remote;
        this.publisher = publisher;
    }

    /** Called once by TaskBroker after the event bus. A failure leaves these calls unavailable, not the broker. */
    static synchronized void install(File directory) {
        if (shared != null) return;
        try {
            WorkItemStore items = new WorkItemStore(new HaiproStateFile(directory, "workitems", WorkItemStore.VERSION), System::currentTimeMillis);
            RemoteNodeBridge remote = new RemoteNodeBridge(RemoteNodeBridge.file(new File(directory, "remote-nodes.json")), System::getenv,
                    new HaiproStateFile(directory, "remote", RemoteNodeBridge.VERSION), RemoteNodeBridge.HTTP, System::currentTimeMillis, items);
            RemoteNodeBridge.Publisher bus = (source, fields) -> ProactiveEventSources.publish(ProactiveEvents.shared().bus,
                    ProactiveEventSources.BROKER, source, fields, System.currentTimeMillis());
            shared = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.systemDefault()), remote, bus);
        } catch (Exception unavailable) {
            System.err.println("HaiPro work items unavailable: " + unavailable.getMessage());
            return;
        }
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "haipro-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(HaiproControl::tickShared, 15, 15, TimeUnit.SECONDS);
    }

    static HaiproControl shared() throws IOException {
        HaiproControl value = shared;
        if (value == null) throw new IOException("HAIPRO_UNAVAILABLE");
        return value;
    }

    static void tickShared() {
        HaiproControl value = shared;
        if (value == null) return;
        try { value.tick(); }
        catch (Exception failure) { System.err.println("HaiPro heartbeat tick: " + failure.getMessage()); }
    }

    /** A due cron round: evaluate, then publish its trigger. Returns the round, or null when none was due. */
    JSONObject tick() throws Exception {
        JSONObject round = heartbeat.tick();
        if (round != null) publish(round);
        return round;
    }

    /** Publish an `advance` or `blocked` round on the `heartbeat` source; a bus failure is reported, not thrown. */
    private JSONObject publish(JSONObject round) throws Exception {
        if (!round.has("payload")) return round;
        try { round.put("event", publisher.publish(ProactiveEventSources.HEARTBEAT, round.getJSONObject("payload"))); }
        catch (Exception unavailable) { round.put("event", new JSONObject().put("error", String.valueOf(unavailable.getMessage()))); }
        return round;
    }

    JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action");
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        JSONObject spec = new JSONObject(input.toString());
        spec.remove("op");
        spec.remove("action");
        switch (action) {
            case "workitems/list":
                WorkItemStore.only(spec, Set.of("status"));
                return new JSONObject().put("items", items.list(spec.optString("status"))).put("counts", items.counts());
            case "workitems/get":
                WorkItemStore.only(spec, Set.of("id"));
                return new JSONObject().put("item", items.get(spec.optString("id")));
            case "workitems/add": return new JSONObject().put("item", items.add(spec));
            case "workitems/update": return new JSONObject().put("item", items.update(spec));
            case "workitems/done": return new JSONObject().put("item", items.done(spec));
            case "heartbeat/status":
                WorkItemStore.only(spec, Set.of());
                return heartbeat.status();
            case "heartbeat/configure": return heartbeat.configure(spec);
            case "heartbeat/evaluate": {
                WorkItemStore.only(spec, Set.of("dryRun"));
                boolean dryRun = spec.optBoolean("dryRun");
                JSONObject round = heartbeat.evaluate("manual", dryRun);
                return dryRun ? round : publish(round);
            }
            case "remote/nodes": return remote.nodes(spec);
            case "remote/tasks": return remote.tasks(spec);
            case "remote/dispatch": return remote.dispatch(spec);
            default: return remote.ingest(spec, publisher);
        }
    }
}
