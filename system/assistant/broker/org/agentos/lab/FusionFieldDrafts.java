// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion write-back drafts (FM-3, contract §2.7.3): what the model proposed for a field, and where it is in
 * {@code proposed → inserting → inserted | failed}, {@code rewriting → superseded}, {@code parked}, {@code discarded}.
 * One live draft per conversation: a newer proposal in the same conversation supersedes the older one. Persisted
 * in {@code HaiproStateFile("fusion-field")} so a broker restart neither loses a draft nor leaves one "inserting".
 *
 * <p>Thread-safe: every method is synchronized on this store; the feed section reads {@link #snapshot()}.
 */
final class FusionFieldDrafts {
    static final String PROPOSED = "proposed", INSERTING = "inserting", INSERTED = "inserted", FAILED = "failed",
            REWRITING = "rewriting", SUPERSEDED = "superseded", PARKED = "parked", DISCARDED = "discarded";
    /** States the card may show and the user may act on. */
    static final List<String> LIVE = List.of(PROPOSED, INSERTING, FAILED, REWRITING);
    /** States a tap on Insert may start from (a parked draft too: "回到那个输入框再唤起时可以直接插入"). */
    static final List<String> INSERTABLE = List.of(PROPOSED, FAILED, PARKED);
    /** Finished drafts kept for get / the snapshot, newest first. */
    static final int KEEP = 16, PARKED_SHOWN = 8;
    static final long DEFAULT_PARK_MS = 10 * 60_000L, REWRITE_TIMEOUT_MS = 30_000L, FINISHED_KEEP_MS = 10 * 60_000L;
    /**
     * A proposed or failed draft nobody acted on (Home parks the ones it does not show, but Home may be absent or
     * gone) is discarded after the card's pop window plus the park time, so the foreground watch never runs forever.
     */
    static final long LIVE_MAX_MS = 15 * 60_000L;
    static final String BUSY = "FIELD_DRAFT_BUSY", CLOSED = "FIELD_DRAFT_CLOSED", UNKNOWN = "FIELD_DRAFT_UNKNOWN",
            SUPERSEDED_CODE = "FIELD_DRAFT_SUPERSEDED";

    /** The registered target: only ever from Home's AssistStructure (the request's invocationFusion), never the model. */
    record Target(String app, String packageName, String title, String label) {
        JSONObject json() throws Exception {
            return new JSONObject().put("app", app).put("pkg", packageName).put("title", title).put("label", label);
        }
        static Target from(JSONObject o) {
            return o == null ? null : new Target(o.optString("app"), o.optString("pkg"), o.optString("title"), o.optString("label"));
        }
    }

    private final HaiproStateFile file;
    private final LongSupplier clock;
    /** draftId → draft JSON, insertion order = creation order. */
    private final Map<String, JSONObject> drafts = new LinkedHashMap<>();

    FusionFieldDrafts(File directory, LongSupplier clock) throws Exception {
        this.file = directory == null ? null : new HaiproStateFile(directory, "fusion-field", 1);
        this.clock = clock;
        load();
    }

    private void load() throws Exception {
        if (file == null) return;
        JSONObject state = file.load();
        if (state == null) return;
        JSONArray list = state.optJSONArray("drafts");
        if (list == null) return;
        for (int i = 0; i < list.length(); i++) {
            JSONObject d = list.optJSONObject(i);
            if (d == null || d.optString("draftId").isEmpty()) continue;
            // A restart mid-insert: the helper died with the old broker; whether text landed is unknown.
            if (INSERTING.equals(d.optString("state"))) fail(d, "FIELD_STATE_UNVERIFIED", false);
            drafts.put(d.getString("draftId"), d);
        }
    }

    private void save() {
        if (file == null) return;
        try {
            JSONArray list = new JSONArray();
            for (JSONObject d : drafts.values()) list.put(d);
            file.save(new JSONObject().put("version", 1).put("drafts", list));
        } catch (Exception unsaved) {
            System.err.println("HaiPro Fusion field drafts not saved: " + unsaved);
        }
    }

    /**
     * Registers a new proposal. A live or parked draft in the same conversation (or, without a conversation, for the
     * same package) becomes {@code superseded}; {@code supersedes} names it.
     */
    synchronized JSONObject propose(String conversationId, String taskId, Target target, String text, long invocationAt)
            throws Exception {
        long now = clock.getAsLong();
        String previous = null;
        for (JSONObject d : drafts.values()) {
            String state = d.optString("state");
            if (!LIVE.contains(state) && !PARKED.equals(state)) continue;
            boolean same = conversationId.isEmpty()
                    ? d.optString("conversationId").isEmpty() && target.packageName().equals(d.getJSONObject("target").optString("pkg"))
                    : conversationId.equals(d.optString("conversationId"));
            if (!same) continue;
            if (INSERTING.equals(state)) throw new IllegalStateException(BUSY);
            d.put("state", SUPERSEDED).put("updatedAt", now);
            previous = d.getString("draftId");
        }
        JSONObject draft = new JSONObject().put("draftId", "fd-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16))
                .put("conversationId", conversationId).put("taskId", taskId).put("state", PROPOSED)
                .put("text", text).put("chars", text.codePointCount(0, text.length()))
                .put("target", target.json()).put("createdAt", now).put("updatedAt", now)
                .put("invocationAt", invocationAt).put("supersedes", previous == null ? JSONObject.NULL : previous)
                .put("error", JSONObject.NULL).put("copied", false).put("mode", JSONObject.NULL)
                .put("anchor", JSONObject.NULL).put("parkedUntil", 0);
        drafts.put(draft.getString("draftId"), draft);
        trim(now);
        save();
        return new JSONObject(draft.toString());
    }

    /** A copy of one draft, or null. */
    synchronized JSONObject get(String draftId) {
        JSONObject d = drafts.get(draftId);
        return d == null ? null : copy(d);
    }

    /** The live draft of a conversation (for a rewrite's supersede and the tool's target fallback), or null. */
    synchronized JSONObject live(String conversationId) {
        if (conversationId == null || conversationId.isEmpty()) return null;
        JSONObject found = null;
        for (JSONObject d : drafts.values())
            if (conversationId.equals(d.optString("conversationId"))
                    && (LIVE.contains(d.optString("state")) || PARKED.equals(d.optString("state")))) found = d;
        return found == null ? null : copy(found);
    }

    /**
     * Claims a draft for one insert: exactly one caller moves it to {@code inserting}; a second concurrent insert is
     * refused with {@link #BUSY}, a finished or superseded one with {@link #CLOSED} / {@link #SUPERSEDED_CODE}.
     */
    synchronized JSONObject beginInsert(String draftId) throws Exception {
        JSONObject d = require(draftId);
        String state = d.optString("state");
        if (INSERTING.equals(state)) throw new IllegalStateException(BUSY);
        if (SUPERSEDED.equals(state)) throw new IllegalStateException(SUPERSEDED_CODE);
        if (!INSERTABLE.contains(state)) throw new IllegalStateException(CLOSED);
        d.put("state", INSERTING).put("updatedAt", clock.getAsLong()).put("error", JSONObject.NULL).put("copied", false);
        save();
        return copy(d);
    }

    /** The insert finished: {@code inserted} with the mode used. */
    synchronized void inserted(String draftId, String mode) throws Exception {
        JSONObject d = require(draftId);
        d.put("state", INSERTED).put("mode", mode).put("updatedAt", clock.getAsLong()).put("error", JSONObject.NULL);
        save();
    }

    /** The insert failed with {@code code}; {@code copied}: the text was left on the clipboard for a manual paste. */
    synchronized void failed(String draftId, String code, boolean copied) throws Exception {
        JSONObject d = require(draftId);
        fail(d, code, copied);
        save();
    }

    private void fail(JSONObject d, String code, boolean copied) {
        try {
            d.put("state", FAILED).put("error", code).put("copied", copied).put("updatedAt", clock.getAsLong());
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** Rewrite asked: the draft waits for its successor (≤ 30 s, then back to {@code proposed}). */
    synchronized JSONObject rewriting(String draftId) throws Exception {
        JSONObject d = require(draftId);
        String state = d.optString("state");
        if (!PROPOSED.equals(state) && !FAILED.equals(state) && !PARKED.equals(state)) throw new IllegalStateException(CLOSED);
        if (d.optString("conversationId").isEmpty()) throw new IllegalStateException("FIELD_REWRITE_UNAVAILABLE");
        d.put("state", REWRITING).put("updatedAt", clock.getAsLong()).put("error", JSONObject.NULL);
        save();
        return copy(d);
    }

    /** Dismissed: {@code park} keeps it for {@code parkMs} (the -1 page lists it; Insert still works), else discarded. */
    synchronized void discard(String draftId, boolean park, long parkMs) throws Exception {
        JSONObject d = require(draftId);
        String state = d.optString("state");
        if (INSERTING.equals(state)) throw new IllegalStateException(BUSY);
        long now = clock.getAsLong();
        if (park && (LIVE.contains(state) || PARKED.equals(state)))
            d.put("state", PARKED).put("parkedUntil", now + Math.max(0, parkMs)).put("updatedAt", now);
        else if (!INSERTED.equals(state) && !SUPERSEDED.equals(state))
            d.put("state", DISCARDED).put("updatedAt", now);
        save();
    }

    /** Where the card should sit (the probe's field top, keyboard top, screen size), set after a probe. */
    synchronized void anchor(String draftId, JSONObject anchor) throws Exception {
        JSONObject d = drafts.get(draftId);
        if (d == null) return;
        d.put("anchor", anchor == null ? JSONObject.NULL : anchor);
        save();
    }

    /**
     * Time passes: parked drafts past their time are dropped, a rewrite with no successor in 30 s goes back to
     * {@code proposed}, an untouched proposed or failed draft goes after 15 minutes, finished drafts older than 10
     * minutes are forgotten. True when anything changed.
     */
    synchronized boolean expire() throws Exception {
        long now = clock.getAsLong();
        boolean changed = false;
        for (JSONObject d : new ArrayList<>(drafts.values())) {
            String state = d.optString("state");
            if (PARKED.equals(state) && d.optLong("parkedUntil") <= now) {
                d.put("state", DISCARDED).put("updatedAt", now);
                changed = true;
            } else if ((PROPOSED.equals(state) || FAILED.equals(state)) && now - d.optLong("updatedAt") >= LIVE_MAX_MS) {
                d.put("state", DISCARDED).put("updatedAt", now);
                changed = true;
            } else if (REWRITING.equals(state) && now - d.optLong("updatedAt") >= REWRITE_TIMEOUT_MS) {
                d.put("state", PROPOSED).put("error", "FIELD_REWRITE_TIMEOUT").put("updatedAt", now);
                changed = true;
            }
        }
        changed |= trim(now);
        if (changed) save();
        return changed;
    }

    /** Whether any draft is live or parked (the ticker and the foreground watch run only then). */
    synchronized boolean active() {
        for (JSONObject d : drafts.values()) {
            String state = d.optString("state");
            if (LIVE.contains(state) || PARKED.equals(state)) return true;
        }
        return false;
    }

    /** The feed's {@code field} section: the newest live draft as {@code current}, parked drafts newest first. */
    synchronized JSONObject snapshot(String foreground, long foregroundAt) throws Exception {
        JSONObject current = null;
        JSONArray parked = new JSONArray();
        List<JSONObject> newestFirst = new ArrayList<>(drafts.values());
        java.util.Collections.reverse(newestFirst);
        for (JSONObject d : newestFirst) {
            String state = d.optString("state");
            if (current == null && LIVE.contains(state)) current = copy(d);
            else if (PARKED.equals(state) && parked.length() < PARKED_SHOWN) parked.put(copy(d));
        }
        JSONObject latest = newestFirst.isEmpty() ? null : newestFirst.get(0);
        return new JSONObject().put("current", current == null ? JSONObject.NULL : current).put("parked", parked)
                .put("last", latest == null ? JSONObject.NULL : new JSONObject().put("draftId", latest.getString("draftId"))
                        .put("state", latest.optString("state")).put("error", latest.opt("error"))
                        .put("copied", latest.optBoolean("copied")).put("updatedAt", latest.optLong("updatedAt")))
                .put("foreground", foreground == null ? JSONObject.NULL : foreground).put("foregroundAt", foregroundAt);
    }

    /** Every draft, newest first (fusion/field/get without an id). */
    synchronized JSONArray all() {
        JSONArray out = new JSONArray();
        List<JSONObject> list = new ArrayList<>(drafts.values());
        for (int i = list.size() - 1; i >= 0; i--) out.put(copy(list.get(i)));
        return out;
    }

    private boolean trim(long now) {
        boolean changed = false;
        List<String> finished = new ArrayList<>();
        for (JSONObject d : drafts.values()) {
            String state = d.optString("state");
            if (LIVE.contains(state) || PARKED.equals(state)) continue;
            if (now - d.optLong("updatedAt") > FINISHED_KEEP_MS) { finished.add(d.optString("draftId")); continue; }
        }
        for (String id : finished) { drafts.remove(id); changed = true; }
        while (drafts.size() > KEEP) {
            String oldest = null;
            for (JSONObject d : drafts.values()) {
                String state = d.optString("state");
                if (!LIVE.contains(state) && !PARKED.equals(state)) { oldest = d.optString("draftId"); break; }
            }
            if (oldest == null) break;
            drafts.remove(oldest);
            changed = true;
        }
        return changed;
    }

    private JSONObject require(String draftId) throws IOException {
        JSONObject d = draftId == null ? null : drafts.get(draftId);
        if (d == null) throw new IllegalArgumentException(UNKNOWN);
        return d;
    }

    private static JSONObject copy(JSONObject d) {
        try { return new JSONObject(d.toString()); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
