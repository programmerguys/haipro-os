package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A stand-in broker JVM for the detached-turn tests: the production {@link AgyAcpRuntime} on
 * {@link TurnChildren}, with a host that appends every published event to a file (the "saved
 * projection", read back like AgentViews on the next start). The test kills it with SIGKILL mid-turn and
 * starts another one, exactly as {@code kill -9} / {@code stop taku_broker} would on the phone.
 *
 * <pre>
 * start  &lt;work&gt; &lt;mode&gt; &lt;thread&gt;=&lt;script&gt;…   start one turn per thread (mode: full|ask)
 * resume &lt;work&gt; &lt;answer&gt;                     re-attach, resume, finish (answer: accept|hold)
 * </pre>
 * Outcomes land in {@code <work>/out/<turnId>.json}; adopted turn ids in {@code <work>/adopted.txt}.
 */
final class TurnDetachBroker {
    static final String SCRIPT = System.getProperty("fake.child");

    public static void main(String[] args) throws Exception {
        File work = new File(args[0].equals("start") || args[0].equals("resume") ? args[1] : ".");
        File events = new File(work, "events.ndjson"), out = new File(work, "out");
        out.mkdirs();
        String answer = args[0].equals("resume") ? args[2] : "hold";
        Host host = new Host(events, answer);
        TurnChildren children = children(work);
        AgyAcpRuntime runtime = new AgyAcpRuntime(launcher(children, work), AgyAcpPolicy.SYSTEM_BINARY, new Bindings(), host, Map.of());
        runtime.cancelGraceMillis = 3_000;
        List<CompletableFuture<Void>> running = new ArrayList<>();
        if (args[0].equals("start")) {
            String mode = args[2];
            for (int i = 3; i < args.length; i++) {
                String thread = args[i].substring(0, args[i].indexOf('=')), script = args[i].substring(args[i].indexOf('=') + 1);
                String turnId = "turn-" + thread.substring(0, 8);
                AgyAcpRuntime.TurnRequest request = new AgyAcpRuntime.TurnRequest(thread, turnId,
                        new JSONArray().put(new JSONObject().put("type", "text").put("text", script)), new JSONArray(), "", "", mode);
                request.taskId = "task-" + thread.substring(0, 8);
                running.add(CompletableFuture.runAsync(() -> {
                    try { save(out, turnId, runtime.prompt(request)); runtime.settled(turnId); }
                    catch (Exception e) { throw new RuntimeException(e); }
                }));
            }
        } else {
            StringBuilder adopted = new StringBuilder();
            boolean attached = false;
            for (TurnChild child : children.adoptable()) {
                List<AgyAcpRuntime.Adopted> turns = attached ? List.of() : runtime.reattach(child, record -> true);
                if (turns.isEmpty()) { children.reap(child, "nothing to resume"); continue; }
                attached = true;
                for (AgyAcpRuntime.Adopted turn : turns) {
                    adopted.append(turn.turnId).append('\n');
                    running.add(turn.outcome.thenAccept(o -> { try { save(out, turn.turnId, o); runtime.settled(turn.turnId); } catch (Exception e) { throw new RuntimeException(e); } }));
                }
            }
            Files.write(new File(work, "adopted.txt").toPath(), adopted.toString().getBytes(StandardCharsets.UTF_8));
            runtime.resumeAdopted();
        }
        for (CompletableFuture<Void> turn : running) turn.get();
        // Let a retiring (re-attached or rotated) child finish its graceful end before this JVM goes.
        long until = System.nanoTime() + 5_000_000_000L;
        while (runtime.agentRunning() && System.nanoTime() < until && !args[0].equals("start")) Thread.sleep(20);
        if (args[0].equals("start") && Boolean.getBoolean("close.after")) runtime.close();
        Thread.sleep(300);
        System.exit(0);
    }

    static TurnChildren children(File work) {
        return new TurnChildren(new File(work, "turns"), new HostPlatform(), null);
    }

    /** The compliance-locked argv ([agy, acp]) is honoured by the runtime; the fake child stands in for it here. */
    static AgyAcpRuntime.Launcher launcher(TurnChildren children, File work) {
        return (command, env, cwd) -> children.start(List.of("/usr/bin/python3", SCRIPT),
                Map.of("FAKE_LOG", new File(work, "fake.log").getAbsolutePath(), "PATH", "/usr/bin:/bin", "PYTHONUNBUFFERED", "1"), work);
    }

    static void save(File out, String turnId, AgyAcpRuntime.Outcome o) throws Exception {
        Files.write(new File(out, turnId + ".json").toPath(), new JSONObject().put("status", o.status).put("error", o.error)
                .put("reply", o.reply).put("stopReason", o.stopReason).toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Appends events to the projection file; reads it back as the saved projection. */
    static final class Host implements AgyAcpRuntime.Host {
        final File events;
        final String answer;
        Host(File events, String answer) { this.events = events; this.answer = answer; }

        @Override public synchronized void event(JSONObject event) throws Exception {
            try (FileOutputStream o = new FileOutputStream(events, true)) { o.write((event.toString() + "\n").getBytes(StandardCharsets.UTF_8)); }
        }

        @Override public CompletableFuture<String> permission(String thread, String turn, JSONObject request) {
            CompletableFuture<String> f = new CompletableFuture<>();
            if ("accept".equals(answer)) f.complete("accept");
            return f; // "hold": the user never answers before this broker dies
        }

        @Override public synchronized String projected(String thread, String turn, String item) {
            try {
                JSONObject view = reduce(events, thread);
                JSONArray turns = view.optJSONArray("turns");
                if (turns != null) for (int i = 0; i < turns.length(); i++) {
                    JSONObject t = turns.getJSONObject(i);
                    if (!turn.equals(t.optString("id"))) continue;
                    JSONArray items = t.getJSONArray("items");
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject it = items.getJSONObject(j);
                        if (!item.equals(it.optString("id"))) continue;
                        if ("reasoning".equals(it.optString("type"))) return it.getJSONArray("summary").optString(0, "");
                        return it.optString("text");
                    }
                }
                return "";
            } catch (Exception unreadable) {
                return null;
            }
        }
    }

    /** The projection of [thread] from an events file, through the production reducer (torn tail ignored). */
    static JSONObject reduce(File events, String thread) throws Exception {
        JSONObject view = new JSONObject().put("id", thread).put("turns", new JSONArray());
        if (!events.isFile()) return view;
        String text = new String(Files.readAllBytes(events.toPath()), StandardCharsets.UTF_8);
        int end = text.lastIndexOf('\n');
        for (String line : (end < 0 ? "" : text.substring(0, end)).split("\n")) {
            if (line.isEmpty()) continue;
            JSONObject event;
            try { event = new JSONObject(line); } catch (Exception torn) { continue; }
            if (!thread.equals(event.getJSONObject("params").optString("threadId"))) continue;
            AgentSessionReducer.apply(view, event);
        }
        return view;
    }

    static final class Bindings implements AgyAcpRuntime.Bindings {
        final Map<String, String> sessions = new ConcurrentHashMap<>();
        @Override public String acpSession(String thread) { return sessions.get(thread); }
        @Override public void bindAcpSession(String thread, String session) { sessions.put(thread, session); }
    }
}
