package org.haipro.pulse;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What HaiPro Pulse's four tabs read out of the broker's replies, kept free of Android so the suite host tests
 * run it against the real {@code HaiproControl}. Field names here are the broker's: {@code pulse/get},
 * {@code goals/list}, {@code events/list}, {@code remote/nodes} + {@code delegate/nodes}.
 */
public final class Deck {
    private Deck() {}

    // ---------------------------------------------------------------- pulse

    public static final int ENERGY_MAX = 5;
    /** Preset moods and scenes offered as one-tap keys; the owner may type any other word. */
    public static final String[][] MOODS = {{"平静", "Calm"}, {"专注", "Focused"}, {"愉快", "Glad"}, {"疲惫", "Tired"}, {"焦虑", "Anxious"}, {"低落", "Low"}};
    public static final String[][] SCENES = {{"家", "Home"}, {"公司", "Office"}, {"通勤", "Commute"}, {"外出", "Out"}, {"运动", "Workout"}};

    /** Five square cells, filled up to the energy level: {@code ■■■□□}. 0 (unset) is all empty. */
    public static String energyCells(int energy) {
        StringBuilder out = new StringBuilder();
        for (int i = 1; i <= ENERGY_MAX; i++) out.append(i <= energy ? '■' : '□');
        return out.toString();
    }

    /**
     * The {@code pulse/set} arguments for an edit: only fields that differ from {@code current} (null when none
     * is set yet), with {@code expectedUpdatedAt} so a change made elsewhere meanwhile is refused, not lost.
     * Returns null when nothing changed.
     */
    public static JSONObject pulseEdit(JSONObject current, String mood, int energy, String scene, String focus, String note) {
        JSONObject base = current == null ? new JSONObject() : current, out = new JSONObject();
        changed(out, base, "mood", mood);
        changed(out, base, "scene", scene);
        changed(out, base, "focus", focus);
        changed(out, base, "note", note);
        if (energy != base.optInt("energy")) put(out, "energy", energy);
        if (out.length() == 0) return null;
        return put(out, "expectedUpdatedAt", base.optLong("updatedAt"));
    }

    private static void changed(JSONObject out, JSONObject base, String field, String value) {
        String clean = value == null ? "" : value.trim();
        if (!clean.equals(base.optString(field))) put(out, field, clean);
    }

    /** {@code put} without the checked {@code JSONException} Android's org.json declares (a non-null key never throws). */
    static JSONObject put(JSONObject out, String key, Object value) {
        try { return out.put(key, value); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    // ---------------------------------------------------------------- goals

    /** The badge word for a goal state; unknown states show as they are. */
    public static String goalState(String state, boolean zh) {
        switch (state) {
            case "active": return zh ? "进行中" : "ACTIVE";
            case "paused": return zh ? "已暂停" : "PAUSED";
            case "completed": return zh ? "已完成" : "DONE";
            default: return state;
        }
    }

    /** Which quick actions a goal card offers, as broker methods: pause/complete for active, resume/complete for paused, resume for completed. */
    public static List<String> goalActions(String state) {
        switch (state) {
            case "active": return List.of("goals/pause", "goals/complete");
            case "paused": return List.of("goals/resume", "goals/complete");
            case "completed": return List.of("goals/resume");
            default: return List.of();
        }
    }

    /** A text-mode progress rule, ten cells wide: {@code ▰▰▰▰▱▱▱▱▱▱ 40%}. */
    public static String progressRule(int progress) {
        int p = Math.max(0, Math.min(100, progress)), filled = Math.round(p / 10f);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 10; i++) out.append(i < filled ? '▰' : '▱');
        return out.append(' ').append(p).append('%').toString();
    }

    // ---------------------------------------------------------------- hooks

    /** A cron binding (the bus stores {@code source: "cron"} with a {@code cron} block) or an event binding. */
    public static boolean isCron(JSONObject binding) {
        return binding.optJSONObject("cron") != null || "cron".equals(binding.optString("source"));
    }

    /** The name a hook card leads with: its label, else the source and key. */
    public static String hookName(JSONObject binding, boolean zh) {
        String label = binding.optString("label");
        if (!label.isEmpty()) return label;
        if (isCron(binding)) return zh ? "定时钩子" : "Scheduled hook";
        return binding.optString("source") + " · " + key(binding.optString("matchKey"), zh);
    }

    /** The trigger line: {@code cron 0 9 * * * · Asia/Shanghai} or {@code notification · * · 立即}. */
    public static String hookTrigger(JSONObject binding, boolean zh) {
        JSONObject cron = binding.optJSONObject("cron");
        if (cron != null) return "cron " + cron.optString("expr") + " · " + cron.optString("timeZone");
        return binding.optString("source") + " · " + key(binding.optString("matchKey"), zh) + " · " + cadence(binding.optString("cadence"), zh);
    }

    private static String key(String key, boolean zh) { return "*".equals(key) ? (zh ? "任意" : "any") : key; }

    public static String cadence(String cadence, boolean zh) {
        switch (cadence) {
            case "immediate": return zh ? "立即" : "immediate";
            case "batch": return zh ? "攒批" : "batch";
            case "silent_buffer": return zh ? "静默缓存" : "silent buffer";
            default: return cadence;
        }
    }

    /** When the hook last fired: the bus's {@code lastTriggeredAt}, falling back to {@code cron.lastFiredAt}; 0 when never. */
    public static long lastTriggered(JSONObject binding) {
        JSONObject cron = binding.optJSONObject("cron");
        return Math.max(binding.optLong("lastTriggeredAt"), cron == null ? 0 : cron.optLong("lastFiredAt"));
    }

    /**
     * {@code events/set} arguments for a new hook made from the app, aimed at the owner's main conversation.
     * Cron hooks carry {@code cron: {expr, timeZone}}; event hooks a source and match key ({@code *} = any).
     */
    public static JSONObject newHook(String threadId, boolean cron, String label, String expr, String timeZone,
                                     String source, String matchKey, String cadence, String instructions) {
        JSONObject out = put(new JSONObject(), "threadId", threadId);
        if (cron) put(out, "cron", put(put(new JSONObject(), "expr", expr.trim()), "timeZone", timeZone));
        else {
            put(out, "source", source.trim());
            put(out, "matchKey", matchKey.trim().isEmpty() ? "*" : matchKey.trim());
            put(out, "cadence", cadence);
        }
        if (!label.trim().isEmpty()) put(out, "label", label.trim());
        if (!instructions.trim().isEmpty()) put(out, "instructions", instructions.trim());
        return out;
    }

    /** The conversation new hooks wake: TAKU's main chat as {@code ambient/config} reports it, else the ambient target; "" when unknown. */
    public static String hookThread(JSONObject ambientConfig) {
        if (ambientConfig == null) return "";
        String main = ambientConfig.isNull("mainThread") ? "" : ambientConfig.optString("mainThread");
        if (!main.isEmpty()) return main;
        JSONObject config = ambientConfig.optJSONObject("config");
        String target = config != null ? config.optString("targetThreadId") : ambientConfig.optString("targetThreadId");
        return target == null ? "" : target;
    }

    // ---------------------------------------------------------------- nodes

    /**
     * One node row for the Nodes tab: the {@code remote/nodes} entry (all configured nodes, their task allow-list
     * and last background poll) joined with its {@code delegate/nodes} entry when it takes delegated work
     * (running count, last delegate heartbeat, default flag). The poll block is renamed {@code lastPoll} so
     * {@link Signals#node} reads it.
     */
    public static List<JSONObject> nodes(JSONObject remote, JSONObject delegate) {
        List<JSONObject> rows = new ArrayList<>();
        JSONArray all = remote == null ? null : remote.optJSONArray("nodes");
        JSONArray delegates = delegate == null ? null : delegate.optJSONArray("nodes");
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject n = all.optJSONObject(i);
            if (n == null) continue;
            JSONObject row = new JSONObject();
            put(row, "id", n.optString("id"));
            put(row, "label", n.optString("label", n.optString("id")));
            put(row, "transport", n.optString("transport", "direct"));
            put(row, "tasks", n.optJSONArray("tasks") == null ? new JSONArray() : n.optJSONArray("tasks"));
            put(row, "pollSeconds", n.optInt("pollSeconds", 0));
            put(row, "secretReady", n.optBoolean("secretReady", true));
            if (n.optJSONObject("poll") != null) put(row, "lastPoll", n.optJSONObject("poll"));
            if (!n.optString("secretError").isEmpty()) put(row, "secretError", n.optString("secretError"));
            for (int j = 0; delegates != null && j < delegates.length(); j++) {
                JSONObject d = delegates.optJSONObject(j);
                if (d == null || !d.optString("id").equals(row.optString("id"))) continue;
                put(row, "running", d.optInt("running"));
                put(row, "lastHeardAt", d.optLong("lastHeardAt"));
                put(row, "default", d.optBoolean("default"));
                if (!row.has("lastPoll") && d.optJSONObject("lastPoll") != null) put(row, "lastPoll", d.optJSONObject("lastPoll"));
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * Capability capsules from a node's task allow-list, by family: {@code delegate.*} runs on the Mac's T3 Server
     * or CLI ({@code T3}), {@code screen.*} → {@code screen}, {@code sessions.*} → {@code sessions}, any other
     * task by its first segment ({@code ota.report} → {@code ota}). In allow-list order, each once.
     */
    public static List<String> capabilities(JSONObject node) {
        Set<String> out = new LinkedHashSet<>();
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            String task = tasks.optString(i);
            if (task.isEmpty()) continue;
            int dot = task.indexOf('.');
            String family = dot < 0 ? task : task.substring(0, dot);
            out.add("delegate".equals(family) ? "T3" : family);
        }
        return new ArrayList<>(out);
    }

    /** The last poll's round trip ({@code 123 ms}, {@code 1.4 s}), or "" when the broker has not timed one. */
    public static String latency(JSONObject node) {
        JSONObject poll = node.optJSONObject("lastPoll");
        if (poll == null || !poll.has("latencyMs")) return "";
        long ms = poll.optLong("latencyMs");
        return ms < 1000 ? ms + " ms" : String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0);
    }

    // ---------------------------------------------------------------- errors

    /** A sentence for the codes these four tabs can meet; the code itself is always shown next to it. */
    public static String explain(String code, boolean zh) {
        switch (code) {
            case "PERMISSION_DENIED": return zh ? "未授权：在 Taku Agent › 应用权限里为指挥台打开「Root 与底层插件执行」" : "Not granted: allow Root & native plugin execution for Pulse in Taku Agent › App permissions";
            case "PULSE_UNAVAILABLE": return zh ? "任务服务里的脉搏存储没有启用" : "The pulse store is not running in the task service";
            case "GOALS_UNAVAILABLE": return zh ? "任务服务里的目标存储没有启用" : "The goal store is not running in the task service";
            case "PULSE_STALE": case "GOAL_STALE": case "EVENT_BINDING_STALE_REVISION": return zh ? "刚在别处改过，已刷新，请再试一次" : "Changed elsewhere meanwhile; refreshed, try again";
            case "PULSE_TEXT_TOO_LONG": case "GOAL_TEXT_TOO_LONG": case "EVENT_TEXT_TOO_LONG": return zh ? "文字太长" : "Text is too long";
            case "GOAL_TITLE_INVALID": return zh ? "目标需要一个标题" : "A goal needs a title";
            case "GOAL_PROGRESS_INVALID": return zh ? "进度是 0～100 的整数" : "Progress is a whole number 0–100";
            case "GOAL_ALREADY_COMPLETED": return zh ? "目标已完成，不能暂停" : "The goal is already completed";
            case "GOAL_NOT_FOUND": case "EVENT_BINDING_NOT_FOUND": return zh ? "已经不存在了，已刷新" : "It no longer exists; refreshed";
            case "GOAL_CAPACITY": case "EVENT_BINDING_CAPACITY": return zh ? "数量已达上限" : "At capacity";
            case "EVENT_CRON_INVALID": return zh ? "cron 表达式无效（分 时 日 月 周，例如 0 9 * * *）" : "Invalid cron expression (min hour day month weekday, e.g. 0 9 * * *)";
            case "EVENT_SOURCE_INVALID": return zh ? "事件来源无效（小写字母开头，如 notification）" : "Invalid event source (lowercase, e.g. notification)";
            case "EVENT_SOURCE_RESERVED": return zh ? "这个来源是保留的，不能直接订阅" : "This source is reserved";
            case "EVENT_THREAD_INVALID": return zh ? "还不知道 TAKU 主对话：先在 Taku 里打开一次单聊" : "TAKU's main chat is not known yet: open the single chat in Taku once";
            case "AMBIENT_UNAVAILABLE": return zh ? "感知中心没有启用" : "Ambient perception is not running";
            case "DELEGATE_UNAVAILABLE": return zh ? "委派组件没有启用" : "Delegation is not running";
            case "OTA_UNAVAILABLE": return zh ? "热更新组件没有启用" : "Hot update is not running";
            case "HAIPRO_ACTION_INVALID": return zh ? "任务服务版本太旧，没有这个接口：先更新 HaiPro OS" : "The task service is too old for this call: update HaiPro OS first";
            case "UNKNOWN_METHOD": return zh ? "Taku 助理版本太旧，不认识这个接口：先更新 HaiPro OS" : "The Taku Assistant is too old for this call: update HaiPro OS first";
            case "ASSISTANT_UNAVAILABLE": return zh ? "找不到 Taku 助理服务" : "The Taku Assistant service is not available";
            case "HAIPRO_UNAVAILABLE": return zh ? "HaiPro 组件未在任务服务中启用" : "HaiPro is not enabled in the task service";
            default: return zh ? "请求失败" : "Request failed";
        }
    }
}
