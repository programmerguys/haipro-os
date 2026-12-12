// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;

/** Bind only records the owner's Fusion feed actually exposes. Never guess a turn from a title
 * or substitute a summary for full output. Probe and event-proposal entries are not task runs. */
final class LiveCapabilitySources {
    interface Feed { JSONArray tasks() throws Exception; }
    private final File tasks;
    private final Feed feed;
    LiveCapabilitySources(File tasks, Feed feed) { this.tasks=tasks; this.feed=feed; }

    static LiveCapabilitySources device(File haipro) {
        return new LiveCapabilitySources(new File(haipro.getParentFile(),"tasks"),
                ()->LiveOsFamilies.dispatch("fusion/task/list",new JSONObject(),null).getJSONArray("tasks"));
    }

    private static String read(File dir,String name,int limit) throws IOException {
        File f=new File(dir,name);
        if(Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(f.toPath()) || !f.isFile() || f.length()>limit)
            throw new IOException("SOURCE_UNAVAILABLE");
        try (java.io.InputStream in = Files.newInputStream(f.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS);
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            byte[] part=new byte[8192];
            for(int n;(n=in.read(part))!=-1;){
                if(bytes.size()+n>limit) throw new IOException("RESULT_TOO_LARGE");
                bytes.write(part,0,n);
            }
            return bytes.toString(StandardCharsets.UTF_8.name());
        }
    }

    private JSONObject physical(String id,String thread) throws Exception {
        if(!id.matches("[0-9]{1,19}") || thread.isEmpty()) return null;
        File dir=new File(tasks,id);
        try {
            JSONObject runtime=new JSONObject(read(dir,"runtime-info.json",128*1024));
            if(!id.equals(runtime.opt("taskId")) || !thread.equals(runtime.opt("threadId")) ||
                    !(runtime.opt("turnId") instanceof String) || runtime.getString("turnId").isEmpty()) return null;
            return runtime;
        } catch(IOException | org.json.JSONException unavailable){return null;}
    }

    static String runKey(JSONObject runtime) throws Exception {
        return "run-"+EvolveObjects.sha256(EvolveObjects.canonical(new JSONArray().put(runtime.optString("runtime"))
                .put(runtime.getString("threadId")).put(runtime.getString("turnId"))));
    }

    private JSONObject task(JSONObject row) throws Exception {
        String id=row.getString("id");
        String source=row.getString("source");
        boolean phone=source.equals("task");
        if(!phone && !source.equals("delegate")) return null;
        String node=phone?"phone":row.getJSONObject("origin").optString("node","");
        String thread=row.isNull("threadId")?"":row.getString("threadId");
        JSONObject info=phone?physical(id,thread):null;
        String ref="t-"+EvolveObjects.sha256(EvolveObjects.canonical(new JSONArray().put(0).put(source).put(node).put(id)));
        JSONObject out=new JSONObject().put("objectRef",ref).put("type","task").put("source",phone?"phone":"delegate")
                .put("brokerTaskId",id).put("nodeId",node).put("threadId",thread).put("title",row.optString("title"))
                .put("state",row.getString("state")).put("startedAt",row.optLong("startedAt"))
                .put("updatedAt",row.optLong("updatedAt")).put("progress",row.opt("progress"))
                .put("coverage",phone?"unverified":"summary_only");
        if(info==null) return out.put("runRef",JSONObject.NULL);
        out.put("runRef",runKey(info)).put("turnId",info.getString("turnId"))
                .put("carrierTaskId",info.optString("carrierTaskId",id));
        return out;
    }

    JSONArray list() throws Exception {
        JSONArray rows=feed.tasks(), out=new JSONArray();
        for(int i=0;i<rows.length();i++) {
            JSONObject item=task(rows.getJSONObject(i));
            if(item!=null)out.put(item);
        }
        return out;
    }

    static JSONObject resolve(JSONArray rows,JSONObject filter) throws Exception {
        LiveCapabilityActions.only(filter,"objectRef","source","brokerTaskId","threadId","turnId","nodeId","runRef");
        require(filter.has("objectRef") || filter.has("brokerTaskId") || filter.has("threadId"),"INVALID_ARGUMENT");
        JSONObject found=null;
        for(int i=0;i<rows.length();i++) {
            JSONObject row=rows.getJSONObject(i);
            boolean matches=true;
            for(var it=filter.keys();it.hasNext();){
                String k=it.next();
                require(filter.get(k) instanceof String && !filter.getString(k).isEmpty(),"INVALID_ARGUMENT");
                if(!filter.get(k).equals(row.opt(k)))matches=false;
            }
            if(matches){
                require(found==null,"OBJECT_AMBIGUOUS");
                found=row;
            }
        }
        require(found!=null,"SOURCE_UNAVAILABLE");
        return found;
    }

    /** Re-resolve every access; a handle never authorizes reading a retained file. */
    String fullText(JSONObject row) throws Exception {
        String id=row.getString("brokerTaskId");
        require("phone".equals(row.opt("source")) && "done".equals(row.opt("state")), "RESULT_INCOMPLETE");
        JSONObject info=physical(id,row.getString("threadId"));
        require(info!=null && runKey(info).equals(row.opt("runRef")),"STALE_TARGET");
        File dir=new File(tasks,id);
        try {
            JSONObject req=new JSONObject(read(dir,"request.json",2*1024*1024));
            require(id.equals(req.opt("id")) && row.getString("threadId").equals(req.opt("conversationId")), "STALE_TARGET");
            require("completed".equals(read(dir,"done",128).trim()),"RESULT_INCOMPLETE");
            String text=read(dir,"result.txt",512*1024);
            require(!text.trim().isEmpty(),"RESULT_INCOMPLETE");
            JSONObject after=physical(id,row.getString("threadId"));
            require(after!=null && runKey(after).equals(row.opt("runRef")),"STALE_TARGET");
            return text;
        } catch (IOException | org.json.JSONException unavailable) {
            throw new Refusal(dir.exists()?"RESULT_INCOMPLETE":"SOURCE_EXPIRED");
        }
    }
}
