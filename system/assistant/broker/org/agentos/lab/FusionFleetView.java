// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The {@code fleet} section of {@code haipro.fusion-feed/1} (spec/fusion/feed.schema.json, Fusion contract §1.3 and
 * FM-6B): the owner's machines that take delegated work, in node-config order, then this phone, each with its online
 * dot, the agents on it, how many runs are open there and how many of those wait for the owner; plus the latest
 * completed run (within a day). It is a projection only: the roster comes from {@link RemoteNodeBridge#nodes}, the
 * counts from {@link RemoteDelegateManager#fleet}; no example data, ever (an idle machine has zero runs).
 *
 * <p><b>Online</b> is what the phone last heard: a background pull ({@code pollSeconds}) inside three poll periods
 * (at least 3 min) decides it, ok or not; without a recent pull, a Connect session that is up or any contact about a
 * run in the last 5 min says online; otherwise offline. A machine with no pull and no recent run reads offline: the
 * phone has not heard from it.
 *
 * <p>The roster is re-read at most every {@link #ROSTER_TTL_MS} (it reads the node config and the secret sources).
 */
final class FusionFleetView {
    static final String PHONE_ID = "phone", PHONE_LABEL = "Phone", PHONE_AGENT = "Taku";
    static final long ROSTER_TTL_MS = 5_000L, HEARD_WINDOW_MS = 300_000L, MIN_POLL_WINDOW_MS = 180_000L;
    static final int MAX_NODES = 32, MAX_AGENTS = 4, MAX_LABEL = 128, MAX_TITLE = 240;
    private static final Map<String, String> AGENT_NAMES = Map.of("claude", "Claude", "codex", "Codex", "gemini", "Gemini");

    /** Where the view reads from; production wires the broker's own objects. */
    interface Sources {
        /** {@code remote/nodes} (configured nodes with tasks, secret readiness, last pull, Connect status). */
        JSONObject roster() throws Exception;
        /** {@link RemoteDelegateManager#fleet}, or null without delegated work on this phone. */
        JSONObject delegates(long now) throws Exception;
        /** The providers a machine last said are ready ({@code capabilities.list}); empty when unknown. */
        JSONArray readyProviders(String nodeId) throws Exception;
    }

    private final Sources sources;
    private final IntSupplier localTasks;
    private final LongSupplier clock;
    private JSONObject roster;
    private long rosterAt = Long.MIN_VALUE / 2;

    FusionFleetView(Sources sources, IntSupplier localTasks, LongSupplier clock) {
        this.sources = sources;
        this.localTasks = localTasks;
        this.clock = clock;
    }

    /** The section now; never throws for one bad node (it is left out), only when the roster cannot be read at all. */
    synchronized JSONObject snapshot() throws Exception {
        long now = clock.getAsLong();
        if (roster == null || now - rosterAt >= ROSTER_TTL_MS || now < rosterAt) {
            roster = sources.roster();
            rosterAt = now;
        }
        JSONObject delegates = sources.delegates(now);
        JSONObject counts = delegates == null ? new JSONObject() : delegates.optJSONObject("nodes");
        if (counts == null) counts = new JSONObject();
        JSONArray nodes = new JSONArray(), configured = roster.optJSONArray("nodes");
        boolean ready = false;
        for (int i = 0; configured != null && i < configured.length() && nodes.length() < MAX_NODES - 1; i++) {
            JSONObject node = configured.optJSONObject(i);
            if (node == null || !lists(node, RemoteDelegateManager.START)) continue;
            String id = node.optString("id");
            if (id.isEmpty() || id.length() > 128) continue;
            JSONObject seen = counts.optJSONObject(id);
            ready |= node.optBoolean("secretReady");
            nodes.put(new JSONObject().put("id", id).put("label", clip(node.optString("label", id), MAX_LABEL))
                    .put("online", online(node, seen, now)).put("agents", agents(sources.readyProviders(id), seen))
                    .put("running", seen == null ? 0 : Math.max(0, seen.optInt("running")))
                    .put("needs", seen == null ? 0 : Math.max(0, seen.optInt("needs"))));
        }
        nodes.put(new JSONObject().put("id", PHONE_ID).put("label", PHONE_LABEL).put("online", true)
                .put("agents", new JSONArray().put(PHONE_AGENT)).put("running", Math.max(0, localTasks.getAsInt())).put("needs", 0));
        JSONObject latest = delegates == null ? null : delegates.optJSONObject("latest");
        return new JSONObject().put("ready", ready).put("nodes", nodes).put("latest", latest == null ? JSONObject.NULL
                : new JSONObject().put("title", clip(latest.optString("title"), MAX_TITLE)).put("endedAt", Math.max(0, latest.optLong("endedAt"))));
    }

    /** Re-reads the roster on the next snapshot (a node was added or removed). */
    synchronized void forgetRoster() { roster = null; }

    static boolean online(JSONObject node, JSONObject seen, long now) {
        JSONObject poll = node.optJSONObject("poll");
        long window = Math.max(MIN_POLL_WINDOW_MS, 3_000L * Math.max(0, node.optInt("pollSeconds")));
        if (poll != null && poll.optLong("at") > 0 && now - poll.optLong("at") <= window) return poll.optBoolean("ok");
        JSONObject connect = node.optJSONObject("connect");
        JSONObject session = connect == null ? null : connect.optJSONObject("session");
        if (session != null && session.optBoolean("active")) return true;
        return seen != null && seen.optLong("lastHeardAt") > 0 && now - seen.optLong("lastHeardAt") <= HEARD_WINDOW_MS;
    }

    /** Display names of the machine's agents: the ready providers it reported, else the ones seen running there. */
    static JSONArray agents(JSONArray ready, JSONObject seen) {
        List<String> names = new ArrayList<>();
        JSONArray source = ready != null && ready.length() > 0 ? ready : seen == null ? null : seen.optJSONArray("providers");
        for (int i = 0; source != null && i < source.length() && names.size() < MAX_AGENTS; i++) {
            String name = AGENT_NAMES.get(source.optString(i));
            if (name != null && !names.contains(name)) names.add(name);
        }
        return new JSONArray(names);
    }

    private static boolean lists(JSONObject node, String task) {
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) if (task.equals(tasks.optString(i))) return true;
        return false;
    }

    private static String clip(String text, int max) {
        String line = text.replaceAll("[\\u0000-\\u001f\\u007f]+", " ").trim();
        return line.codePointCount(0, line.length()) <= max ? line : line.substring(0, line.offsetByCodePoints(0, max - 1)) + "…";
    }

    /**
     * Open tasks in this phone's queue ({@code TaskBroker.QUEUE}: ready and not done), looked up by name so the
     * Fusion classes stay out of the shared compile lists (contract §3.0 rule 3); 0 when the broker is not around
     * (host tests).
     */
    static int localOpenTasks() {
        try {
            Object[] handle = queueHandle;
            if (handle == null) {
                Class<?> broker = Class.forName("org.agentos.lab.TaskBroker");
                java.lang.reflect.Field field = broker.getDeclaredField("QUEUE");
                field.setAccessible(true);
                Object queue = field.get(null);
                java.lang.reflect.Method pending = queue.getClass().getDeclaredMethod("pending");
                pending.setAccessible(true);
                queueHandle = handle = new Object[] {queue, pending};
            }
            return ((List<?>) ((java.lang.reflect.Method) handle[1]).invoke(handle[0])).size();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return 0;
        }
    }

    /** The queue and its {@code pending} method, found once. */
    private static volatile Object[] queueHandle;
}
