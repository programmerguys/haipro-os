// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The phone owner's personal branch of the live UI ({@code liveui/history}, {@code undo}, {@code checkout},
 * {@code tag}, {@code export}; {@link LiveUiActions}): every version that went live, so "back one step", "back to the
 * black-and-gold one from last night" and "what have I changed" are one call each. A small content-addressed store,
 * like git without the branches:
 * <pre>
 * history/index.json        {schema:"haipro.liveui-history/1", head, nextSeq, tags:{name: revId}, revs:[rev, …]}
 * history/objects/&lt;sha256&gt;   one file's bytes, written once, never changed (named by their SHA-256, checked on read)
 * </pre>
 * A rev ({@link Rev}) is a whole state of the workspace, recorded as its difference from the kit's baseline:
 * {@code tree} maps every file that differs from the baseline (edited or new) to its object. The baseline itself
 * (the factory UI) is the kit's, so a rev with an empty tree is the factory state, and {@code head} null means "the
 * factory build, nothing of ours recorded". {@code parentRevId} is the head the rev was made on: {@code undo} walks
 * it, {@code checkout} jumps anywhere (also forward again: redo).
 *
 * <p>Limits: at most {@link #maxUntagged} revs without a tag (the oldest go first, never the head), and at most
 * {@link #MAX_OBJECT_BYTES} of objects (again oldest untagged first); a tagged rev is kept until its tag is moved or
 * removed. When a rev goes, its children are re-parented to its parent, so {@code undo} still walks back in order.
 * {@code index.json} is replaced atomically; an object is a fresh {@code CREATE_NEW} file renamed into place; the
 * history directory and the objects directory must be real directories (a symbolic link is {@code LIVE_UI_SYMLINK}).
 * Not thread-safe: {@link LiveUiActions} holds its lock around every call.
 */
final class LiveUiHistory {
    static final String SCHEMA = "haipro.liveui-history/1";
    static final int DEFAULT_MAX_UNTAGGED = 30;
    static final long MAX_OBJECT_BYTES = 64L * 1024 * 1024;
    static final int MAX_SUMMARY_CHARS = 400;
    static final int MAX_TAG_CHARS = 64;
    static final String FACTORY = "factory";
    static final Pattern REV_ID = Pattern.compile("r[1-9][0-9]{0,9}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

    /** One recorded version. {@code tree}: path key → SHA-256 of every file that differs from the baseline. */
    static final class Rev {
        String revId;
        String parentRevId;
        long createdAtMs;
        /** {@code apply} (a liveui/apply that went live), {@code revert} (liveui/revert), {@code draft} (edits put aside by undo/checkout). */
        String kind;
        String summary;
        String baseBuildId;
        String buildId;
        String outcome;
        Map<String, String> tree = new TreeMap<>();
        /** Files that differ from the parent's tree (added, changed or put back to the baseline). */
        List<String> changedFiles = new ArrayList<>();

        JSONObject toJson() throws Exception {
            JSONObject t = new JSONObject();
            for (Map.Entry<String, String> e : tree.entrySet()) t.put(e.getKey(), e.getValue());
            return new JSONObject().put("revId", revId).put("parentRevId", parentRevId == null ? JSONObject.NULL : parentRevId)
                    .put("createdAtMs", createdAtMs).put("kind", kind).put("summary", summary).put("baseBuildId", baseBuildId)
                    .put("buildId", buildId == null ? JSONObject.NULL : buildId).put("outcome", outcome == null ? JSONObject.NULL : outcome)
                    .put("tree", t).put("changedFiles", new JSONArray(changedFiles));
        }

        static Rev fromJson(JSONObject j) throws Exception {
            Rev r = new Rev();
            r.revId = j.getString("revId");
            if (!REV_ID.matcher(r.revId).matches()) throw new IOException("bad revId " + r.revId);
            r.parentRevId = j.isNull("parentRevId") ? null : j.getString("parentRevId");
            r.createdAtMs = j.optLong("createdAtMs");
            r.kind = j.optString("kind", "apply");
            r.summary = j.optString("summary", "");
            r.baseBuildId = j.optString("baseBuildId", "");
            r.buildId = j.isNull("buildId") ? null : j.optString("buildId", null);
            r.outcome = j.isNull("outcome") ? null : j.optString("outcome", null);
            JSONObject t = j.optJSONObject("tree");
            if (t != null) for (Iterator<String> it = t.keys(); it.hasNext(); ) {
                String key = it.next();
                String sha = t.getString(key);
                LiveUiWorkspace.checkPath(key);
                if (!SHA.matcher(sha).matches()) throw new IOException("bad object " + sha);
                r.tree.put(key, sha);
            }
            JSONArray c = j.optJSONArray("changedFiles");
            if (c != null) for (int n = 0; n < c.length(); n++) r.changedFiles.add(c.getString(n));
            return r;
        }
    }

    final File dir;
    final int maxUntagged;
    /** Oldest first. */
    private final List<Rev> revs = new ArrayList<>();
    private final Map<String, String> tags = new TreeMap<>();
    /** A checkout or reapply can create a new build without creating a new revision. */
    private final LinkedHashMap<String, String> revisionsByBuild = new LinkedHashMap<>();
    private String head;
    private long nextSeq = 1;
    private boolean loaded;

    LiveUiHistory(File dir, int maxUntagged) {
        this.dir = dir;
        this.maxUntagged = Math.max(1, maxUntagged);
    }

    File indexFile() { return new File(dir, "index.json"); }
    File objectsDir() { return new File(dir, "objects"); }

    // ------------------------------------------------------------------------------------------------ reading

    String head() throws Exception { load(); return head; }

    List<Rev> revs() throws Exception { load(); return Collections.unmodifiableList(revs); }

    Map<String, String> tags() throws Exception { load(); return Collections.unmodifiableMap(tags); }

    Rev get(String revId) throws Exception {
        load();
        for (Rev r : revs) if (r.revId.equals(revId)) return r;
        return null;
    }

    /** The head's tree; empty for the factory state. */
    Map<String, String> headTree() throws Exception {
        Rev h = head == null ? null : get(head);
        return h == null ? Map.of() : h.tree;
    }

    /** Tags on one rev, sorted. */
    List<String> tagsOf(String revId) throws Exception {
        load();
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : tags.entrySet()) if (e.getValue().equals(revId)) out.add(e.getKey());
        return out;
    }

    /**
     * A rev named by its id ({@code r12}) or by a tag; {@link #FACTORY} names the factory state and answers null.
     * Unknown: {@code LIVE_UI_HISTORY_UNKNOWN}.
     */
    Rev resolve(String ref) throws Exception {
        load();
        if (ref == null || ref.isEmpty()) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "revId or tag is required");
        if (ref.equals(FACTORY)) return null;
        Rev byId = REV_ID.matcher(ref).matches() ? get(ref) : null;
        if (byId != null) return byId;
        String tagged = tags.get(ref);
        if (tagged != null && get(tagged) != null) return get(tagged);
        throw new HotPatchRejected("LIVE_UI_HISTORY_UNKNOWN", "'" + ref + "' is neither a version id nor a tag; liveui/history lists them"
                + (REV_ID.matcher(ref).matches() ? " (old untagged versions are dropped after " + maxUntagged + ")" : ""));
    }

    /** A rev's files, each checked against its digest: key → bytes. */
    Map<String, byte[]> contents(Rev rev) throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        if (rev == null) return out;
        for (Map.Entry<String, String> e : rev.tree.entrySet()) out.put(e.getKey(), readObject(e.getValue()));
        return out;
    }

    byte[] readObject(String sha) throws Exception {
        if (!SHA.matcher(sha).matches()) throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", "bad object name " + sha);
        Path file = new File(checkedObjectsDir(false), sha).toPath();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", "object " + sha.substring(0, 12) + " is missing");
        byte[] data = Files.readAllBytes(file);
        if (!HotPatchSigner.sha256Hex(data).equals(sha)) throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", "object " + sha.substring(0, 12) + " does not match its digest");
        return data;
    }

    /** Heal only missing or truncated objects of the persisted head. Read its index without load(),
     * which can quarantine a broken index. Never move the head or reconstruct a revision from drafts. */
    int recoverVerifiedHead(String baseBuildId, Map<String, byte[]> workspace) throws Exception {
        if (baseBuildId == null || !HotPatchSigner.BUILD_ID.matcher(baseBuildId).matches() || workspace == null) return 0;
        Path objects = checkedObjectsDir(false).toPath();
        Path index = indexFile().toPath();
        if (Files.isSymbolicLink(index)) throw new HotPatchRejected("LIVE_UI_SYMLINK", "history index is a symbolic link");
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return 0;
        JSONObject json;
        try (java.io.InputStream input = Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS)) {
            json = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        if (!SCHEMA.equals(json.opt("schema")) || json.isNull("head")) return 0;
        String id = json.getString("head");
        if (loaded && !id.equals(head)) return 0;
        JSONArray list = json.getJSONArray("revs");
        Rev current = null;
        for (int n = 0; n < list.length(); n++) {
            JSONObject entry = list.getJSONObject(n);
            if (!id.equals(entry.opt("revId"))) continue;
            if (current != null) throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", "ambiguous head");
            current = Rev.fromJson(entry);
        }
        if (current == null || !baseBuildId.equals(current.baseBuildId)) return 0;
        Map<String, byte[]> repair = new TreeMap<>();
        for (Map.Entry<String, String> entry : current.tree.entrySet()) {
            String sha = entry.getValue();
            Path target = objects.resolve(sha);
            boolean missing = Files.notExists(target, LinkOption.NOFOLLOW_LINKS);
            if (!missing) {
                var attr = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attr.isSymbolicLink()) throw new HotPatchRejected("LIVE_UI_SYMLINK", "linked history object");
                if (!attr.isRegularFile()) throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", "invalid history object");
                if (attr.size() != 0) continue;
            }
            byte[] data = workspace.get(entry.getKey());
            if (data == null || data.length > LiveUiWorkspace.MAX_FILE_BYTES || (!missing && data.length == 0)) continue;
            byte[] copy = data.clone();
            if (sha.equals(HotPatchSigner.sha256Hex(copy))) repair.put(sha, copy);
        }
        if (repair.isEmpty()) return 0;
        Path safe = checkedObjectsDir(true).toPath();
        int restored = 0;
        try {
            for (Map.Entry<String, byte[]> entry : repair.entrySet()) {
                Path target = safe.resolve(entry.getKey());
                if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                    var attr = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attr.isRegularFile() || attr.size() != 0) continue;
                }
                LiveUiWorkspace.writeFile(target, entry.getValue(), true, false);
                restored++;
            }
        } finally {
            if (restored > 0) HotPatchSigner.syncDirectory(safe);
        }
        return restored;
    }

    // ------------------------------------------------------------------------------------------------ writing

    /**
     * Records {@code files} (every file that differs from the baseline: key → bytes) as a new rev on top of the head.
     * {@code moveHead} false records a draft beside the head (the head stays). Saves, then prunes.
     */
    Rev record(String kind, String summary, String baseBuildId, String buildId, String outcome, Map<String, byte[]> files,
               boolean moveHead, long nowMs) throws Exception {
        load();
        Rev rev = new Rev();
        rev.revId = "r" + nextSeq++;
        rev.parentRevId = head;
        rev.createdAtMs = nowMs;
        rev.kind = kind;
        rev.summary = clip(summary, MAX_SUMMARY_CHARS);
        rev.baseBuildId = baseBuildId;
        rev.buildId = buildId;
        rev.outcome = outcome;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String key = LiveUiWorkspace.checkPath(e.getKey());
            rev.tree.put(key, writeObject(e.getValue()));
        }
        // The index must never outlive the names of the immutable objects it references.
        if (!rev.tree.isEmpty()) HotPatchSigner.syncDirectory(objectsDir().toPath());
        rev.changedFiles.addAll(diff(headTree(), rev.tree));
        revs.add(rev);
        if (moveHead) head = rev.revId;
        savePruned();
        return rev;
    }

    void setHead(String revId) throws Exception { setHead(revId, null); }

    void setHead(String revId, String buildId) throws Exception {
        load();
        if (revId != null && get(revId) == null) throw new HotPatchRejected("LIVE_UI_HISTORY_UNKNOWN", revId);
        head = revId;
        bindBuild(buildId, revId);
        save();
    }

    /** Only a known deployment is evidence for the effective revision. Never infer it from the workspace. */
    String revisionForBuild(String buildId) throws Exception {
        load();
        if (buildId == null || buildId.isEmpty()) return null;
        String id = revisionsByBuild.get(buildId);
        if (id != null) return FACTORY.equals(id) || get(id) != null ? id : null;
        for (Rev rev : revs) if (buildId.equals(rev.buildId)) return rev.revId;
        return null;
    }

    private void bindBuild(String buildId, String revId) {
        if (buildId == null || buildId.isEmpty()) return;
        revisionsByBuild.put(buildId, revId == null ? FACTORY : revId);
        while (revisionsByBuild.size() > 64) revisionsByBuild.remove(revisionsByBuild.keySet().iterator().next());
    }

    /** Puts {@code name} on {@code revId} (moving it from another rev); answers the rev it was on before, or null. */
    String tag(String name, String revId) throws Exception {
        load();
        String clean = checkTag(name);
        if (get(revId) == null) throw new HotPatchRejected("LIVE_UI_HISTORY_UNKNOWN", revId);
        String before = tags.put(clean, revId);
        save();
        return before;
    }

    /** Removes a tag; answers the rev it was on, or null when there was no such tag. The rev may be pruned later. */
    String untag(String name) throws Exception {
        load();
        String before = tags.remove(name);
        if (before != null) {
            savePruned();
        }
        return before;
    }

    static String checkTag(String name) throws HotPatchRejected {
        if (name == null || name.trim().isEmpty()) throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "tag name is required");
        if (!name.equals(name.trim())) throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "tag has leading or trailing spaces");
        if (name.codePointCount(0, name.length()) > MAX_TAG_CHARS) throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "tag longer than " + MAX_TAG_CHARS + " characters");
        if (name.equals(FACTORY) || REV_ID.matcher(name).matches()) {
            throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "'" + name + "' would be read as a version id; pick another name");
        }
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            if (Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 || Character.getType(cp) == Character.FORMAT) {
                throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "tag has a control or invisible character");
            }
            i += Character.charCount(cp);
        }
        return name;
    }

    /** Keys whose content differs between two trees (added, changed or gone), sorted. */
    static List<String> diff(Map<String, String> from, Map<String, String> to) {
        Set<String> keys = new java.util.TreeSet<>(from.keySet());
        keys.addAll(to.keySet());
        List<String> out = new ArrayList<>();
        for (String k : keys) if (!java.util.Objects.equals(from.get(k), to.get(k))) out.add(k);
        return out;
    }

    // ------------------------------------------------------------------------------------------------ limits

    private void prune() throws Exception {
        Set<String> tagged = new HashSet<>(tags.values());
        // 1. Count: the oldest untagged revs beyond the limit (never the head).
        List<Rev> untagged = new ArrayList<>();
        for (Rev r : revs) if (!tagged.contains(r.revId) && !r.revId.equals(head)) untagged.add(r);
        int keepUntagged = maxUntagged - (head != null && !tagged.contains(head) ? 1 : 0);
        Set<String> drop = new HashSet<>();
        for (int n = 0; n < untagged.size() - Math.max(0, keepUntagged); n++) drop.add(untagged.get(n).revId);
        // 2. Bytes: then more of the oldest untagged, while the objects of what is left exceed the budget.
        Map<String, Long> sizes = objectSizes();
        for (Rev candidate : untagged) {
            if (live(drop, sizes) <= MAX_OBJECT_BYTES) break;
            drop.add(candidate.revId);
        }
        if (drop.isEmpty()) return;
        Map<String, String> parentOf = new LinkedHashMap<>();
        for (Rev r : revs) parentOf.put(r.revId, r.parentRevId);
        List<Rev> kept = new ArrayList<>();
        for (Rev r : revs) {
            if (drop.contains(r.revId)) continue;
            String p = r.parentRevId;
            while (p != null && drop.contains(p)) p = parentOf.get(p);
            if (p != null && !parentOf.containsKey(p)) p = null;
            r.parentRevId = p;
            kept.add(r);
        }
        revs.clear();
        revs.addAll(kept);
    }

    private void savePruned() throws Exception {
        try {
            prune();
            save();
        } catch (Exception failed) {
            // The on-disk index remains authoritative even if the failure was a directory fsync.
            revs.clear();
            tags.clear();
            revisionsByBuild.clear();
            head = null;
            nextSeq = 1;
            loaded = false;
            throw failed;
        }
        // A failed GC may leak space, never erase a file the durable index still references.
        try { collectGarbage(); }
        catch (IOException skipped) { System.err.println("liveui: history object cleanup deferred"); }
    }

    private long live(Set<String> drop, Map<String, Long> sizes) {
        Set<String> objects = new HashSet<>();
        for (Rev r : revs) if (!drop.contains(r.revId)) objects.addAll(r.tree.values());
        long total = 0;
        for (String sha : objects) total += sizes.getOrDefault(sha, 0L);
        return total;
    }

    private Map<String, Long> objectSizes() throws Exception {
        Map<String, Long> out = new TreeMap<>();
        File objects = checkedObjectsDir(false);
        if (!objects.isDirectory()) return out;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(objects.toPath())) {
            for (Path p : entries) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) out.put(p.getFileName().toString(), Files.size(p));
            }
        }
        return out;
    }

    /** Deletes objects no rev names (and stray temporary files). */
    private void collectGarbage() throws Exception {
        File objects = checkedObjectsDir(false);
        if (!objects.isDirectory()) return;
        Set<String> named = new HashSet<>();
        for (Rev r : revs) named.addAll(r.tree.values());
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(objects.toPath())) {
            for (Path p : entries) {
                if (!named.contains(p.getFileName().toString()) && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(p);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ storage

    private String writeObject(byte[] data) throws Exception {
        if (data.length > LiveUiWorkspace.MAX_FILE_BYTES) throw new HotPatchRejected("LIVE_UI_FILE_TOO_LARGE", data.length + " bytes");
        String sha = HotPatchSigner.sha256Hex(data);
        Path target = new File(checkedObjectsDir(true), sha).toPath();
        if (Files.isSymbolicLink(target)) throw new HotPatchRejected("LIVE_UI_SYMLINK", "object " + sha.substring(0, 12) + " is a symbolic link; refused");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            readObject(sha); // Never silently overwrite damaged historical bytes.
            return sha;
        }
        LiveUiWorkspace.writeFile(target, data, true, false);
        return sha;
    }

    /** {@link #dir} and its objects directory, refused when either is a symbolic link; created 0700 when asked. */
    private File checkedObjectsDir(boolean create) throws Exception {
        File objects = objectsDir();
        for (File f : new File[] {dir, objects}) {
            if (Files.isSymbolicLink(f.toPath())) throw new HotPatchRejected("LIVE_UI_SYMLINK", f + " is a symbolic link; refused");
            if (Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new HotPatchRejected("LIVE_UI_HISTORY_DAMAGED", f + " is not a directory");
            }
            if (create && !Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                HotPatchSigner.ensureDirectory(f.toPath());
                LiveUiWorkspace.ownerOnly(f.toPath(), true);
            }
        }
        return objects;
    }

    private void load() throws Exception {
        if (loaded) return;
        loaded = true;
        File index = indexFile();
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(index.toPath())) {
            throw new HotPatchRejected("LIVE_UI_SYMLINK", index + " (or its directory) is a symbolic link; refused");
        }
        if (!Files.isRegularFile(index.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        try {
            JSONObject json = new JSONObject(new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8));
            if (!SCHEMA.equals(json.optString("schema"))) throw new IOException("schema " + json.optString("schema"));
            JSONArray list = json.getJSONArray("revs");
            Set<String> ids = new HashSet<>();
            for (int n = 0; n < list.length(); n++) {
                Rev r = Rev.fromJson(list.getJSONObject(n));
                if (!ids.add(r.revId)) throw new IOException("duplicate " + r.revId);
                revs.add(r);
            }
            for (Rev r : revs) if (r.parentRevId != null && !ids.contains(r.parentRevId)) r.parentRevId = null;
            head = json.isNull("head") ? null : json.optString("head", null);
            if (head != null && !ids.contains(head)) head = null;
            nextSeq = Math.max(1, json.optLong("nextSeq", 1));
            for (Rev r : revs) nextSeq = Math.max(nextSeq, Long.parseLong(r.revId.substring(1)) + 1);
            JSONArray deployments = json.optJSONArray("deployments");
            for (int i = 0; deployments != null && i < deployments.length(); i++) {
                JSONObject d = deployments.getJSONObject(i);
                String rev = d.getString("revId");
                if (FACTORY.equals(rev) || ids.contains(rev)) bindBuild(d.getString("buildId"), rev);
            }
            JSONObject t = json.optJSONObject("tags");
            if (t != null) for (Iterator<String> it = t.keys(); it.hasNext(); ) {
                String name = it.next();
                String rev = t.getString(name);
                if (ids.contains(rev)) tags.put(name, rev);
            }
        } catch (Exception unreadable) {
            // Keep the damaged index for a human; versions are lost, the workspace and the live app are not.
            revs.clear();
            tags.clear();
            revisionsByBuild.clear();
            head = null;
            nextSeq = 1;
            File aside = new File(dir, "index.json.damaged-" + System.currentTimeMillis());
            Files.move(index.toPath(), aside.toPath(), StandardCopyOption.ATOMIC_MOVE);
            HotPatchSigner.syncDirectory(dir.toPath());
            System.err.println("liveui: history " + index + " unreadable (" + unreadable + "); kept as " + aside.getName() + ", starting fresh");
        }
    }

    private void save() throws Exception {
        checkedObjectsDir(true);
        JSONArray list = new JSONArray();
        for (Rev r : revs) list.put(r.toJson());
        JSONObject t = new JSONObject();
        for (Map.Entry<String, String> e : tags.entrySet()) t.put(e.getKey(), e.getValue());
        JSONArray deployments = new JSONArray();
        for (Map.Entry<String, String> e : revisionsByBuild.entrySet()) {
            deployments.put(new JSONObject().put("buildId", e.getKey()).put("revId", e.getValue()));
        }
        JSONObject json = new JSONObject().put("schema", SCHEMA).put("head", head == null ? JSONObject.NULL : head).put("nextSeq", nextSeq)
                .put("tags", t).put("revs", list).put("deployments", deployments);
        File index = indexFile();
        if (Files.isSymbolicLink(index.toPath())) throw new HotPatchRejected("LIVE_UI_SYMLINK", index + " is a symbolic link; refused");
        HotPatchSigner.writeAtomic(index, json.toString().getBytes(StandardCharsets.UTF_8));
        LiveUiWorkspace.ownerOnly(index.toPath(), false);
    }

    private static String clip(String text, int max) {
        String t = text == null ? "" : text.trim();
        return t.codePointCount(0, t.length()) <= max ? t : t.substring(0, t.offsetByCodePoints(0, max)) + "…";
    }
}
