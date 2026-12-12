// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Only local decisions belong in this file. No remote effects are performed inside a transaction.
 * A commit publishes its new root and idempotency receipt by one rename. A stale client cannot
 * replace a root, even if a previous undo brought back the very same set of definitions.
 */
final class LiveCapabilityStore {
    static final String SCHEMA = "haipro.live-root/1";
    static final String RECEIPT = "haipro.live-receipt/1";
    static final int MAX_RECEIPTS = 256;
    private static final int MAX_STATE = 2 * 1024 * 1024;
    final File directory;
    final EvolveObjects blobs;
    private final File head;
    private JSONObject state;

    LiveCapabilityStore(File directory) {
        this.directory = directory;
        head = new File(directory, "current.json");
        blobs = new EvolveObjects(new File(directory, "objects"));
    }

    interface Change {
        /** Mutate a private copy. Return only small non-sensitive receipt fields. */
        JSONObject apply(JSONObject next) throws Exception;
    }

    static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;
        Refusal(String code) { super(code); }
    }

    static void require(boolean condition, String code) throws Refusal {
        if (!condition) throw new Refusal(code);
    }

    static String key(JSONObject input, String field) throws Refusal {
        Object v = input.opt(field);
        require(v instanceof String && ((String) v).matches("[a-zA-Z0-9][a-zA-Z0-9:_.-]{0,127}"), "INVALID_" + field);
        return (String) v;
    }

    static JSONObject copy(JSONObject obj) throws Exception { return new JSONObject(obj.toString()); }

    private static String checksum(JSONObject s) throws Exception {
        JSONObject content = copy(s);
        content.remove("checksum");
        return EvolveObjects.sha256(EvolveObjects.canonical(content));
    }

    private JSONObject read() throws Exception {
        if (state != null) return state;
        if (!head.exists()) {
            state = new JSONObject().put("schema", SCHEMA).put("rootRev", "r0").put("seq", 0)
                    .put("active", new JSONObject()).put("bindings", new JSONObject())
                    .put("receipts", new JSONArray()).put("history", new JSONArray());
        } else {
            require(!Files.isSymbolicLink(head.toPath()) && head.isFile() && head.length() <= MAX_STATE, "STORE_DAMAGED");
            JSONObject disk;
            try { disk = new JSONObject(new String(Files.readAllBytes(head.toPath()), StandardCharsets.UTF_8)); }
            catch (org.json.JSONException bad) { throw new Refusal("STORE_DAMAGED"); }
            require(SCHEMA.equals(disk.optString("schema")), "BASE_INCOMPATIBLE");
            require(checksum(disk).equals(disk.optString("checksum")) && disk.optJSONObject("active") != null
                    && disk.optJSONObject("bindings") != null && disk.optJSONArray("receipts") != null
                    && disk.optJSONArray("history") != null, "STORE_DAMAGED");
            state = disk;
        }
        return state;
    }

    synchronized JSONObject snapshot() throws Exception { return copy(read()); }

    synchronized JSONObject find(String field, String id) throws Exception {
        require(field.equals("requestId") || field.equals("operationId"), "INVALID_ARGUMENT");
        JSONArray all = read().getJSONArray("receipts");
        for (int i = all.length() - 1; i >= 0; i--) {
            JSONObject item = all.getJSONObject(i);
            if (item.getString(field).equals(id)) return copy(item);
        }
        return null;
    }

    synchronized JSONObject replay(String method, JSONObject args) throws Exception {
        JSONObject old = find("requestId", key(args, "requestId"));
        if (old == null) return null;
        require(digest(method, args).equals(old.getString("intentHash")), "IDEMPOTENCY_CONFLICT");
        return old;
    }

    static String digest(String method, JSONObject args) {
        return EvolveObjects.sha256(method + "\n" + EvolveObjects.canonical(args));
    }

    synchronized JSONObject commit(String method, JSONObject args, Change change) throws Exception {
        JSONObject old = replay(method, args);
        if (old != null) return old;
        JSONObject before = read();
        require(before.getString("rootRev").equals(args.opt("expectedRootRev")), "REV_CONFLICT");
        JSONObject draft = copy(before);
        JSONObject detail = change.apply(draft);
        long seq = before.getLong("seq") + 1;
        String root = "r" + seq + "-" + UUID.randomUUID();
        JSONObject receipt = new JSONObject().put("schema", RECEIPT).put("operationId", "op-" + UUID.randomUUID())
                .put("requestId", args.getString("requestId")).put("intentHash", digest(method, args))
                .put("method", method).put("previousRootRev", before.getString("rootRev")).put("rootRev", root)
                .put("activation", "committed").put("route", "local").put("desired", root).put("effective", root)
                .put("lastHealthy", JSONObject.NULL).put("targets", new JSONArray())
                .put("acceptance", "not_applicable").put("detail", detail);
        draft.put("seq", seq).put("rootRev", root);
        JSONArray receipts = draft.getJSONArray("receipts");
        receipts.put(receipt);
        if (receipts.length() > MAX_RECEIPTS) receipts.remove(0);
        save(draft);
        return copy(receipt);
    }

    /** A damaged optional extension must never block recovery of the original system. */
    synchronized void rescue() throws Exception {
        try {
            JSONObject current = read();
            if (current.getJSONObject("active").length()==0 && current.getJSONObject("bindings").length()==0) return;
            JSONObject req = new JSONObject().put("requestId","rescue-"+UUID.randomUUID()).put("expectedRootRev", current.get("rootRev"));
            commit("rescue",req,next->{
                next.put("active",new JSONObject()).put("bindings",new JSONObject());
                return new JSONObject().put("clean",true);
            });
        } catch (Refusal bad) {
            if (!"STORE_DAMAGED".equals(bad.getMessage()) && !"BASE_INCOMPATIBLE".equals(bad.getMessage())) throw bad;
            Files.move(head.toPath(), new File(directory,"damaged-"+UUID.randomUUID()+".json").toPath());
            state=null;
        }
    }

    private void save(JSONObject draft) throws Exception {
        draft.put("checksum", checksum(draft));
        byte[] data = draft.toString().getBytes(StandardCharsets.UTF_8);
        require(data.length <= MAX_STATE, "STORE_FULL");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) throw new IOException("STORE_UNAVAILABLE");
        require(!Files.isSymbolicLink(directory.toPath()), "STORE_UNAVAILABLE");
        EvolveObjects.writeAtomic(head, data);
        // After a successful rename a failed directory sync is an ambiguous commit. Invalidate
        // memory before reporting, so a retry must consult the receipt on disk.
        state = null;
        try (FileChannel dir = FileChannel.open(directory.toPath(), StandardOpenOption.READ)) { dir.force(true); }
        state = draft;
    }
}
