// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** One advisory choice per carrier turn. File authority, explicit selections and admission stay with the broker. */
final class BrokerSkillHint {
    static final String TARGET = "agy.skillHint";
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern UUID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");

    interface Catalog { JSONArray refresh() throws Exception; }
    interface Selection { JSONArray selected(String thread) throws Exception; }
    interface Program { JSONObject invoke(String target, JSONObject facts) throws Exception; }

    static final BrokerSkillHint LIVE = new BrokerSkillHint(AgentSkills.HOME, AgentSkills::refreshFromFiles,
            AgentSkills::selected, BrokerProgramClient::invoke, ThreadActivity::mainThread);
    private final File home;
    private final Catalog catalog;
    private final Selection selection;
    private final Program program;
    private final Supplier<String> mainThread;

    BrokerSkillHint(File home, Catalog catalog, Selection selection, Program program, Supplier<String> mainThread) {
        this.home = home;
        this.catalog = catalog;
        this.selection = selection;
        this.program = program;
        this.mainThread = mainThread;
    }

    // ComposerState.reserveSubmission → PanelNativeServices.publish → TaskRequests.appendOptions.
    // A main-thread ID alone also matches wakes, sessions/send and memory jobs. Only the composer
    // supplies this receipt. The hub's last reported main thread is distinct from its wake target.
    private boolean admitted(String thread, JSONObject request) {
        return mainThread != null && thread != null && thread.equals(request.opt("conversationId")) && UUID.matcher(thread).matches()
                && request.opt("composerRequestId") instanceof String id && UUID.matcher(id).matches()
                && !request.has("kind") && !request.has("eventWake") && !request.has("sessionSend")
                && !request.has("background") && !request.has("botTrigger") && !request.has("panelUpdate")
                && !request.has("memoryNudge") && !request.has("memoryId") && !request.has("pollSendIntentId")
                && !request.has("diningRideKey") && !request.has("diningBookingKey") && thread.equals(mainThread.get());
    }

    /** Snapshot by value. Neither a returned path nor a duplicate skill name can select a file. */
    private Map<String, String> candidates(JSONArray rows) {
        Map<String, String> skills = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !(row.opt("name") instanceof String)) continue;
            String name = row.optString("name");
            if (!NAME.matcher(name).matches()) continue;
            if (!names.add(name)) { skills.remove(name); continue; }
            if (!Boolean.TRUE.equals(row.opt("enabled")) || !Boolean.TRUE.equals(row.opt("nativeRecognized"))) continue;
            File body = file(name);
            if (!body.getPath().equals(row.opt("path")) || !local(body)) continue;
            String digest = row.optString("bodySha256");
            if (SHA256.matcher(digest).matches()) skills.put(name, digest);
        }
        return skills;
    }

    private File file(String name) { return new File(new File(home, name), "SKILL.md"); }

    private static boolean local(File body) {
        try { return body.isFile() && body.equals(body.getCanonicalFile()); }
        catch (java.io.IOException unavailable) { return false; }
    }

    // SkillIndex.merge can retain a row from before an external file edit. Check the actual body as well.
    private boolean owned(String name, Map<String, String> skills) {
        if (name == null || !skills.containsKey(name)) return false;
        File body = file(name);
        try {
            if (!local(body)) return false;
            String text = TaskBroker.read(body);
            return skills.get(name).equals(HarnessStore.hash(text)) && name.equals(AgentSkills.metadata(text).opt("name"));
        } catch (Exception unavailable) { return false; }
    }

    private static JSONObject receipt(String origin, String revision, String name) throws Exception {
        return new JSONObject().put("origin", origin).put("revision", revision == null ? JSONObject.NULL : revision)
                .put("skill", name == null ? JSONObject.NULL : name);
    }

    private static JSONObject explicit(JSONArray content, JSONArray selected) throws Exception {
        for (int i = 0; i < selected.length(); i++) {
            JSONObject skill = selected.getJSONObject(i);
            content.put(new JSONObject().put("type", "skill").put("name", skill.getString("name")).put("path", skill.getString("path")));
        }
        return receipt("selected", null, null);
    }

    private JSONObject hint(JSONArray content, String revision, String name) throws Exception {
        if (name != null) content.put(new JSONObject().put("type", "skillHint").put("name", name).put("path", file(name).getPath()));
        return receipt(revision == null ? "builtin" : "program", revision, name);
    }

    /** No catalog or session lock spans the call. The resulting block, not a live pointer, goes into ACP. */
    JSONObject append(JSONArray content, File directory, String thread, JSONObject request) throws Exception {
        String prompt = request.getString("prompt");
        File cancel = new File(directory, "cancel");
        if (cancel.exists()) return receipt("cancelled", null, null);
        JSONArray rows = null;
        try { rows = catalog.refresh(); } catch (Exception unavailable) { /* Retain any explicit selection. */ }
        JSONArray selected = selection.selected(thread);
        if (cancel.exists()) return receipt("cancelled", null, null);
        if (selected.length() > 0) return explicit(content, selected);
        if (rows == null) return receipt("unavailable", null, null);
        Map<String, String> before = candidates(rows);
        String builtin = SkillIndex.suggest(prompt);
        if (!owned(builtin, before)) builtin = null;
        if (before.isEmpty() || before.size() > 128 || !admitted(thread, request) || prompt.length() > 4096
                || prompt.getBytes(StandardCharsets.UTF_8).length > 4096 || !StandardCharsets.UTF_8.newEncoder().canEncode(prompt))
            return hint(content, null, builtin);

        JSONObject response = null;
        try {
            response = program.invoke(TARGET, new JSONObject().put("prompt", prompt)
                    .put("skills", new JSONArray(before.keySet())).put("builtin", builtin == null ? JSONObject.NULL : builtin));
        } catch (Exception unavailable) { /* The built-in decision remains available. */ }
        if (cancel.exists()) return receipt("cancelled", null, null);
        // Even a timeout can race with revocation of the built-in hint. Recheck before using any file.
        Map<String, String> after = null;
        if (response != null || builtin != null) {
            try { after = candidates(catalog.refresh()); }
            catch (Exception unavailable) { /* Only an explicit selection can still win. */ }
        }
        selected = selection.selected(thread);
        if (cancel.exists()) return receipt("cancelled", null, null);
        if (selected.length() > 0) return explicit(content, selected);
        if (response == null && builtin == null) return hint(content, null, null);
        if (after == null) return receipt("unavailable", null, null);
        if (!owned(builtin, after) || !before.get(builtin).equals(after.get(builtin))) builtin = null;
        if (response == null || !admitted(thread, request)) return hint(content, null, builtin);
        JSONObject output = response.optJSONObject("output");
        String revision = response.optString("revision");
        if (before.equals(after) && response.opt("revision") instanceof String && SHA256.matcher(revision).matches()
                && output != null && output.length() == 1 && output.has("skill")) {
            Object choice = output.opt("skill");
            if (choice == JSONObject.NULL) return hint(content, revision, null);
            if (choice instanceof String && owned((String) choice, after)) return hint(content, revision, (String) choice);
        }
        return hint(content, null, builtin);
    }
}
