package org.haipro.liveos.journey;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import static android.view.ViewGroup.LayoutParams.*;

public final class MainActivity extends Activity {
    private static final int PAPER=0xfff4f7fc, NAVY=0xff122747, META=0xff536a86,
            BLUE=0xff1758c7, WHITE=Color.WHITE, PALE=0xffe6efff;
    private static final int HOME=0, ORDERS=1, TICKET=2;
    private static final int LEFT=Gravity.START|Gravity.CENTER_VERTICAL;
    private static final int RIGHT=Gravity.END|Gravity.CENTER_VERTICAL;
    private static final int MID=Gravity.CENTER;
    private ScrollView viewport;
    private Journey trip;
    private int screen;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        viewport = new ScrollView(this);
        viewport.setBackgroundColor(PAPER);
        viewport.setFillViewport(true);
        viewport.setVerticalScrollBarEnabled(false);
        viewport.setOverScrollMode(View.OVER_SCROLL_NEVER);
        viewport.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return insets;
        });
        setContentView(viewport);
        int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(bars, bars);
        if (Build.VERSION.SDK_INT>=33) Back.bind(this);
        open(getIntent(), state == null ? HOME : state.getInt("page"));
    }

    private static final class Back {
        static void bind(MainActivity host) {
            host.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, (OnBackInvokedCallback) host::back);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        open(intent,HOME);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("page",screen);
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() { back(); }

    private void back() {
        if (screen==HOME || trip==null) finish();
        else render(screen-1);
    }

    private void open(Intent intent, int page) {
        try {
            trip = new Journey(intent::getStringExtra);
        } catch (RuntimeException badInput) {
            trip = null;
        }
        render(page);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private int dimension(int value) { return value<0 ? value : dp(value); }
    private LinearLayout box(int axis) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(axis);
        l.setBaselineAligned(false);
        l.setGravity(axis==LinearLayout.HORIZONTAL ? Gravity.CENTER_VERTICAL : Gravity.START);
        return l;
    }
    private LinearLayout col() { return box(LinearLayout.VERTICAL); }
    private LinearLayout row() { return box(LinearLayout.HORIZONTAL); }

    private void pad(View v,int x,int y) { v.setPadding(dp(x),dp(y),dp(x),dp(y)); }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private <T extends View> T add(LinearLayout parent,T child,int w,int h,int gap,float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dimension(w),dimension(h),weight);
        p.topMargin=dp(gap);
        parent.addView(child,p);
        return child;
    }
    private <T extends View> T block(LinearLayout p,T v,int gap) { return add(p,v,MATCH_PARENT,WRAP_CONTENT,gap,0); }
    private TextView type(String s,int size,int color,boolean bold,int gravity) {
        TextView t=new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));
        t.setGravity(gravity);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0,1.12f);
        t.setFontFeatureSettings("tnum");
        return t;
    }
    private TextView line(LinearLayout p,String s,int size,int color,boolean bold,int gap) {
        return block(p,type(s,size,color,bold,LEFT),gap);
    }
    private TextView field(LinearLayout p,String s,int size,int color,boolean bold,int gap,int id) {
        TextView t=line(p,s,size,color,bold,gap);
        t.setId(id);
        return t;
    }
    private TextView half(LinearLayout p,String text,int size,int color,boolean bold,int gravity,int id) {
        TextView t=add(p,type(text,size,color,bold,gravity),0,WRAP_CONTENT,0,1);
        if (id!=0) t.setId(id);
        return t;
    }
    private void divider(LinearLayout l,int gap) {
        add(l,new View(this),MATCH_PARENT,1,gap,0).setBackgroundColor(0xffe6ecf5);
    }
    private void action(LinearLayout p,String label,int id,int next) {
        Button button=new Button(this);
        button.setText(label);
        button.setId(id);
        button.setTextSize(17);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(WHITE);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44ffffff),rounded(BLUE,17),null));
        button.setStateListAnimator(null);
        button.setLetterSpacing(0);
        button.setGravity(MID);
        pad(button,0,0);
        button.setOnClickListener(v->render(next));
        add(p,button,MATCH_PARENT,56,21,0);
    }

    private void render(int target) {
        screen=target;
        viewport.removeAllViews();
        LinearLayout page=col();
        page.setId(screen==HOME ? R.id.home_screen : (screen==ORDERS ? R.id.orders_screen : R.id.detail_screen));
        viewport.addView(page,new ScrollView.LayoutParams(MATCH_PARENT,WRAP_CONTENT));
        page.setPadding(dp(20),dp(8),dp(20),dp(24));
        if (screen==HOME) home(page);
        else if (screen==ORDERS) orders(page);
        else ticket(page);
        viewport.scrollTo(0,0);
        viewport.post(()->viewport.scrollTo(0,0));
    }

    private void header(LinearLayout page,String title) {
        LinearLayout h=add(page,row(),MATCH_PARENT,56,0,0);
        if (screen==HOME) {
            ImageView logo=new ImageView(this);
            logo.setImageResource(R.drawable.ic_journey);
            logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            add(h,logo,33,33,0,0);
            add(h,new Space(this),9,1,0,0);
        } else {
            Art back=add(h,new Art(this,Art.BACK),48,48,0,0);
            back.setId(R.id.back);
            back.setContentDescription("返回");
            back.setOnClickListener(v->back());
            back.setFocusable(true);
        }
        half(h,title,22,NAVY,true,LEFT,0).setAccessibilityHeading(true);
        TextView demo=type("演示行程",13,BLUE,true,MID);
        demo.setBackground(rounded(PALE,30));
        pad(demo,12,6);
        add(h,demo,WRAP_CONTENT,WRAP_CONTENT,0,0);
    }

    private void home(LinearLayout page) {
        header(page,"云旅");
        if (trip==null) {
            line(page,"演示行程数据不完整",20,NAVY,true,40);
            return;
        }
        FrameLayout sky=block(page,new FrameLayout(this),19);
        sky.setBackground(rounded(0xffd4ecff,26));
        sky.setClipToOutline(true);
        int height = Math.max(212,Math.min(316,getResources().getConfiguration().screenHeightDp/3));
        sky.addView(new Art(this,Art.SKY),new FrameLayout.LayoutParams(MATCH_PARENT,dp(height)));
        LinearLayout copy=col();
        pad(copy,22,24);
        line(copy,"下一段旅程",29,WHITE,true,0);
        line(copy,"1 段航程待出发",15,0xffe7f1ff,false,9);
        sky.addView(copy,new FrameLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT));
        action(page,"我的订单",R.id.orders,ORDERS);
        line(page,"行前准备",19,NAVY,true,31).setAccessibilityHeading(true);
        tips(page);
    }

    private void tips(LinearLayout page) {
        LinearLayout tips=block(page,col(),14);
        tips.setBackground(rounded(WHITE,22));
        pad(tips,18,2);
        tip(tips,Art.ID,"出行证件","备好订票时使用的有效证件");
        divider(tips,0);
        tip(tips,Art.CASE,"随身行李","确认航空公司的行李额规定");
        divider(tips,0);
        tip(tips,Art.CLOCK,"出发时间","为值机和安检预留充足时间");
    }
    private void tip(LinearLayout p,int mark,String title,String desc) {
        LinearLayout r=block(p,row(),0);
        pad(r,0,16);
        Art art=add(r,new Art(this,mark),42,42,0,0);
        art.setBackground(rounded(PALE,15));
        add(r,new Space(this),13,1,0,0);
        LinearLayout text=add(r,col(),0,WRAP_CONTENT,0,1);
        line(text,title,16,NAVY,true,0);
        line(text,desc,14,META,false,5);
    }

    private void orders(LinearLayout page) {
        header(page,"我的订单");
        line(page,"待出行",24,NAVY,true,29).setAccessibilityHeading(true);
        LinearLayout card=block(page,col(),17);
        card.setId(R.id.order_card);
        card.setBackground(rounded(WHITE,24));
        card.setOnClickListener(v->render(TICKET));
        card.setFocusable(true);
        pad(card,20,20);
        LinearLayout h=block(card,row(),0);
        add(h,new Art(this,Art.PLAIN_PLANE),22,22,0,0);
        add(h,new Space(this),7,1,0,0);
        half(h,"国内机票",16,BLUE,true,LEFT,0);
        add(h,type("单程",14,META,false,RIGHT),WRAP_CONTENT,WRAP_CONTENT,0,0);
        divider(card,18);
        line(card,trip.date,15,META,false,20);
        LinearLayout route=block(card,row(),15);
        half(route,trip.from,28,NAVY,true,LEFT,0);
        add(route,new Art(this,Art.ROUTE),76,28,0,0);
        half(route,trip.to,28,NAVY,true,RIGHT,0);
        action(card,"查看机票",R.id.ticket,TICKET);
        line(page,"出行提示",19,NAVY,true,31).setAccessibilityHeading(true);
        tips(page);
    }

    private void ticket(LinearLayout page) {
        header(page,"机票详情");
        LinearLayout card=block(page,col(),19);
        card.setBackground(rounded(WHITE,24));
        pad(card,20,21);
        LinearLayout top=block(card,row(),0);
        half(top,trip.flight,21,BLUE,true,LEFT,R.id.flight);
        add(top,type("直飞 · 单程",14,META,false,RIGHT),WRAP_CONTENT,WRAP_CONTENT,0,0);
        field(card,trip.date,16,NAVY,false,12,R.id.date);
        divider(card,21);
        LinearLayout cities=block(card,row(),23);
        half(cities,trip.from,21,NAVY,true,LEFT,R.id.from);
        half(cities,trip.to,21,NAVY,true,RIGHT,R.id.to);
        LinearLayout times=block(card,row(),8);
        float width=getResources().getConfiguration().screenWidthDp/getResources().getConfiguration().fontScale;
        int digits=width>=408?40:(width>=370?36:31);
        half(times,trip.depart,digits,NAVY,true,LEFT,R.id.depart);
        add(times,new Art(this,Art.ROUTE),width>=370?65:37,29,0,0);
        half(times,trip.arrive,digits,NAVY,true,RIGHT,R.id.arrive);
        if (trip.overnight) block(card,type("次日到达",13,BLUE,true,RIGHT),2);
        LinearLayout airports=block(card,row(),10);
        half(airports,trip.origin,15,META,false,LEFT,R.id.origin);
        half(airports,trip.destination,15,META,false,RIGHT,R.id.destination);
        LinearLayout labels=block(card,row(),6);
        half(labels,trip.originCode,14,META,false,LEFT,R.id.originCode);
        half(labels,trip.destinationCode,14,META,false,RIGHT,R.id.destinationCode);
        divider(card,23);
        LinearLayout duration=block(card,row(),18);
        half(duration,"飞行时长",15,META,false,LEFT,0);
        half(duration,trip.duration,16,NAVY,true,RIGHT,R.id.duration);

        line(page,"航站楼",19,NAVY,true,30).setAccessibilityHeading(true);
        LinearLayout stops=block(page,col(),13);
        stops.setBackground(rounded(WHITE,22));
        pad(stops,19,3);
        terminal(stops,"出发",trip.origin,trip.originTerminal,R.id.originTerminal);
        divider(stops,0);
        terminal(stops,"到达",trip.destination,trip.destinationTerminal,R.id.destinationTerminal);
        block(page,type("仅供演示，不可用于乘机",13,META,false,MID),22);
    }

    private void terminal(LinearLayout p,String operation,String airport,String terminal,int id) {
        LinearLayout r=block(p,row(),0);
        pad(r,0,16);
        TextView tag=type(operation,13,BLUE,true,MID);
        tag.setBackground(rounded(PALE,10));
        pad(tag,10,6);
        add(r,tag,WRAP_CONTENT,WRAP_CONTENT,0,0);
        add(r,new Space(this),11,1,0,0);
        half(r,airport,16,NAVY,false,LEFT,0);
        add(r,type(terminal,21,BLUE,true,RIGHT),WRAP_CONTENT,WRAP_CONTENT,0,0).setId(id);
    }
    /** All text and controls are native views. Paths here are purely decorative. */
    private static final class Art extends View {
        static final int SKY=0, BACK=1, ROUTE=2, ID=3, CASE=4, CLOCK=5, PLAIN_PLANE=6;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final int kind;
        final Path aircraft=new Path();

        Art(Context c,int mark) {
            super(c); kind=mark;
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            aircraft.moveTo(51,0);
            aircraft.cubicTo(48,-5,40,-6,34,-6);
            aircraft.lineTo(15,-6);aircraft.lineTo(-13,-43);aircraft.lineTo(-22,-43);
            aircraft.lineTo(-8,-6);aircraft.lineTo(-34,-4);aircraft.lineTo(-44,-17);aircraft.lineTo(-50,-17);
            aircraft.lineTo(-45,0);aircraft.lineTo(-50,17);aircraft.lineTo(-44,17);
            aircraft.lineTo(-34,4);aircraft.lineTo(-8,6);aircraft.lineTo(-22,43);
            aircraft.lineTo(-13,43);aircraft.lineTo(15,6);aircraft.lineTo(34,6);
            aircraft.cubicTo(40,6,48,5,51,0);aircraft.close();
        }
        void ink(int color,float width) {
            paint.setColor(color);
            paint.setStyle(width>0 ? Paint.Style.STROKE : Paint.Style.FILL);
            paint.setStrokeWidth(width);
        }
        @Override protected void onDraw(Canvas c) {
            float w=getWidth(), h=getHeight(), u=Math.min(w,h);
            int save=c.save();
            if (kind==SKY) {
                paint.setShader(new LinearGradient(0,0,w*.33f,h,
                        new int[]{0xff1049af,0xff2e7cdb,0xffa0dafa},null,Shader.TileMode.CLAMP));
                c.drawRect(0,0,w,h,paint);
                paint.setShader(null);
                ink(0x2affffff,0);
                c.drawCircle(w*.9f,h*.16f,u*.24f,paint);
                ink(0xfffff4d7,0);
                c.drawCircle(w*.9f,h*.16f,u*.11f,paint);
                float x=w*.65f,y=h*.56f;
                Path trail=new Path();
                trail.moveTo(-10,h*.74f);
                trail.cubicTo(w*.2f,h*.83f,x-u*.25f,y+u*.145f,x,y);
                ink(0xa0ffffff,u*.008f);
                c.drawPath(trail,paint);
                int plane=c.save();
                c.translate(x,y);c.rotate(-30);c.scale(u*.0036f,u*.0036f);
                ink(WHITE,0);c.drawPath(aircraft,paint);c.restoreToCount(plane);
                for (int layer=0;layer<2;layer++) {
                    ink(layer==0?0xffbbe2fa:0xffe8f5ff,0);
                    float r=w*.16f;
                    for(int i=0;i<7;i++) {
                        float cy=1.03f+(float)Math.sin(i*1.35f+layer*1.95f)*.064f+layer*.067f;
                        c.drawCircle((i-.5f)*w/5,cy*h,r,paint);
                    }
                }
            } else if (kind==ROUTE || kind==PLAIN_PLANE) {
                if (kind==ROUTE) {
                    ink(0xff91b6ed,h*.046f);
                    c.drawLine(0,h/2,w*.5f-h*.65f,h/2,paint);
                    c.drawLine(w*.5f+h*.65f,h/2,w,h/2,paint);
                }
                c.translate(w/2,h/2);
                if(kind==PLAIN_PLANE)c.rotate(-27);
                c.scale(u*.0094f,u*.0094f);ink(BLUE,0);c.drawPath(aircraft,paint);
            } else {
                c.translate(w/2,h/2);c.scale(u/42,u/42);
                ink(kind==BACK?NAVY:BLUE,1.8f);
                if(kind==BACK){
                    Path arrow=new Path();
                    arrow.moveTo(1,-7);arrow.lineTo(-6,0);arrow.lineTo(1,7);
                    c.drawPath(arrow,paint);
                } else if(kind==ID){
                    c.drawRoundRect(-11,-8,11,8,2.6f,2.6f,paint);
                    c.drawCircle(-4,-1.7f,2.3f,paint);
                    c.drawArc(-8,2,0,8,203,134,false,paint);
                    c.drawLine(2,-2,7,-2,paint);c.drawLine(2,2,6,2,paint);
                } else if(kind==CASE){
                    c.drawRoundRect(-8.5f,-7,8.5f,9,2.7f,2.7f,paint);
                    c.drawRoundRect(-3,-11,3,-7,1.2f,1.2f,paint);
                    for(int i:new int[]{-4,4}) {
                        c.drawLine(i,-3,i,5,paint);c.drawLine(i,9,i,11,paint);
                    }
                } else {
                    c.drawCircle(0,0,10,paint);c.drawLine(0,-5,0,0,paint);
                    c.drawLine(0,0,4,2,paint);
                }
            }
            c.restoreToCount(save);
        }
    }
}
