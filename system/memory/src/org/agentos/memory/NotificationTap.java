package org.agentos.memory;

import android.app.Notification;
import android.os.*;
import android.service.notification.*;
import java.util.concurrent.*;

/**
 * Reads notifications from user-selected apps through the platform notification listener (requires the user's
 * notification-access grant). Title and text only; ongoing, foreground-service, group-summary, secret and
 * one-time-code notifications are skipped. Nothing is posted, dismissed or acted on.
 */
public final class NotificationTap extends NotificationListenerService {
 final ExecutorService io=Executors.newSingleThreadExecutor();
 @Override public void onNotificationPosted(StatusBarNotification sbn){
  try{
   String pkg=sbn.getPackageName();
   if(pkg==null||!getSystemService(UserManager.class).isUserUnlocked())return;
   Notification n=sbn.getNotification();
   if(sbn.isOngoing()||(n.flags&(Notification.FLAG_FOREGROUND_SERVICE|Notification.FLAG_GROUP_SUMMARY))!=0||n.visibility==Notification.VISIBILITY_SECRET)return;
   Bundle x=n.extras;if(x==null)return;
   CharSequence title=x.getCharSequence(Notification.EXTRA_TITLE),text=x.getCharSequence(Notification.EXTRA_BIG_TEXT);if(text==null)text=x.getCharSequence(Notification.EXTRA_TEXT);
   String t=title==null?"":title.toString().trim(),b=text==null?"":text.toString().trim();
   String body=(t.isEmpty()?"":t+"\n")+b;
   if(Privacy.SECRET.matcher(body).find())return;
   publishEvent(sbn,n,x,pkg,t,b);
   MemoryStore store=MemoryStore.get(this);
   if(b.isEmpty()||!store.observing(pkg)||pkg.equals(getPackageName())||pkg.equals("org.agentos.assistant"))return;
   long generation=store.prefs.getLong("generation",0);String label=t.isEmpty()?pkg:t;
   io.execute(()->{try{store.ingest(pkg,"notification",label,body,generation);}catch(Exception e){store.failed("Notification",e);}});
  }catch(Exception e){try{MemoryStore.get(this).failed("Notification",e);}catch(Exception ignored){}}
 }
 /**
  * The `notification` proactive event source: every app's notification (same skips as above), except Taku's own
  * packages, whose notifications an event-woken agent may itself have caused. The task service clips the text, keys the
  * event by package and deduplicates reposts; only bindings the user created receive it.
  */
 void publishEvent(StatusBarNotification sbn,Notification n,Bundle x,String pkg,String title,String text){
  if(pkg.startsWith("org.agentos.")||pkg.startsWith("org.taku.")||title.isEmpty()&&text.isEmpty())return;
  try{
   String app=pkg;try{app=getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg,0)).toString();}catch(Exception ignored){}
   CharSequence conversation=x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);if(conversation==null)conversation=x.getCharSequence(Notification.EXTRA_SUB_TEXT);
   org.json.JSONObject fields=new org.json.JSONObject().put("packageName",pkg).put("appName",app).put("title",title)
    .put("text",text.length()>4000?text.substring(0,4000):text).put("key",sbn.getKey()).put("postedAt",sbn.getPostTime());
   if(conversation!=null)fields.put("conversation",conversation.toString());
   if(n.getGroup()!=null)fields.put("group",n.getGroup());
   EventSourceClient.publish(this,"notification",fields);
  }catch(Exception e){android.util.Log.w("TakuMemory","Notification event not published",e);}
 }
 @Override public void onDestroy(){io.shutdown();super.onDestroy();}
}
