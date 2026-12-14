// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Process;
import android.system.Os;
import android.system.StructStat;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Test-only app_process entry on a fresh disposable AVD. Reads one {prompt,selected?} per line.
 * Real turn preparation, local RPC, ACP blocks and event relay. The catalog comes from the supplied
 * Assistant APK and selection from the test line. No running model, native socket or chat history.
 */
public final class BrokerTurnProbe {
    private static final Path TMP = new File("/data/local/tmp").toPath();
    private static final Path APK = TMP.resolve("liveos-broker-skills.apk");

    private static void require(boolean ok, String code) throws IOException {
        if (!ok) throw new IOException(code);
    }

    private static void guard(String[] args) throws Exception {
        require(args.length == 1 && "--disposable-avd".equals(args[0]) && Process.myUid() == 0
                && "1".equals(TaskBroker.command("/system/bin/getprop", "ro.kernel.qemu").trim())
                && "ranchu".equals(TaskBroker.command("/system/bin/getprop", "ro.hardware").trim()), "AVD_ONLY");
        require(TMP.equals(TMP.toRealPath()) && Files.notExists(TaskBroker.ROOT.toPath(), LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(AgentSkills.HOME.toPath(), LinkOption.NOFOLLOW_LINKS), "EXPECT_EMPTY_BROKER");
        StructStat stat = Os.lstat(APK.toString());
        require(Files.isRegularFile(APK, LinkOption.NOFOLLOW_LINKS) && stat.st_uid == 0
                && (stat.st_mode & 0222) == 0, "EXPECT_READ_ONLY_APK");
    }

    private static void extractSkills(Path home) throws Exception {
        try (ZipFile zip = new ZipFile(APK.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().matches("assets/skills/[a-z0-9][a-z0-9-]{0,63}/SKILL[.]md")) continue;
                require(entry.getSize() > 0 && entry.getSize() <= 262144, "BAD_SKILL_SIZE");
                Path dir = Files.createDirectory(home.resolve(entry.getName().split("/")[2]));
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, dir.resolve("SKILL.md"));
                }
            }
        }
        require(SkillIndex.scan(home.toFile()).length() > 0, "NO_SKILLS");
    }

    private static JSONArray selected(File home, String name) throws Exception {
        if (name == null) return new JSONArray();
        JSONArray rows = SkillIndex.scan(home);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (name.equals(row.getString("name"))) return new JSONArray().put(row);
        }
        throw new IOException("UNKNOWN_SELECTION");
    }

    private static JSONObject prepare(File directory, File home, String thread, JSONObject line) throws Exception {
        require(line.opt("prompt") instanceof String && !line.getString("prompt").isBlank()
                && (line.isNull("selected") || line.opt("selected") instanceof String), "BAD_INPUT");
        String selection = line.isNull("selected") ? null : line.getString("selected");
        BrokerSkillHint hints = new BrokerSkillHint(home, () -> SkillIndex.scan(home),
                ignored -> selected(home, selection), BrokerProgramClient::invoke,
                () -> line.optBoolean("other") ? "" : thread);
        JSONObject request = new JSONObject().put("prompt", line.getString("prompt")).put("conversationId", thread)
                .put("composerRequestId", UUID.randomUUID().toString());
        if (line.optBoolean("wake")) request.put("eventWake", new JSONObject());
        AgyAcpChat.PreparedInput input = AgyAcpChat.input(directory, request, thread, hints);
        JSONArray blocks = AgyAcpPrompt.blocks(input.content, false, AgyAcpPrompt.DISK);
        require(blocks.length() == input.content.length() && blocks.length() >= 1 && blocks.length() <= 2
                && line.getString("prompt").equals(blocks.getJSONObject(0).getString("text")), "PROMPT_CHANGED");
        JSONObject result = new JSONObject(input.hint.toString())
                .put("promptSkill", JSONObject.NULL).put("selected", JSONObject.NULL)
                .put("blocksSha256", HarnessStore.hash(HarnessStore.canonical(blocks)));
        if (blocks.length() == 2) {
            JSONObject item = input.content.getJSONObject(1);
            String name = item.getString("name");
            String text = blocks.getJSONObject(1).getString("text");
            require(text.contains(name) && text.contains(item.getString("path")), "MISSING_SKILL_POINTER");
            require((selection == null && "skillHint".equals(item.getString("type")) && name.equals(result.opt("skill")))
                    || (name.equals(selection) && "skill".equals(item.getString("type"))
                    && "selected".equals(result.getString("origin")) && result.isNull("skill")), "RECEIPT_MISMATCH");
            result.put("promptSkill", name);
            if (selection != null) result.put("selected", name);
        } else require(selection == null && result.isNull("skill"), "MISSING_SKILL");
        return result;
    }

    public static void main(String[] args) throws Exception {
        guard(args);
        Path root = Files.createTempDirectory(TMP, "liveos-broker-turn-");
        try {
            Path home = Files.createDirectory(root.resolve("skills"));
            extractSkills(home);
            String thread = UUID.randomUUID().toString();
            SessionEvents events = new SessionEvents();
            try (SessionEvents.Subscription sub = events.subscribe(thread, new JSONObject(), "", -1);
                 BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                JSONObject initial = new JSONObject(sub.next(1000));
                require("session/snapshot".equals(initial.getString("method")) && initial.getLong("seq") == 0, "NO_SNAPSHOT");
                String epoch = initial.getString("brokerEpoch");
                long sequence = 0;
                for (String line; (line = stdin.readLine()) != null; ) {
                    JSONObject prepared = prepare(root.toFile(), home.toFile(), thread, new JSONObject(line));
                    events.publish(thread, "probe/prepared", prepared);
                    JSONObject event = new JSONObject(sub.next(1000));
                    require(epoch.equals(event.getString("brokerEpoch")) && thread.equals(event.getString("threadId"))
                            && "probe/prepared".equals(event.getString("method")) && ++sequence == event.getLong("seq")
                            && HarnessStore.canonical(prepared).equals(HarnessStore.canonical(event.getJSONObject("params"))),
                            "STREAM_INTERRUPTED");
                    System.out.println(event.getJSONObject("params").put("ok", true).put("pid", Process.myPid())
                            .put("epoch", epoch).put("seq", sequence));
                    System.out.flush();
                }
            }
        } finally {
            SkillUninstall.deleteTree(root);
        }
    }
}
