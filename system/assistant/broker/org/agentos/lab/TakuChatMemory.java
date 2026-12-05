package org.agentos.lab;

import org.json.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Sends Taku conversation turns to Taku Memory's Broker-only "chat" method, which keeps them only while the user has
 * "Remember Taku conversations" (and capture) on and drops what memory itself handed to Taku. Best effort on its own
 * thread: a failure never touches the conversation.
 *
 * The user's words reach the runtime two ways, and only these are sent:
 * <ul>
 * <li>A new message (typed in the composer, or spoken in Live Talk) becomes a chat task: {@link #taskTurn} reads its
 * prompt before the Broker starts the turn, and it is sent when the runtime names the turn. Chat tasks the app composes
 * itself (dining ride and booking steps) and tasks on threads started with their own developer instructions (background
 * screen suggestions) are not the user's words and are not sent.</li>
 * <li>A message sent while Taku is still replying is steered into that turn by the app; {@link #request} sends it once
 * the runtime accepts the steer. The Broker steers its own notes the same way, so only steers from a bridge client count.</li>
 * </ul>
 * Native turns started directly (organizer threads, structured tasks, screen interactions, other apps through the
 * management interface) are never sent. Taku's reply is the readable text of the turn's final message, sent once the
 * turn completes, and only for a turn whose message was sent.
 */
final class TakuChatMemory {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "taku-chat-memory");
        t.setDaemon(true);
        return t;
    });
    private static final int MAX_TEXT = 8000;
    /** A message whose turn has not started this long after the request is not attached to a later turn. */
    static final long STALE_MS = 60_000;
    /** After memory answers "off" (or cannot be reached), turns are not sent for this long: each send starts a process. */
    static final long OFF_MS = 60_000;
    private static final int MAX_OPEN_TURNS = 64;

    private static final class Pending {
        final String text;
        final long at;

        Pending(String text, long at) {
            this.text = text;
            this.at = at;
        }
    }

    /** Thread -> the user's message of the turn just requested, until the runtime names the turn. */
    private static final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** Thread and turn of turns whose message was sent -> Taku's latest message in that turn; the oldest are dropped. */
    private static final Map<String, String> replies = bounded(MAX_OPEN_TURNS);
    /** Threads started with their own developer instructions: not the Taku chat. */
    private static final Map<String, String> ownThreads = bounded(256);
    private static volatile long offUntil;
    /** The clock; tests move it. */
    static java.util.function.LongSupplier clock = System::currentTimeMillis;

    private TakuChatMemory() {}

    private static Map<String, String> bounded(int limit) {
        return Collections.synchronizedMap(new LinkedHashMap<String, String>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > limit;
            }
        });
    }

    /** Before the Broker starts a chat task's turn: remember the user's message (the task's prompt). */
    static void taskTurn(JSONObject task, JSONObject params) {
        String thread = params.optString("threadId");
        long now = clock.getAsLong();
        pending.values().removeIf(p -> now - p.at > STALE_MS);
        if (thread.isEmpty()) return;
        pending.remove(thread);
        if (!task.has("conversationId") || params.has("outputSchema") || task.has("diningRideKey") || task.has("diningBookingKey")
                || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || now < offUntil) return;
        String text = task.optString("prompt").trim();
        if (!text.isEmpty()) pending.put(thread, new Pending(text, now));
    }

    /** Before a native request is sent: notes threads that are not the chat, and sends a message the user steered into a turn. */
    static void request(String method, JSONObject params, boolean fromClient, CompletableFuture<JSONObject> result) {
        if (params == null) return;
        if ("thread/start".equals(method) && params.has("developerInstructions")) {
            result.thenAccept(started -> {
                JSONObject thread = started.optJSONObject("thread");
                if (thread != null && !thread.optString("id").isEmpty()) ownThreads.put(thread.optString("id"), "");
            });
            return;
        }
        if (!"turn/steer".equals(method) || !fromClient) return;
        String thread = params.optString("threadId"), turn = params.optString("expectedTurnId");
        if (thread.isEmpty() || turn.isEmpty() || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || clock.getAsLong() < offUntil) return;
        String text = typed(params.optJSONArray("input"));
        if (text == null) return;
        // Only once the runtime took it: a refused steer is sent again as a new chat task, which is recorded then.
        result.thenAccept(accepted -> {
            replies.putIfAbsent(thread + "\n" + turn, "");
            send(thread, turn, "user", text);
        });
    }

    /** The user's typed words: the first input item when it is text the composer did not add itself; null otherwise. */
    static String typed(JSONArray input) {
        JSONObject first = input == null ? null : input.optJSONObject(0);
        if (first == null || !"text".equals(first.optString("type"))) return null;
        String text = first.optString("text").trim();
        return text.isEmpty() || ComposerInput.isComposerNote(text) ? null : text;
    }

    /** Every runtime event: turn/started sends the user's message, turn/completed sends Taku's final reply. */
    static void event(JSONObject event) {
        String method = event.optString("method");
        JSONObject p = event.optJSONObject("params");
        if (p == null) return;
        String thread = p.optString("threadId");
        if (method.equals("turn/started")) {
            JSONObject turn = p.optJSONObject("turn");
            Pending message = pending.remove(thread);
            if (turn == null || message == null || clock.getAsLong() - message.at > STALE_MS) return;
            replies.put(thread + "\n" + turn.optString("id"), "");
            send(thread, turn.optString("id"), "user", message.text);
        } else if (method.equals("item/completed")) {
            JSONObject item = p.optJSONObject("item");
            String key = thread + "\n" + p.optString("turnId");
            if (item != null && "agentMessage".equals(item.optString("type")) && replies.containsKey(key))
                replies.put(key, item.optString("text"));
        } else if (method.equals("turn/completed")) {
            JSONObject turn = p.optJSONObject("turn");
            if (turn == null) return;
            String text = replies.remove(thread + "\n" + turn.optString("id"));
            if (text == null || text.isEmpty() || !"completed".equals(turn.optString("status")) || clock.getAsLong() < offUntil) return;
            String readable = readable(thread, turn.optString("id"), text);
            if (!readable.isBlank()) send(thread, turn.optString("id"), "assistant", readable);
        }
    }

    /**
     * What the user saw: a primary reply is framed records rendered as a card, so the card's readable text is kept; a plain
     * reply is kept as written. A reply that does not parse is not kept rather than stored as protocol text.
     */
    static String readable(String thread, String turn, String text) {
        try {
            MainReplyStream stream = new MainReplyStream(HarnessCatalog.replyContract(), thread, turn, 0, "");
            stream.push(text);
            stream.finish("completed");
            if (stream.isPlain()) return text;
            JSONObject reply = stream.snapshot();
            if (reply != null && "completed".equals(reply.getJSONObject("lifecycle").optString("phase"))) return reply.optString("readableText");
        } catch (Exception unreadable) {
        }
        return "";
    }

    private static void send(String thread, String turn, String speaker, String text) {
        int cut = text.length() > MAX_TEXT ? (Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT) : text.length();
        String bounded = text.substring(0, cut);
        WORKER.execute(() -> {
            try {
                JSONObject r = MemoryBridge.provider("chat", new JSONObject().put("thread", thread).put("turn", turn).put("speaker", speaker).put("text", bounded));
                if ("off".equals(r.optString("reason"))) offUntil = clock.getAsLong() + OFF_MS;
            } catch (Exception notKept) {
                offUntil = clock.getAsLong() + OFF_MS;
            }
        });
    }
}
