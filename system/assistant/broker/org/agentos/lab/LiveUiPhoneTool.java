// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native tool only. The dispatch layer supplies the authenticated turn, never the model.
 * A private proposal is short lived, single use and cannot be re-created from a digest.
 * Never hold the proposal monitor during source I/O, compilation or cancellation checks. */
final class LiveUiPhoneTool {
    private LiveUiPhoneTool() {}
    record Test(LiveAuthorTypes.Span span, String setup, String check, String expectedFixture) {}
    private record FailedTest(String base, String request, String fixture) {}
    interface Checks {
        boolean types();
        boolean isolated();
        JSONObject verify(Map<String,String> files, Map<String,String> originals,
                          Map<String,Test> tests, BooleanSupplier cancelled) throws Exception;
    }
    // Installed alongside the live families, independently of the development LLM route.
    static volatile Checks checks;
    private record Owner(LiveUiActions live, String thread, String turn) {}
    private record Plan(String stamp, String digest, Map<String,String> sources) {}
    private static final long TTL = TimeUnit.MINUTES.toNanos(10);
    private static final Map<Owner,Slot> slots = new HashMap<>();
    private static final class Slot {
        final String id = UUID.randomUUID().toString();
        final long start = System.nanoTime();
        volatile boolean revoked;
        Plan plan;
        boolean preparing = true, publishing;
        final Map<String,FailedTest> failures = new HashMap<>();
        boolean invalid() { return revoked || System.nanoTime() - start >= TTL; }
    }

    /** Private cross-check for a locally generated target. The caller must
     * present the same base, bytes and checked plan that preceded its test.
     * Never return the stored sources or stamp to a phone tool caller. */
    static boolean matches(LiveUiActions live,String thread,String turn,String id,
                           String stamp,String digest,Map<String,String> files) {
        synchronized (slots) {
            Slot slot = slots.get(new Owner(live,thread,turn));
            return slot != null && !slot.invalid() && !slot.publishing && !slot.preparing
                    && slot.id.equals(id) && slot.plan != null && slot.plan.stamp.equals(stamp)
                    && slot.plan.digest.equals(digest) && slot.plan.sources.equals(files);
        }
    }

    static void discardTurn(String thread, String turn) {
        synchronized (slots) {
            slots.entrySet().removeIf(entry -> {
                Owner o = entry.getKey();
                if (!o.thread.equals(thread) || !(turn.isEmpty() || o.turn.equals(turn))) return false;
                entry.getValue().revoked = true;
                return true;
            });
        }
    }

    static JSONObject call(String thread, String turn, JSONObject args, BooleanSupplier cancelled) throws Exception {
        if (checks == null) throw refused("LIVE_UI_NOT_READY");
        if (!(LiveOsFamilies.installedFamily("liveui/") instanceof LiveUiActions live)) throw refused("LIVE_UI_NO_KIT");
        return call(live, thread, turn, args, cancelled);
    }

    static JSONObject call(LiveUiActions live, String thread, String turn, JSONObject args,
                           BooleanSupplier cancelled) throws Exception {
        if (thread == null || thread.isBlank() || turn == null || turn.isBlank() || cancelled == null
                || thread.length() > 512 || turn.length() > 512 || args == null) throw invalid();
        guard(cancelled);
        Owner owner = new Owner(live, thread, turn);
        Checks policy = checks;
        String action = text(args,"action");
        try {
            switch (action) {
                case "status" -> {
                    only(args,"action");
                    JSONObject status = live.status(thread);
                    return new JSONObject().put("ready",status.optBoolean("ready"))
                            .put("problems",status.opt("problems")).put("history",status.opt("history"))
                            .put("typeCheckConfigured",policy != null && policy.types())
                            .put("isolatedTestConfigured",policy != null && policy.isolated());
                }
                case "search", "slice" -> {
                    if ("search".equals(action)) only(args,"action","query");
                    else only(args,"action","path","start","count");
                    JSONObject query = new JSONObject(args.toString());
                    query.remove("action");
                    return live.control("liveui/"+action,query,thread);
                }
                case "preview" -> {
                    only(args,"action","files");
                    return preview(owner,args.optJSONArray("files"),policy,cancelled);
                }
                case "discard", "publish" -> {
                    boolean publish = "publish".equals(action);
                    if (publish) only(args,"action","proposalId","expectedPlanDigest","summary");
                    else only(args,"action","proposalId");
                    String id = text(args,"proposalId");
                    String note = publish ? text(args,"summary") : "";
                    String digest = publish ? text(args,"expectedPlanDigest") : "";
                    if (publish && (note.isBlank() || note.length() > 240 || !digest.matches("[a-f0-9]{64}")))
                        throw invalid();
                    Slot slot;
                    synchronized (slots) {
                        slot = slots.get(owner);
                        if (slot == null || slot.invalid() || !slot.id.equals(id) || slot.plan == null || slot.publishing)
                            throw refused("LIVE_UI_PROPOSAL_EXPIRED");
                        if (!publish) {
                            release(owner,slot);
                            return new JSONObject().put("outcome","discarded");
                        }
                        if (!slot.plan.digest.equals(digest)) throw refused("LIVE_UI_PLAN_STALE");
                        slot.publishing = true;
                    }
                    try {
                        Plan plan = slot.plan;
                        guard(cancelled);
                        return live.publishAuthor(thread,plan.stamp,plan.sources,note,
                                () -> slot.invalid() || cancelled.getAsBoolean(),plan.digest);
                    } finally {
                        synchronized (slots) { release(owner,slot); }
                    }
                }
                default -> throw invalid();
            }
        } catch (IOException stopped) {
            if ("LIVE_AUTHOR_CANCELLED".equals(stopped.getMessage())) throw refused("LIVE_UI_CANCELLED");
            throw stopped;
        }
    }

    // Forget proposed code and one-use handles, but preserve failed test digests
    // across retries on this turn. Neither discard nor a failed preview may erase them.
    private static void release(Owner owner, Slot slot) {
        slot.plan = null;
        slot.preparing = slot.publishing = false;
        if (slot.revoked || slot.failures.isEmpty()) slots.remove(owner,slot);
    }

    private static JSONObject preview(Owner owner, JSONArray changes, Checks policy,
                                      BooleanSupplier cancelled) throws Exception {
        if (changes == null || changes.length() == 0 || changes.length() > 8) throw invalid();
        Slot slot = new Slot();
        synchronized (slots) {
            // Expire source and receipts, never a failed check merely because
            // a slow turn has crossed the proposal TTL. Turn teardown owns those.
            slots.values().removeIf(entry -> {
                if (entry.revoked) return true;
                if (!entry.invalid() || entry.preparing || entry.publishing) return false;
                entry.plan = null;
                return entry.failures.isEmpty();
            });
            Slot old = slots.get(owner);
            if ((old != null && (old.publishing || old.preparing)) || (old == null && slots.size() >= 8))
                throw refused("LIVE_UI_BUSY");
            if (old != null) {
                old.revoked = true;
                slot.failures.putAll(old.failures);
            }
            slots.put(owner,slot);
        }
        BooleanSupplier stop = () -> slot.invalid() || cancelled.getAsBoolean();
        boolean kept = false;
        try {
            guard(stop);
            LiveUiActions live = owner.live;
            String stamp = live.authorStamp(owner.thread);
            Map<String,String> files = new LinkedHashMap<>();
            Map<String,String> hashes = new HashMap<>();
            Map<String,Test> tests = new LinkedHashMap<>();
            Map<String,String> identities = new HashMap<>();
            for (int i=0; i<changes.length(); i++) {
                guard(stop);
                JSONObject item = changes.optJSONObject(i);
                if (item == null) throw invalid();
                String path = LiveUiSource.path(item), expected = text(item,"expectSha256");
                if (hashes.put(path,expected) != null) throw invalid();
                FailedTest pinned = slot.failures.get(path);
                if (pinned != null && !pinned.base.equals(expected)) pinned = null;
                if (pinned != null && !item.has("test")) throw refused("LIVE_UI_TEST_CHANGED");
                String next;
                if ("absent".equals(expected)) {
                    only(item,"path","expectSha256","content");
                    next = text(item,"content");
                    try {
                        live.read(path,false);
                        throw refused("LIVE_UI_WRITE_CONFLICT");
                    } catch (HotPatchRejected missing) {
                        if (!"LIVE_UI_FILE_MISSING".equals(missing.code)) throw missing;
                    }
                } else {
                    only(item,"path","expectSha256","edits","test");
                    JSONObject patch = new JSONObject(item.toString());
                    patch.remove("test");
                    JSONObject current = live.read(path,false);
                    String original = current.getString("content");
                    next = LiveUiSource.edit(original,current.getString("sha256"),patch);
                    if (next.equals(original)) throw refused("LIVE_AUTHOR_NO_CHANGE");
                    if (item.has("test")) {
                        if (policy == null || !policy.isolated()) throw refused("LIVE_UI_TEST_UNAVAILABLE");
                        JSONObject test = item.optJSONObject("test");
                        JSONArray edits = patch.getJSONArray("edits");
                        if (test == null || edits.length() != 1 ||
                                !(path.endsWith(".tsx") || path.endsWith(".ts"))) throw invalid();
                        only(test,"setup","check");
                        String setup = text(test,"setup"), check = text(test,"check");
                        if (setup.isBlank() || check.isBlank()) throw invalid();
                        JSONObject edit = edits.getJSONObject(0);
                        int start = original.indexOf(edit.getString("before"));
                        int end = start + edit.getString("after").length();
                        if (start < 0 || end <= start) throw invalid();
                        String key = HotPatchSigner.sha256Hex(new JSONArray().put(edit.getString("before"))
                                .put(setup).put(check).toString().getBytes(StandardCharsets.UTF_8));
                        if (pinned != null && !pinned.request.equals(key)) throw refused("LIVE_UI_TEST_CHANGED");
                        identities.put(path,key);
                        tests.put(path,new Test(new LiveAuthorTypes.Span(path,start,end),setup,check,
                                pinned == null ? null : pinned.fixture));
                    }
                }
                if (next.getBytes(StandardCharsets.UTF_8).length > LiveUiWorkspace.MAX_FILE_BYTES)
                    throw refused("LIVE_UI_FILE_TOO_LARGE");
                files.put(path,next);
            }
            if (slot.failures.size() + tests.keySet().stream().filter(k -> !slot.failures.containsKey(k)).count() > 64)
                throw refused("LIVE_UI_BUSY");
            LiveUiActions.AuthorPreview preview = live.previewAuthorSources(owner.thread,stamp,files,stop);
            JSONObject result = preview.receipt();
            guard(stop);
            if (!"checked".equals(result.opt("outcome"))) return result;
            for (var row : hashes.entrySet()) {
                String original = preview.originals().get(row.getKey());
                if (original == null || !("absent".equals(row.getValue()) ? original.isEmpty()
                        : row.getValue().equals(HotPatchSigner.sha256Hex(original.getBytes(StandardCharsets.UTF_8)))))
                    throw refused("LIVE_UI_WRITE_CONFLICT");
            }
            JSONObject verification = policy == null ? new JSONObject().put("outcome","compile_only")
                    : policy.verify(files,preview.originals(),tests,stop);
            String state = verification.optString("outcome");
            if ("test_failed".equals(state)) {
                JSONArray reports = verification.getJSONArray("tests");
                for (int i=0; i<reports.length(); i++) {
                    JSONObject report = reports.getJSONObject(i);
                    if (!"passed".equals(report.opt("fixtureState")) || "passed".equals(report.opt("status"))) continue;
                    String path = report.getString("path");
                    slot.failures.put(path,new FailedTest(hashes.get(path),identities.get(path),
                            report.getString("fixtureSha256")));
                }
            }
            if (!("compile_only".equals(state) || "verified".equals(state))) return verification;
            if (!tests.isEmpty() && !"verified".equals(state)) throw refused("LIVE_UI_TEST_UNAVAILABLE");
            String digest = result.optString("planDigest");
            if (!digest.matches("[0-9a-f]{64}")) throw refused("LIVE_UI_PLAN_STALE");
            JSONObject reply = new JSONObject().put("outcome","checked").put("planDigest",digest)
                    .put("proposalId",slot.id).put("checks",verification)
                    .put("modules",result.opt("plannedModules")).put("removed",result.opt("removed"));
            guard(stop);
            synchronized (slots) {
                if (slot.invalid() || slots.get(owner)!=slot) throw refused("LIVE_UI_PROPOSAL_EXPIRED");
                slot.preparing = false;
                slot.plan = new Plan(stamp,digest,Map.copyOf(files));
                kept = true;
            }
            return reply;
        } finally {
            if (!kept) synchronized (slots) { release(owner,slot); }
        }
    }

    private static void guard(BooleanSupplier cancelled) throws HotPatchRejected {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw refused("LIVE_UI_CANCELLED");
    }

    private static void only(JSONObject input, String... allowed) throws HotPatchRejected {
        Set<String> fields = Set.of(allowed);
        for (var it = input.keys(); it.hasNext();) if (!fields.contains(it.next())) throw invalid();
    }

    private static String text(JSONObject input,String key) throws HotPatchRejected {
        if (!(input.opt(key) instanceof String s) || !StandardCharsets.UTF_8.newEncoder().canEncode(s)) throw invalid();
        return s;
    }

    private static HotPatchRejected invalid() { return refused("LIVE_UI_ARG_INVALID"); }
    private static HotPatchRejected refused(String code) { return new HotPatchRejected(code,"live_ui"); }
}
