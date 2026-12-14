// SPDX-License-Identifier: Apache-2.0
package org.agentos.live;

import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import kotlin.Unit;
import org.agentos.agent.bridge.regions.RegionSlots;
import org.json.JSONObject;

/** A single writer owns verified method versions. Readers capture one snapshot outside that lock.
 * Called only from a trusted owner after its caller has been authenticated. No network or dex input.
 */
public final class SignedMethods {
    private final File root;
    private final String build;
    private final Map<String,String[]> catalog = new HashMap<>();
    private final Map<String,Entry> entries = new HashMap<>();
    private volatile MethodRuntime.Snapshot head = new MethodRuntime.Snapshot(new HashMap<>());

    private final class Entry {
        final String id;
        final File dir;
        final RegionSlots slots;
        RegionSlots.Candidate active;
        MethodRuntime.Body body;
        String epoch;
        int rejected;

        Entry(String id) throws Exception {
            this.id = id;
            dir = new File(root, digest(id));
            slots = new RegionSlots(new File(dir, "slots"));
            restore();
        }

        String base() { return active.getBuildId(); }
        AtomicFile inverse(String revision) { return new AtomicFile(new File(dir,"undo-" + revision)); }
        MethodRuntime.Body decode(String raw, String revision) throws Exception {
            if (raw == null) return null;
            JSONObject record = new JSONObject(raw);
            require(build.equals(record.getString("build")) && id.equals(record.getString("owner"))
                    && "liveos.numeric/1".equals(record.getString("schema")), "OWNER_MISMATCH");
            String text = record.getString("expression");
            return text.isEmpty() ? null : new MethodRuntime.Body(id,revision,text,catalog.get(id));
        }
        RegionSlots.Candidate launch(boolean promote) {
            // The watchdog can run on its own thread. Never acquire a service lock in its callback.
            return promote ? slots.launch(reason -> Unit.INSTANCE) : slots.start(reason -> Unit.INSTANCE);
        }
        void restore() throws Exception {
            RegionSlots.Candidate recovered = launch(false);
            MethodRuntime.Body restored = decode(recovered.getProgram(), recovered.getBuildId());
            require(recovered.isCurrent() && !recovered.getTrial(), "RECOVERY_REQUIRED");
            active = recovered;
            body = restored;
            epoch = UUID.randomUUID().toString();
        }
    }

    public SignedMethods(File root, String build, Map<String,String[]> symbols) throws Exception {
        this.root = root.getCanonicalFile();
        require(build.matches("[0-9a-f]{64}"),"INVALID_BUILD");
        this.build = build;
        for (Map.Entry<String,String[]> e : symbols.entrySet()) catalog.put(e.getKey(),e.getValue().clone());
        for (String id : catalog.keySet()) {
            File dir = new File(this.root, digest(id));
            if (dir.isDirectory()) entries.put(id,new Entry(id));
        }
        head = snapshot(null,null);
    }

    private static void require(boolean ok, String error) {
        if (!ok) throw new IllegalStateException(error);
    }
    private static String digest(String text) throws Exception {
        byte[] d=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : d) hex.append(Integer.toHexString((b & 255) + 256).substring(1));
        return hex.toString();
    }
    private Entry entry(String id) throws Exception {
        require(catalog.containsKey(id),"UNKNOWN_METHOD");
        Entry result=entries.get(id);
        if(result==null){result=new Entry(id);entries.put(id,result);}
        return result;
    }
    private MethodRuntime.Snapshot snapshot(String id, MethodRuntime.Body candidate) {
        Map<String, MethodRuntime.Body> bodies = new HashMap<>();
        for (Entry entry : entries.values()) {
            if (!entry.id.equals(id) && entry.body!=null) bodies.put(entry.id,entry.body);
        }
        if (candidate!=null) bodies.put(id,candidate);
        return new MethodRuntime.Snapshot(bodies);
    }
    public synchronized JSONObject status(String id) throws Exception {
        Entry entry=entry(id);
        return new JSONObject().put("id",id).put("head",entry.base()).put("epoch",entry.epoch)
            .put("active",entry.body!=null).put("rejected",entry.rejected).put("build",build)
            .put("expression",entry.active.getProgram()==null ? "" :
                new JSONObject(entry.active.getProgram()).getString("expression"));
    }

    /** Only a pure observation may be used for a canary. Real application data is owned separately. */
    public synchronized JSONObject publish(String id,String base,String epoch,String expression,
            boolean undo,MethodRuntime.Reader<? extends Number> check) throws Exception {
        Entry e=entry(id);
        require(e.base().equals(base)&&e.epoch.equals(epoch),"STALE_VERSION");
        String record;
        if(undo){
            AtomicFile file=e.inverse(base);
            require(file.getBaseFile().isFile(),"NOTHING_TO_UNDO");
            JSONObject proof=new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            record=e.slots.predecessor$taku_agent_bridge_release(base,proof);
        } else {
            require(expression!=null&&!expression.trim().isEmpty(),"EMPTY_PROGRAM");
            record=null;
        }
        if(record==null) record = new JSONObject().put("schema","liveos.numeric/1").put("build",build)
            .put("owner",id).put("expression",undo?"":expression).toString();
        String version=digest(record);
        require(!version.equals(base),"SAME_VERSION");
        MethodRuntime.Body next=e.decode(record,version);
        JSONObject checkpoint=e.slots.checkpoint$taku_agent_bridge_release(version);
        String staged=e.slots.stage(record);
        RegionSlots.Candidate trial=null;
        try {
            require(staged.equals(version)&&record.equals(e.slots.prepared(version)),"CONTENT_MISMATCH");
            MethodRuntime.Snapshot candidate=snapshot(id,next);
            MethodRuntime.Result<? extends Number> result=candidate.read(check);
            if (next!=null) require(version.equals(result.used.get(id)),"CANARY_MISSED");
            require(Double.isFinite(result.value.doubleValue()),"NON_FINITE_CANARY");
            AtomicFile file=e.inverse(version);
            FileOutputStream out=file.startWrite();
            try {
                out.write(checkpoint.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (Exception ex) {
                file.failWrite(out);
                throw ex;
            }
            trial=e.launch(true);
            require(trial.getTrial() && version.equals(trial.getBuildId()) && record.equals(trial.getProgram())
                    && trial.commit(),"TRIAL_NOT_COMMITTED");
            e.active=trial;
            e.body=next;
            e.epoch=UUID.randomUUID().toString();
            head=candidate;
            return status(id).put("canary",result.value).put("used",new JSONObject(result.used));
        } catch (Exception failure) {
            if(trial==null)e.slots.abandon(staged);
            else {
                if (trial.isCurrent()) trial.reject("method-trial-failed");
                e.restore();
                head=snapshot(null,null);
            }
            throw failure;
        }
    }

    /** Never re-run a caller on fault. Publish the prior generation for the next read. */
    public <T> MethodRuntime.Result<T> read(MethodRuntime.Reader<T> call) throws Exception {
        MethodRuntime.Snapshot generation=head;
        try { return generation.read(call); }
        catch (MethodRuntime.Fault failure) {
            synchronized(this) {
                Entry e=entries.get(failure.target);
                if(e!=null && e.body!=null && generation==head && e.base().equals(failure.revision)){
                    require(e.active.reject("method-evaluation-failed"),"FAILED_TO_REJECT");
                    e.rejected++;
                    e.restore();
                    head=snapshot(null,null);
                }
            }
            throw failure;
        }
    }
}
