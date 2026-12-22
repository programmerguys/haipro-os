package org.haipro.liveos.groupqa;

import android.app.Activity;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Offline, synthetic group conversation. Only the transcript is scrollable. */
public final class MainActivity extends Activity {
    private static final int INK=0xff191919, PAPER=0xffededed;
    private static final String[] MEMBERS={"小林","我","小夏","阿哲"};
    private static final class Message {
        final int who,amount;
        final String text;
        TextView bubble;
        Message(int who,String text,int amount){this.who=who;this.text=text;this.amount=amount;}
    }
    private final Message[] transcript={
        new Message(0,"晚饭我先付了 328 元，咱们四个平摊吧",328),
        new Message(0,"车费谁付的呀？",0),
        new Message(1,"打车 60 元我付了，小夏没坐，咱仨分",60),
        new Message(2,"嗯，我自己骑车回来的",0),
        new Message(3,"奶茶 48 元我垫的，四个人都有",48),
        new Message(2,"那杯桂花乌龙真的好喝",0),
        new Message(0,"下次还去这家！",0),
        new Message(1,"我来算下今天的账",0)
    };
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,int size,int color,int weight) {
        TextView t=new TextView(this);
        t.setText(value);t.setTextSize(size);t.setIncludeFontPadding(false);
        t.setTypeface(Typeface.create(Typeface.DEFAULT,weight,false));
        t.setTextColor(color);return t;
    }
    private LinearLayout row(){
        LinearLayout l=new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    private LinearLayout col(){
        LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;
    }
    private GradientDrawable round(int color,int radius){
        GradientDrawable d=new GradientDrawable();
        d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    private void rule(LinearLayout root){
        View line=new View(this);line.setBackgroundColor(0x16000000);root.addView(line,MATCH_PARENT,1);
    }
    private void space(LinearLayout line){line.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));}
    private void toolbar(LinearLayout root){
        LinearLayout head=row();head.setPadding(dp(2),0,dp(3),0);
        head.addView(new Icon("back"),dp(36),dp(48));
        head.addView(text("周末搭子 (4)",17,INK,560));
        space(head);head.addView(new Icon("menu"),dp(48),dp(48));
        root.addView(head,MATCH_PARENT,dp(52));rule(root);
    }
    private void footer(LinearLayout root){
        rule(root);
        LinearLayout foot=row();foot.setBackgroundColor(0xfff7f7f7);
        foot.setPadding(dp(2),0,dp(4),0);
        foot.addView(new Icon("voice"),dp(48),dp(48));
        View field=new View(this);field.setBackground(round(Color.WHITE,6));
        foot.addView(field,new LinearLayout.LayoutParams(0,dp(41),1));
        foot.addView(new Icon("smile"),dp(46),dp(48));
        foot.addView(new Icon("plus"),dp(40),dp(48));
        root.addView(foot,MATCH_PARENT,dp(58));
    }
    private void add(LinearLayout list,Message item,boolean repeat,int gap){
        boolean own=item.who==1;
        LinearLayout line=row();line.setGravity(Gravity.TOP|(own?Gravity.END:Gravity.START));
        line.setPadding(dp(14),dp(gap),dp(14),0);
        View face=repeat?new View(this):new Portrait(item.who);
        LinearLayout body=col();
        body.setGravity(own?Gravity.END:Gravity.START);
        if(!own)line.addView(face,dp(41),dp(41));
        if(!own&&!repeat) {
            TextView name=text(MEMBERS[item.who],13,0xff727272,420);
            name.setPadding(dp(3),0,0,dp(4));body.addView(name);
        }
        TextView b=item.bubble=text(item.text,17,0xff141414,420);
        b.setContentDescription(MEMBERS[item.who]+"："+item.text);
        b.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        b.setMaxWidth(Math.min(dp(226),Math.round(getResources().getDisplayMetrics().widthPixels*.55f)));
        b.setMinHeight(dp(42));
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setPadding(dp(12),dp(10),dp(12),dp(10));
        b.setLineSpacing(dp(1),1);
        final int bubbleColor=own?0xff95ec69:Color.WHITE;
        b.setBackground(round(bubbleColor,7));
        body.addView(b,WRAP_CONTENT,WRAP_CONTENT);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(WRAP_CONTENT,WRAP_CONTENT);
        params.setMargins(dp(12),0,dp(12),0);
        line.addView(body,params);
        if(own)line.addView(face,dp(41),dp(41));
        list.addView(line,MATCH_PARENT,WRAP_CONTENT);
    }
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root=col();root.setBackgroundColor(PAPER);
        root.setOnApplyWindowInsetsListener((v,ins)->{
            Insets b=ins.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(b.left,b.top,b.right,b.bottom);return ins;
        });
        toolbar(root);
        ScrollView scroll=new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout chat=col();chat.setPadding(0,0,0,dp(18));
        TextView time=text("昨天  21:46",13,0xff838383,430);
        time.setGravity(Gravity.CENTER);chat.addView(time,MATCH_PARENT,dp(45));
        for(int i=0;i<transcript.length;i++){
            boolean repeat=i>0 && transcript[i].who==transcript[i-1].who;
            add(chat,transcript[i],repeat,i==0?0:repeat?10:17);
        }
        scroll.addView(chat,MATCH_PARENT,WRAP_CONTENT);
        root.addView(scroll,new LinearLayout.LayoutParams(MATCH_PARENT,0,1));
        footer(root);setContentView(root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(this::snapshot);
        scroll.setOnScrollChangeListener((v,x,y,px,py)->snapshot());
    }
    private String previous;
    private void snapshot(){
        try{
            JSONArray rows=new JSONArray(), messages=new JSONArray();
            for(Message item:transcript){
                TextView b=item.bubble;
                Rect box=new Rect();
                if(!b.getLocalVisibleRect(box)||box.height()!=b.getHeight())continue;
                String value=MEMBERS[item.who]+"："+item.text;
                messages.put(value);
                if(item.amount==0) continue;
                int[] p=new int[2];b.getLocationOnScreen(p);
                rows.put(new JSONObject().put("title",value).put("amount",item.amount)
                    .put("x",p[0]+b.getWidth()/2).put("y",p[1]+b.getHeight()/2));
            }
            String json=new JSONObject().put("label","周末搭子 (4)").put("hidden",false)
                .put("members",new JSONArray(Arrays.asList(MEMBERS)))
                .put("rows",rows).put("messages",messages).toString();
            if(json.equals(previous))return;
            File tmp=new File(getFilesDir(),"visible.tmp");
            Files.write(tmp.toPath(),json.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(),new File(getFilesDir(),"visible.json").toPath(),
                    StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            previous=json;
        }catch(IOException|JSONException e){Log.e("GroupQA","Snapshot unavailable",e);}
    }
    private final class Icon extends View {
        final String kind;final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Icon(String icon){super(MainActivity.this);kind=icon;
            p.setColor(INK);p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);p.setStrokeWidth(1.7f);
        }
        @Override protected void onDraw(Canvas c) {
            c.translate(getWidth()/2f,getHeight()/2f);
            float scale=getResources().getDisplayMetrics().density;c.scale(scale,scale);
            p.setStyle(Paint.Style.STROKE);
            if(kind.equals("menu")){
                p.setStyle(Paint.Style.FILL);
                for(int i=-1;i<=1;i++)c.drawCircle(i*7,0,1.7f,p);
            }else if(kind.equals("back")){
                Path back=new Path();back.moveTo(4,-8);back.lineTo(-4,0);back.lineTo(4,8);
                p.setStrokeWidth(2);c.drawPath(back,p);
            }else{
                c.drawCircle(0,0,12,p);
                if(kind.equals("plus")){c.drawLine(-6,0,6,0,p);c.drawLine(0,-6,0,6,p);}
                if(kind.equals("smile")){
                    c.drawArc(-6,-5,6,6,25,130,false,p);p.setStyle(Paint.Style.FILL);
                    c.drawCircle(-4,-3,1.5f,p);c.drawCircle(4,-3,1.5f,p);
                }
                if(kind.equals("voice")){
                    for(int r=4;r<=10;r+=3)c.drawArc(-4-r,-r,-4+r,r,-37,74,false,p);
                }
            }
        }
    }
    /** Four tiny, locally painted profile illustrations. */
    private final class Portrait extends View {
        final int person;final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Portrait(int who){super(MainActivity.this);person=who;}
        void dot(Canvas c,int color,float x,float y,float r){
            p.setColor(color);c.drawCircle(x,y,r,p);
        }
        void shape(Canvas c,int color,float... xy){
            p.setColor(color);Path path=new Path();path.moveTo(xy[0],xy[1]);
            for(int i=2;i<xy.length;i+=2)path.lineTo(xy[i],xy[i+1]);
            path.close();c.drawPath(path,p);
        }
        void sky(Canvas c,int a,int b){
            p.setShader(new LinearGradient(0,0,0,80,a,b,Shader.TileMode.CLAMP));
            c.drawRect(0,0,100,100,p);p.setShader(null);
        }
        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth()/100f,getHeight()/100f);
            Path clip=new Path();clip.addRoundRect(0,0,100,100,15,15,Path.Direction.CW);
            c.clipPath(clip);
            switch(person){
            case 0: // Alpine morning
                sky(c,0xff619aba,0xffffdfb5);
                dot(c,0xffffedbd,72,27,11);
                shape(c,0xff56758c,0,69,32,42,46,52,70,36,100,56,100,100,0,100);
                shape(c,0xff294861,0,49,15,42,29,20,62,65,92,49,110,66,105,98,0,100);
                shape(c,0xfff8f5ed,15,42,29,20,47,45,30,34,27,39,24,35);
                shape(c,0xff80b8b8,0,71,100,61,100,100,0,100);
                shape(c,0xff173f3d,0,63,45,82,85,83,100,76,100,100,0,100);
                for(int i=0;i<4;i++){
                    int x=3+i*7;
                    shape(c,0xff153639,x-5,82,x,40+(i%2)*13,x+8,82);
                }
                break;
            case 1: // Tuxedo cat
                sky(c,0xffffcc62,0xffe09145);
                int fur=0xff252931;
                shape(c,fur,11,53,14,10,43,34,65,31,85,8,90,53);
                dot(c,fur,51,67,43);
                p.setColor(0xffffeed7);c.drawOval(29,63,72,126,p);
                for(int x:new int[]{34,67}){
                    dot(c,0xffffe7ad,x,53,9);dot(c,fur,x+2,53,5);
                }
                shape(c,0xfff1a08d,45,62,56,62,50,67);
                break;
            case 2: // Daisy
                sky(c,0xff3d7759,0xffbdd27e);
                dot(c,0xff689852,19,19,31);dot(c,0xff235f47,80,91,36);
                c.translate(47,45);
                for(int i=0;i<9;i++){p.setColor(0xfffffbf0);c.drawOval(-10,-43,10,-6,p);c.rotate(40);}
                dot(c,0xffffbd28,0,0,16);dot(c,0xfff19917,2,2,10);
                break;
            default: // Sunset and sailing boat
                sky(c,0xff894c7d,0xffffb066);
                dot(c,0xffffdf9d,31,49,19);
                p.setColor(0xff694c75);c.drawRect(0,60,100,100,p);
                shape(c,0xffffad88,12,62,52,62,29,97,16,89,30,80,21,74,33,70);
                shape(c,0xff28273e,0,80,30,84,59,79,100,70,100,100,0,100);
                shape(c,0xff31233f,42,65,93,65,82,73,53,73);
                shape(c,0xfffff0d4,47,62,70,21,70,62);
                shape(c,0xffffc7a8,73,32,88,62,73,62);
            }
        }
    }
}
