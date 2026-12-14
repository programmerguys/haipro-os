// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONArray;

/**
 * Evaluate the signed JS in TakuAgent's existing isolated systemcode runtime.
 * The display only accepts a bounded millisecond value and a revision. The platform
 * content client supplies the actual process identity; never claim another UID's package.
 */
final class FrameProgram implements FrameCadence.Owner {
    static final String TARGET = "service.displayCadence";
    private static final String AUTHORITY = "org.agentos.agent.systemcode";
    private final Context context;
    FrameProgram(Context context) { this.context = context; }

    @Override public FrameCadence.Decision evaluate(boolean viewing, int encodedBytes) throws Exception {
        PackageManager pm=context.getPackageManager();
        ProviderInfo provider=pm.resolveContentProvider(AUTHORITY,PackageManager.MATCH_SYSTEM_ONLY);
        if (provider==null || !"org.agentos.agent".equals(provider.packageName)
                || (provider.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM)==0
                || pm.checkSignatures("android",provider.packageName)!=PackageManager.SIGNATURE_MATCH)
            throw new IOException("UNTRUSTED_OWNER");
        JSONObject facts=new JSONObject().put("viewing",viewing).put("frameBytes",encodedBytes);
        JSONObject args=new JSONObject().put("target",TARGET).put("name","sample").put("data",facts);
        JSONObject result=call("invoke",args);
        FrameCadence.Decision decision=parse(result);
        // An edit or rollback during evaluation must not install a stale response.
        JSONObject current=call("status",new JSONObject().put("target",TARGET));
        if (!TARGET.equals(current.getString("target")) || !current.getBoolean("active")
                || !current.getBoolean("ready") || !decision.revision().equals(current.getString("revision"))
                || current.getInt("process")!=result.getInt("process"))
            throw new IOException("STALE_REVISION");
        return decision;
    }

    static FrameCadence.Decision parse(JSONObject result) throws Exception {
        JSONArray steps=result.getJSONArray("steps");
        if (steps.length()!=1 || result.getJSONArray("routes").length()!=0)
            throw new IOException("BAD_ROUTE");
        JSONObject step=steps.getJSONObject(0);
        JSONObject output=step.getJSONObject("output");
        Object view=output.opt("view");
        if (!TARGET.equals(step.getString("target")) || !"sample".equals(step.getString("name"))
                || !(view instanceof String) || !((String)view).matches("[1-9][0-9]{1,2}"))
            throw new IOException("INVALID_DECISION");
        return new FrameCadence.Decision(step.getString("revision"),Integer.parseInt((String)view));
    }

    private JSONObject call(String method,JSONObject args) throws Exception {
        // No shell, no script or caller-supplied arguments, and no inherited classpath.
        ProcessBuilder pb=new ProcessBuilder("/system/bin/content","call","--user","0","--uri",
            "content://"+AUTHORITY,"--method",method,"--arg",args.toString());
        pb.environment().remove("CLASSPATH");
        pb.redirectErrorStream(true);
        Process child=pb.start();
        try {
            child.getOutputStream().close();
            if (!child.waitFor(1300,TimeUnit.MILLISECONDS) || child.exitValue()!=0)
                throw new IOException("NO_OWNER");
            try (var input=child.getInputStream()) {
                byte[] bytes=input.readNBytes(8193);
                if (bytes.length>8192) throw new IOException("REPLY_LIMIT");
                String raw=new String(bytes,StandardCharsets.UTF_8).trim();
                String start="Result: Bundle[{result=";
                if (!raw.startsWith(start)||!raw.endsWith("}]")) throw new IOException("BAD_REPLY");
                JSONObject body=new JSONObject(raw.substring(start.length(),raw.length()-2));
                if (!body.getBoolean("ok")) throw new IOException("NOT_AVAILABLE");
                return body.getJSONObject("result");
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.getInputStream().close();
        }
    }
}
