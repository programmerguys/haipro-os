package org.agentos.lab;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import static org.agentos.lab.DedicatedScreensTest.*;

/**
 * Background screens for direct agy conversations next to Codex ones. An agy session has no Codex
 * spawn tree: request_apps, screen_status, release_apps, the UI list, turn end and session removal
 * must never ask Codex about it. On the phone, asking starts the Codex app-server, which on an
 * agy-only phone fails with "Cannot establish runtime process owner" (TurnProcesses) and used to
 * fail every agy request_apps.
 */
public final class DedicatedScreensRuntimeTest {
    static final String OWNER_FAILURE = "Cannot establish runtime process owner";

    static final class Parts {
        final Host host = new Host();
        final Tasks tasks = new Tasks();
        final Clock clock = new Clock();
        final Codex codex = new Codex();
        final Set<String> agy = ConcurrentHashMap.newKeySet();
        final List<String> agyAsked = new CopyOnWriteArrayList<>();
        volatile boolean ownersUnreadable;
        final DedicatedScreens screens;

        Parts() {
            screens = new DedicatedScreens(host, tasks, clock,
                    session -> {
                        if (ownersUnreadable) throw new IOException("AGY_SESSIONS_UNREADABLE");
                        return !agy.contains(session);
                    },
                    (method, params) -> {
                        String thread = params.optString("threadId", params.optString("ancestorThreadId"));
                        // what NativeBridge.askCodex does on a phone whose Codex cannot start
                        if (agy.contains(thread)) { agyAsked.add(method + " " + thread); throw new IOException(OWNER_FAILURE); }
                        return codex.call(method, params);
                    },
                    () -> "en", System.err::println);
        }

        JSONObject request(int session, String title, String... packages) throws Exception {
            return screens.request(session(session), apps(packages), title);
        }

        void neverAskedAboutAgy(String step) {
            check(agyAsked.isEmpty(), step + ": Codex is never asked about an agy session: " + agyAsked);
        }
    }

    /** Request, status, list, release, request again, turn end, then the session goes. */
    static void agyLifecycle() throws Exception {
        Parts p = new Parts();
        String agy = session(1);
        p.agy.add(agy);
        JSONObject granted = p.request(1, "WeChat in the background", "com.tencent.mm");
        check(held(granted).equals(List.of("com.tencent.mm")), "agy request_apps is granted: " + granted);
        p.neverAskedAboutAgy("request_apps");

        JSONObject status = p.screens.status(agy);
        check(status.getJSONArray("apps").length() == 1, "agy screen_status sees its App: " + status);
        JSONObject row = rows(p).get(agy);
        check(row != null && row.getString("mainThreadId").equals(agy), "agy session is its own main session: " + row);
        p.neverAskedAboutAgy("screen_status and list");

        JSONObject released = p.screens.release(agy, List.of("com.tencent.mm"));
        check(held(released).isEmpty(), "agy release_apps frees the App: " + released);
        JSONObject again = p.request(1, "Calculator", "com.android.calculator2");
        check(held(again).equals(List.of("com.android.calculator2"))
                && again.getString("screenKey").equals(granted.getString("screenKey")),
                "agy session asks again and keeps its screen: " + again);

        Thread ended = p.screens.turnEnded(agy);
        check(ended != null, "agy turn end releases the screen");
        ended.join(5_000);
        check(p.screens.status(session(0)).getInt("idleScreens") == 1
                && p.screens.status(session(0)).getJSONArray("apps").isEmpty(),
                "after the agy turn its screen is idle and no App is held");

        p.request(1, "WeChat again", "com.tencent.mm");
        p.screens.sessionGone(agy).join(5_000);
        check(p.screens.status(session(0)).getJSONArray("apps").isEmpty(), "a removed agy session holds nothing");
        p.neverAskedAboutAgy("release, turn end and removal");
        check(p.codex.calls.isEmpty(), "Codex was never asked anything: " + p.codex.calls);
    }

    /** The same ledger still reads a Codex sub-agent's ancestry, so it shares its parent's family. */
    static void codexSessionsStillReadAncestry() throws Exception {
        Parts p = new Parts();
        p.agy.add(session(1));
        p.codex.parents.put(session(3), session(2));
        p.request(1, "agy", "com.tencent.mm");
        p.request(3, "codex sub-agent", "com.android.calculator2");
        check(p.codex.calls.contains("thread/read " + session(3)) && p.codex.calls.contains("thread/read " + session(2)),
                "a Codex session's ancestry is read from Codex: " + p.codex.calls);
        Map<String, JSONObject> rows = rows(p);
        check(rows.get(session(3)).getString("mainThreadId").equals(session(2))
                && rows.get(session(1)).getString("mainThreadId").equals(session(1)),
                "main sessions: the Codex parent, and the agy session itself: " + rows);
        p.neverAskedAboutAgy("mixed runtimes");
    }

    /** Unreadable ownership fails the call with a code instead of guessing and asking Codex. */
    static void unreadableOwnership() throws Exception {
        Parts p = new Parts();
        p.agy.add(session(1));
        p.ownersUnreadable = true;
        rejects("AGY_SESSIONS_UNREADABLE", () -> p.request(1, "t", "com.tencent.mm"));
        check(p.codex.calls.isEmpty() && p.agyAsked.isEmpty(), "nothing is asked of Codex");
        p.ownersUnreadable = false;
        check(held(p.request(1, "t", "com.tencent.mm")).size() == 1, "readable again: granted");
    }

    /**
     * A Codex restart while an agy session's screen is starting keeps that screen (codexGone keeps
     * agy sessions); a Codex session's starting screen is still stopped.
     */
    static void codexRestartKeepsStartingAgyScreen() throws Exception {
        Parts p = new Parts();
        String agy = session(1);
        p.agy.add(agy);
        CountDownLatch up = new CountDownLatch(1);
        p.host.startGate = up;
        CompletableFuture<JSONObject> starting = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try { starting.complete(p.request(1, "t", "com.tencent.mm")); } catch (Throwable e) { starting.completeExceptionally(e); }
        });
        worker.setDaemon(true);
        worker.start();
        long end = System.nanoTime() + 5_000_000_000L;
        while (!inHostStart(worker)) {
            check(System.nanoTime() < end && !starting.isDone(), "the agy screen is starting");
            Thread.sleep(5);
        }
        p.screens.codexGone(p.agy::contains).join(5_000);
        p.host.startGate = null;
        up.countDown();
        JSONObject granted = starting.get(5, TimeUnit.SECONDS);
        check(held(granted).equals(List.of("com.tencent.mm")), "the agy screen started across a Codex restart: " + granted);
        check(p.host.slots.containsKey(granted.getString("screenKey")), "and its screen process is still running");
        check(p.screens.status(agy).getJSONArray("apps").length() == 1, "the agy session still holds its App");
    }

    static boolean inHostStart(Thread worker) {
        for (StackTraceElement frame : worker.getStackTrace())
            if (frame.getClassName().endsWith("DedicatedScreensTest$Host") && frame.getMethodName().equals("start")) return true;
        return false;
    }

    static Map<String, JSONObject> rows(Parts p) throws Exception {
        Map<String, JSONObject> rows = new HashMap<>();
        for (Object o : p.screens.list()) rows.put(((JSONObject) o).getString("threadId"), (JSONObject) o);
        return rows;
    }

    public static void main(String[] args) throws Exception {
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(60_000); } catch (InterruptedException done) { return; }
            System.err.println("DedicatedScreensRuntimeTest: timed out");
            Runtime.getRuntime().halt(1);
        });
        watchdog.setDaemon(true);
        watchdog.start();
        agyLifecycle();
        codexSessionsStillReadAncestry();
        unreadableOwnership();
        codexRestartKeepsStartingAgyScreen();
        System.out.println("DedicatedScreensRuntimeTest: " + checks + " checks passed");
    }
}
