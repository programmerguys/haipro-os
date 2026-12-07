package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Turns bus wakes into ordinary TaskBroker jobs in the existing single queue: a task directory with
 * `request.json`, `state.json` and, once it may run, the `ready` marker. Every step is idempotent, so a
 * wake left half-created by a crash is completed on restart with the same task ID.
 *
 * <p>A proposal is a job without `ready`: TaskBroker never runs it until the user confirms. The request
 * carries only IDs (binding, events); payloads stay in the owner-only bus store and reach the model
 * through the Harness context.
 */
final class ProactiveEventJobs {
    static final String FOREGROUND = "Taku Events";
    static final String QUEUED = "Event wake queued; awaiting execution.";
    static final String PROPOSED = "An event wants to start a turn in this conversation. Confirm or decline it before anything runs.";
    static final String DECLINED = "Event proposal declined. Nothing was run.";
    static final String SNOOZED = "Event proposal snoozed until %s. It will ask again then; nothing runs before you confirm.";
    final File tasks;
    private final Consumer<String> notify;
    private long last;

    ProactiveEventJobs(File tasks, Consumer<String> notify) {
        this.tasks = tasks;
        this.notify = notify;
    }

    /** Reserve a fresh task directory named like every other TaskBroker task (a millisecond clock value). */
    synchronized String allocate(long now) throws IOException {
        long candidate = Math.max(now, last + 1);
        for (int attempt = 0; attempt < 10_000; attempt++, candidate++) {
            File directory = new File(tasks, Long.toString(candidate));
            if (directory.exists()) continue;
            if (!directory.mkdirs()) continue;
            last = candidate;
            return Long.toString(candidate);
        }
        throw new IOException("Could not create a task in the existing queue");
    }

    /**
     * The permission the job runs with: the confirmed or the binding's mode when that binding may use it
     * ({@link ProactiveEventBus#permissionModes}: `full` only for a first-party delegate callback), else `readOnly`.
     */
    static String permission(JSONObject wake) throws Exception {
        JSONObject binding = wake.getJSONObject("binding");
        String mode = wake.optString("permissionMode", binding.optString("permissionMode", "readOnly"));
        return ProactiveEventBus.permissionModes(binding).contains(mode) ? mode : "readOnly";
    }

    static JSONObject request(JSONObject wake, long now) throws Exception {
        JSONObject binding = wake.getJSONObject("binding");
        String permission = permission(wake);
        return new JSONObject().put("id", wake.getString("taskId")).put("prompt", ProactiveEventContext.wakePrompt(wake, permission))
                .put("foreground", FOREGROUND).put("screenshot", "").put("createdAt", now)
                .put("conversationId", wake.getString("threadId")).put("permissionMode", permission)
                .put("eventWake", new JSONObject().put("taskId", wake.getString("taskId")).put("kind", wake.getString("kind"))
                        .put("bindingId", binding.getString("id")).put("source", binding.getString("source"))
                        .put("matchKey", binding.getString("matchKey")).put("cadence", binding.getString("cadence"))
                        .put("eventIds", wake.getJSONArray("eventIds")));
    }

    /** Create the job for a committed wake. A wake is queued at once; a proposal waits for the user. */
    void materialize(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        if (!request.isFile()) write(request, request(wake, now).toString());
        JSONObject saved = new JSONObject(read(request));
        boolean auto = wake.getString("kind").equals("wake");
        if (!new File(directory, "state.json").isFile()) state(directory, saved, auto ? "queued" : "needs_user", auto ? QUEUED : PROPOSED);
        // TaskBroker announces a queued job itself when it starts; only a proposal needs the user now.
        if (auto) {
            if (!new File(directory, "ready").exists()) write(new File(directory, "ready"), "1");
        } else notify.accept(wake.getString("taskId"));
    }

    /** The user confirmed a proposal: apply the permission they chose and let TaskBroker run it. */
    void confirmed(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        String permission = permission(wake);
        saved.put("permissionMode", permission).put("prompt", ProactiveEventContext.wakePrompt(wake, permission)).put("confirmedAt", now);
        write(request, saved.toString());
        state(directory, saved, "queued", QUEUED);
        write(new File(directory, "ready"), "1");
    }

    void declined(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        state(directory, saved, "cancelled", DECLINED);
        write(new File(directory, "done"), "declined");
    }

    /** The user snoozed a proposal: the job keeps waiting without `ready`, and says until when. */
    void snoozed(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        long until = wake.getLong("snoozeUntil");
        state(directory, saved, "needs_user", String.format(SNOOZED, java.time.Instant.ofEpochMilli(until)), until);
    }

    /** A snoozed proposal's time came: it asks the user again exactly like a new proposal. */
    void resurfaced(JSONObject wake, long now) throws Exception {
        File directory = directory(wake.getString("taskId"));
        File request = new File(directory, "request.json");
        JSONObject saved = request.isFile() ? new JSONObject(read(request)) : request(wake, now);
        if (new File(directory, "ready").exists() || new File(directory, "done").exists()) return;
        state(directory, saved, "needs_user", PROPOSED);
        notify.accept(wake.getString("taskId"));
    }

    /** The job's terminal marker, or null while it has not finished. */
    String outcome(String taskId) throws Exception {
        File done = new File(directory(taskId), "done");
        return done.isFile() ? read(done).trim() : null;
    }

    private File directory(String taskId) throws IOException {
        if (!taskId.matches("[0-9]{1,19}")) throw new IOException("Invalid task ID");
        File directory = new File(tasks, taskId);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not create a task in the existing queue");
        return directory;
    }

    private static void state(File directory, JSONObject request, String state, String message) throws Exception {
        state(directory, request, state, message, 0);
    }

    private static void state(File directory, JSONObject request, String state, String message, long snoozeUntil) throws Exception {
        JSONObject record = new JSONObject().put("id", request.getString("id")).put("state", state)
                .put("prompt", request.getString("prompt")).put("message", message).put("updatedAt", System.currentTimeMillis());
        if (snoozeUntil > 0) record.put("snoozeUntil", snoozeUntil);
        write(new File(directory, "state.json"), record.toString());
    }

    static String read(File file) throws IOException {
        if (file.length() > 2_097_152) throw new IOException("record too large");
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** Same durability and visibility as TaskBroker.write: the Assistant app reads task records. */
    static void write(File file, String text) throws IOException {
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IOException("atomic write failed");
        file.setReadable(true, false);
    }
}
