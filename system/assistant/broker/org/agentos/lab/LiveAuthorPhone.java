// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local owner-turn transport for the same live_ui dispatch as native phone agents.
 * Only the waiting lane checks the full admission policy. The worker can hold the
 * workspace lock and must never take the bridge lock from its cancellation fence. */
final class LiveAuthorPhone {
    private LiveAuthorPhone() {}
    private static final long LIMIT = TimeUnit.MINUTES.toNanos(3);

    static JSONObject call(String thread, String turn, JSONObject arguments,
                           BooleanSupplier cancelled, LiveAuthorTypes.Guard guard) throws Exception {
        if (thread == null || thread.isBlank() || turn == null || turn.isBlank()
                || arguments == null || cancelled == null || guard == null)
            throw new IOException("LIVE_AUTHOR_NOT_ADMITTED");
        String callId = UUID.randomUUID().toString();
        JSONObject params = new JSONObject().put("threadId",thread).put("turnId",turn)
                .put("namespace","taku_phone").put("tool","live_ui").put("callId",callId)
                .put("arguments",new JSONObject(arguments.toString()));
        long start = System.nanoTime();
        var answer = new CompletableFuture<JSONObject>();
        NativeBridge.Replies sink = new NativeBridge.Replies() {
            @Override public boolean stillValid() {
                return !answer.isDone() && !cancelled.getAsBoolean() && System.nanoTime()-start < LIMIT;
            }
            @Override public void nativeReply(Object id, JSONObject result) {
                answer.complete(callId.equals(id) ? result : null);
            }
            @Override public void nativeReject(Object id) { answer.complete(null); }
            @Override public void abandoned(Object id) { answer.complete(null); }
        };
        try {
            check(thread,turn,cancelled,guard,start);
            // Dispatch exactly once. An interrupted publisher may have already
            // handed off the build. Do not replay via another tool or provider.
            NativeBridge.phoneCall(sink,callId,params);
            for (;;) {
                JSONObject result;
                try { result = answer.get(200,TimeUnit.MILLISECONDS); }
                catch (TimeoutException waiting) {
                    check(thread,turn,cancelled,guard,start);
                    continue;
                }
                if (result == null) throw new IOException("LIVE_AUTHOR_CANCELLED");
                return payload(result);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("LIVE_AUTHOR_CANCELLED");
        } finally {
            answer.cancel(false);
            NativeBridge.withdraw(sink);
        }
    }

    private static void check(String thread, String turn, BooleanSupplier cancelled,
                              LiveAuthorTypes.Guard guard, long start) throws Exception {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new IOException("LIVE_AUTHOR_CANCELLED");
        if (System.nanoTime()-start >= LIMIT) throw new IOException("LIVE_AUTHOR_TIMEOUT");
        if (!turn.equals(LiveAuthorTurn.activeTurn(thread)) || !LiveAuthorTurn.mayWork(thread))
            throw new IOException("LIVE_AUTHOR_NOT_ADMITTED");
        guard.check();
    }

    private static JSONObject payload(JSONObject result) throws Exception {
        JSONArray items = result.optJSONArray("contentItems");
        JSONObject row = items != null && items.length() == 1 ? items.optJSONObject(0) : null;
        if (row == null || !"inputText".equals(row.opt("type")) || !(row.opt("text") instanceof String text))
            throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED");
        if (!Boolean.TRUE.equals(result.opt("success"))) {
            int end = text.indexOf(':');
            String code = end < 0 ? text : text.substring(0,end);
            if (!code.matches("(?:LIVE_UI_|LIVE_AUTHOR_|HOTPATCH_)[A-Z0-9_]{1,64}|TURN_NOT_ACTIVE|PERMISSION_DENIED"))
                code = "LIVE_AUTHOR_PHONE_REJECTED";
            throw new HotPatchRejected(code,"live_ui");
        }
        try { return new JSONObject(text); }
        catch (org.json.JSONException invalid) { throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED"); }
    }
}
