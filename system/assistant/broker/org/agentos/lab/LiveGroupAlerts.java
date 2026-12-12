// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Maps the owner's active group leases onto the existing Fusion snapshot. No notice is posted by the broker:
 * Home still owns its budget, lock-state checks, answers and once-per-id presentation. This class can only
 * defer a normal successful completion. It never hides a question or a failure.
 */
final class LiveGroupAlerts {
    private LiveGroupAlerts() {}

    interface Projection { JSONObject read() throws Exception; }
    interface Reader { JSONArray read() throws Exception; }

    private static volatile Runnable wake;
    private static volatile Reader home;
    private static volatile JSONArray published = new JSONArray();

    static void install(Runnable worker, Reader reader) {
        published = new JSONArray();
        home = reader;
        wake = worker;
    }

    /** A command never calls back into livecap while its caller holds the capability-store lock. */
    public static void changed() {
        Runnable notify = wake;
        if (notify != null) notify.run();
    }

    static JSONObject projection() throws Exception {
        Object family = LiveOsFamilies.installedFamily("livecap/");
        return (JSONObject) family.getClass().getMethod("groupProjection").invoke(family);
    }

    /** Published rows are immutable from this point. They contain at most 64 tasks. */
    static void published(JSONArray tasks) { published = tasks; }

    /** A read from the user's status path. Never called by a task feed writer. */
    public static boolean acknowledged(String groupId, long generation) {
        Reader reader = home;
        if (reader == null) return false;
        try {
            JSONArray expected = published;
            if (members(expected, groupId, generation, System.currentTimeMillis()).size() != 2) return false;
            JSONArray acks = reader.read();
            return matches(published, acks, groupId, generation, System.currentTimeMillis());
        } catch (Exception | LinkageError unavailable) {
            return false;
        }
    }

    private static List<JSONObject> members(JSONArray tasks, String id, long generation, long now) {
        List<JSONObject> rows = new ArrayList<>(2);
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            JSONObject lease = task == null ? null : task.optJSONObject("groupDisposition");
            if (lease != null && id.equals(lease.optString("groupId")) && generation == lease.optLong("generation")
                    && now < lease.optLong("expiresAtMs")) rows.add(lease);
        }
        return rows;
    }

    static boolean matches(JSONArray tasks, JSONArray acks, String id, long generation, long now) {
        List<JSONObject> leases = members(tasks, id, generation, now);
        if (leases.size() != 2 || acks == null || acks.length() > FusionTasks.MAX_TASKS) return false;
        for (JSONObject lease : leases) {
            boolean found = false;
            for (int i = 0; i < acks.length(); i++) {
                JSONObject ack = acks.optJSONObject(i);
                if (ack == null || !id.equals(ack.optString("groupId")) || generation != ack.optLong("generation")
                        || ack.optLong("expiresAtMs") != lease.optLong("expiresAtMs")) continue;
                if (lease.optString("taskId").equals(ack.optString("taskId"))
                        && lease.optString("threadId").equals(ack.optString("threadId"))
                        && lease.optString("turnId").equals(ack.optString("turnId"))) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    static Set<String> memberIds(JSONObject projection) {
        JSONArray groups = projection == null ? null : projection.optJSONArray("groups");
        if (groups == null || groups.length() == 0) return Set.of();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            JSONArray members = group == null ? null : group.optJSONArray("members");
            if (members == null || members.length() != 2) continue;
            for (int j = 0; j < members.length(); j++) {
                JSONObject member = members.optJSONObject(j);
                if (member != null) ids.add(member.optString("brokerTaskId", ""));
            }
        }
        return ids;
    }

    /** Build in a private copy: malformed or unavailable group data leaves the original feed intact. */
    static JSONArray merge(JSONArray original, JSONObject projection, FusionLedger ledger, long now) throws Exception {
        JSONArray groups = projection == null ? null : projection.optJSONArray("groups");
        if (groups == null || groups.length() == 0) return original;
        Map<String, JSONObject> tasks = new HashMap<>();
        List<JSONObject> rows = new ArrayList<>(original.length());
        for (int i = 0; i < original.length(); i++) {
            JSONObject task = new JSONObject(original.getJSONObject(i).toString());
            rows.add(task);
            if ("task".equals(task.optString("source"))) tasks.put(task.getString("id"), task);
        }
        Set<String> assigned = new HashSet<>(), ids = new HashSet<>();
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group == null) continue;
            String groupId = group.optString("groupId", ""), phase = group.optString("phase", "");
            if (!groupId.matches("[A-Za-z0-9._:-]{1,100}") || !ids.add(groupId)) continue;
            boolean finished = "finished".equals(phase) || "partial".equals(phase);
            if (!finished && !"waiting".equals(phase) && !"comparing".equals(phase)) continue;
            long generation = group.optLong("generation"), until = group.optLong("expiresAtMs");
            if (generation <= 0) continue;
            JSONArray members = group.optJSONArray("members");
            if (members == null || members.length() != 2) continue;
            JSONObject first = resolve(tasks, members.optJSONObject(0)), second = resolve(tasks, members.optJSONObject(1));
            if (first == null || second == null || first == second) continue;
            if (first.getString("threadId").equals(second.getString("threadId"))
                    && first.getString("turnId").equals(second.getString("turnId"))) continue;
            boolean defer = Boolean.TRUE.equals(group.opt("deferDone")) && until > now;
            if (defer) {
                if (!assigned.add(first.getString("id")) || !assigned.add(second.getString("id"))) {
                    // Two competing scopes may not silence each other.
                    return original;
                }
                for (JSONObject member : List.of(first, second)) member.put("groupDisposition", new JSONObject()
                        .put("groupId", groupId).put("generation", generation).put("expiresAtMs", until).put("deferDone", true)
                        .put("taskId", member.getString("id")).put("threadId", member.getString("threadId"))
                        .put("turnId", member.getString("turnId")));
            }
            long end = group.optLong("finishedAtMs");
            if (!finished || end <= 0 || end > now || now - end > FusionTaskSources.ENDED_WINDOW_MS) continue;
            // Do not include the generation in the notification key: an edit or a late member updates the same result.
            String id = "live-group:" + groupId;
            FusionTasks.Raw summary = new FusionTasks.Raw(id, "workspace", FusionTasks.DONE);
            summary.title = "partial".equals(phase) ? "任务对比 · 部分结果" : "任务对比已完成";
            summary.agent = "任务对比";
            summary.threadId = first.getString("threadId");
            summary.startedAt = Math.min(end, group.optLong("createdAtMs", end));
            summary.updatedAt = end;
            String text = group.optString("summary", "").trim();
            summary.result = text.isEmpty() ? summary.title : summary.title + " · " + text;
            rows.add(FusionTasks.task(summary, false, false, ledger.hidden(id)));
        }
        return FusionTasks.order(rows);
    }

    private static JSONObject resolve(Map<String, JSONObject> tasks, JSONObject member) {
        if (member == null) return null;
        JSONObject task = tasks.get(member.optString("brokerTaskId", ""));
        if (task == null || task.isNull("threadId") || task.isNull("turnId")) return null;
        if (!task.optString("threadId").equals(member.opt("threadId")) || !task.optString("turnId").equals(member.opt("turnId"))) return null;
        return task;
    }
}
