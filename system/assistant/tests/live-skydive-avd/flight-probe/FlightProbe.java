package org.haipro.liveos.flightprobe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Xml;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.xmlpull.v1.XmlSerializer;

/** One read-only instrumentation session for two isolated foreground QA surfaces. */
public final class FlightProbe extends Instrumentation {
    private static final String SELF="org.haipro.liveos.flightprobe";
    private static final String JOURNEY="org.haipro.liveos.journey";
    private static final String HOME="org.agentos.agent";
    private static final int READY=0x46503130; // FP10
    private String socketName;
    private volatile LocalServerSocket listener;
    private volatile LocalSocket peer;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        socketName=args==null ? null : args.getString("channel");
        if (socketName==null || !socketName.matches("flightprobe[0-9a-f]{32}") ||
                !"emulator-5588".equals(args.getString("serial")) ||
                !"ranchu".equals(Build.HARDWARE) || "tokay".equals(Build.DEVICE)) {
            finish(Activity.RESULT_CANCELED,new Bundle());
            return;
        }
        start();
    }

    private boolean allowed() {
        Context c=getTargetContext();
        return SELF.equals(c.getPackageName()) && android.os.Process.myUid()<100000 &&
            "ranchu".equals(Build.HARDWARE) && !"tokay".equals(Build.DEVICE) &&
            Settings.Secure.getInt(c.getContentResolver(),"taku_onboarding_test_mode",0)==1;
    }

    @Override public void onStart() {
        int result=Activity.RESULT_CANCELED;
        FutureTask<Void> task=new FutureTask<>(() -> { runSession(); return null; });
        try {
            Thread worker=new Thread(task,"flight-qa-snapshot");
            worker.setDaemon(true);
            worker.start();
            task.get(240,TimeUnit.SECONDS);
            result=Activity.RESULT_OK;
        } catch (Exception ignored) {
            // No screenshots, action arguments, or exception details in the instrumentation output.
        } finally {
            task.cancel(true);
            try { if (peer!=null) peer.close(); } catch(Exception ignored) {}
            try { if (listener!=null) listener.close(); } catch(Exception ignored) {}
            finish(result,new Bundle());
        }
    }

    private void runSession() throws Exception {
        if(!allowed())return;
        UiAutomation auto=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        if(auto==null)return;
        AccessibilityServiceInfo info=auto.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS |
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        auto.setServiceInfo(info);
        listener=new LocalServerSocket(socketName);
        try (LocalSocket client=listener.accept()) {
            peer=client;
            listener.close();
            int uid=client.getPeerCredentials().getUid();
            if(uid!=0 && uid!=2000)return;
            client.setSoTimeout(4000);
            DataInputStream in=new DataInputStream(client.getInputStream());
            DataOutputStream out=new DataOutputStream(client.getOutputStream());
            byte[] expected=socketName.getBytes(StandardCharsets.US_ASCII);
            byte[] provided=new byte[expected.length];
            in.readFully(provided);
            if (!Arrays.equals(expected,provided) || !allowed())return;
            out.writeInt(READY);
            out.flush();
            client.setSoTimeout(90000);
            for (int calls=0;calls<512;calls++) {
                int command=in.read();
                if(command!=1 && command!=2)return; // includes shutdown byte and EOF
                if(!allowed())return;
                byte[] xml;
                try {
                    xml=new Snapshot(command==1 ? JOURNEY : HOME).capture(auto);
                } catch (Blocked blocked) {
                    out.writeInt(blocked.code);
                    out.flush();
                    continue;
                }
                if(!allowed())return;
                out.writeInt(xml.length);
                out.write(xml);
                out.flush();
            }
        }
    }

    private static final class Blocked extends Exception {
        final int code;
        Blocked(int code) {this.code=code;}
    }

    private static final class Snapshot {
        // Omit obvious non-demo identifiers rather than attempting partial masking.
        private static final Pattern PRIVATE=Pattern.compile(
            "(?i)(?:https?://|@|[0-9]{7}|[a-z\\d_-]{32}|验证码|密码|密钥|令牌|token|secret|password|bearer|otp)");
        private final String target;
        private final Rect frame=new Rect();
        private int windowId,visited;
        private final long expiry=SystemClock.elapsedRealtime()+3800;
        private final StringWriter text=new StringWriter();
        private final XmlSerializer xml=Xml.newSerializer();
        Snapshot(String target) {this.target=target;}

        private boolean blocked(AccessibilityNodeInfo n) {
            if(n==null || n.isPassword() || n.isEditable())return true;
            if(Build.VERSION.SDK_INT>=34 && n.isAccessibilityDataSensitive())return true;
            CharSequence type=n.getClassName();
            return type!=null && type.toString().endsWith("EditText");
        }
        private boolean owned(AccessibilityNodeInfo n) {
            return n.getPackageName()!=null && target.contentEquals(n.getPackageName());
        }

        byte[] capture(UiAutomation auto) throws Exception {
            // Do not wait for idleness. Clear stale node caches after transitions.
            if(Build.VERSION.SDK_INT>=34) auto.clearCache();
            AccessibilityNodeInfo root=auto.getRootInActiveWindow();
            if(root==null)throw new Blocked(-1);
            if(!owned(root))throw new Blocked(-2);
            if(blocked(root))throw new Blocked(-3);
            windowId=root.getWindowId();
            root.getBoundsInScreen(frame);
            if(windowId<0 || frame.left<0 || frame.top<0 || frame.isEmpty() ||
                    frame.right>8192 || frame.bottom>8192)throw new Blocked(-3);
            xml.setOutput(text);
            xml.startTag(null,"hierarchy");
            node(root,0,0);
            xml.endTag(null,"hierarchy");
            xml.flush();
            if(Build.VERSION.SDK_INT>=34) auto.clearCache();
            AccessibilityNodeInfo end=auto.getRootInActiveWindow();
            Rect finalFrame=new Rect();
            if(blocked(end) || !owned(end) || end.getWindowId()!=windowId)throw new Blocked(-4);
            end.getBoundsInScreen(finalFrame);
            if(!frame.equals(finalFrame))throw new Blocked(-4);
            byte[] result=text.toString().getBytes(StandardCharsets.UTF_8);
            if (result.length>196608 || SystemClock.elapsedRealtime()>expiry)throw new Blocked(-5);
            return result;
        }

        private void attr(String k,String v) throws Exception {xml.attribute(null,k,v);}
        private String label(CharSequence s) {
            if(s==null || s.length()>180)return "";
            String value=s.toString();
            return PRIVATE.matcher(value).find()?"":value.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]","");
        }

        private void node(AccessibilityNodeInfo n,int index,int depth) throws Exception {
            if(depth>36 || ++visited>384 || text.getBuffer().length()>180224 ||
                    SystemClock.elapsedRealtime()>expiry)throw new Blocked(-5);
            if(blocked(n) || n.getWindowId()!=windowId)return;
            if(n.getPackageName()!=null && n.getPackageName().length()>0 && !owned(n))return;
            Rect box=new Rect();
            n.getBoundsInScreen(box);
            boolean emit=owned(n) && n.isVisibleToUser() && box.intersect(frame) && !box.isEmpty();
            if(emit) {
                xml.startTag(null,"node");
                attr("index",Integer.toString(index));
                attr("package",target);
                attr("bounds","["+box.left+","+box.top+"]["+box.right+","+box.bottom+"]");
                String id=n.getViewIdResourceName();
                attr("resource-id",id!=null && id.length()<=180 &&
                        (id.startsWith(target+":id/")||id.startsWith("android:id/"))?id:"");
                attr("class",n.getClassName()==null?"":n.getClassName().toString());
                attr("text",label(n.getText()));
                attr("content-desc",label(n.getContentDescription()));
                attr("clickable",Boolean.toString(n.isClickable()));
                attr("enabled",Boolean.toString(n.isEnabled()));
                attr("selected",Boolean.toString(n.isSelected()));
                attr("scrollable",Boolean.toString(n.isScrollable()));
                attr("password","false");
                attr("editable","false");
            }
            int children=n.getChildCount();
            if(children>128)throw new Blocked(-5);
            for(int i=0;i<children;i++)node(n.getChild(i),i,depth+1);
            if(emit)xml.endTag(null,"node");
        }
    }
}
