package org.haipro.liveos.floatqa;

import java.util.List;
import java.util.Random;
import java.util.ArrayList;

/** Standalone JDK 17 test of physical button and panel coordinates. */
public final class PanelPlacementTest {
    private static void check(boolean result) {
        if (!result) throw new AssertionError();
    }

    private static boolean clear(PanelPlacement p, ButtonPlacement.Box b, int gap) {
        return p.top() >= b.y() + b.h() + gap || p.top() + p.height() + gap <= b.y();
    }

    private static void exactAvd() {
        var button = new ButtonPlacement.Box(131,1925,214,126);
        var p = PanelPlacement.choose(210,2271,16,1155,336,List.of(button),0);
        check(p.top() == 754 && p.height() == 1155);
        check(button.y() + button.h()/2 == 1988);
        check(clear(p,button,16));
        var high = new ButtonPlacement.Box(414,255,222,126);
        var lower = PanelPlacement.choose(210,2271,16,1155,336,List.of(high),0);
        check(lower.top() == 397 && lower.height() == 1155);
        var middle = PanelPlacement.choose(210,2271,16,1155,336,List.of(button,high),0);
        check(clear(middle,button,16) && clear(middle,high,16));
        var b = new ButtonPlacement.Box(100,400,50,48);
        var centered = PanelPlacement.choose(80,770,6,440,128,List.of(b),0);
        check(centered.height() < 440 && clear(centered,b,6));
    }

    private static void crowdedPanels() {
        var slots=List.of(new ButtonPlacement.Box(25,113,76,48),
                          new ButtonPlacement.Box(205,193,84,48),
                          new ButtonPlacement.Box(41,290,96,48),
                          new ButtonPlacement.Box(22,358,64,48));
        var before=List.copyOf(slots);
        for(int index=0;index<slots.size();index++){
            var panel=PanelPlacement.choose(80,475,6,440,128,slots,index);
            check(clear(panel,slots.get(index),6));
            check(panel.height() >=128 && panel.top()>=80 && panel.top()+panel.height()<=475);
        }
        check(before.equals(slots));
    }

    private static void generatedLayouts() {
        Random random = new Random(155715L);
        for(int width:new int[]{360,390,411,430}) {
            for(int height:new int[]{320,470,640,844,920}){
                for(int n=1;n<=4;n++) {
                    for(int pass=0;pass<30;pass++) {
                        var buttons=new ArrayList<ButtonPlacement.Box>();
                        var placement=new ButtonPlacement(12,80,width-12,height-36,6);
                        for(int i=0;i<n;i++){
                            var b=placement.place(random.nextInt(width),random.nextInt(height),88,48);
                            if(b!=null) buttons.add(b);
                        }
                        var before=List.copyOf(buttons);
                        int longest=0, run=0;
                        for(int y=80;y<height-36;y++){
                            boolean free=true;
                            for(var b:buttons) if(y>=b.y()-6 && y<b.y()+b.h()+6) free=false;
                            run=free?run+1:0;
                            longest=Math.max(longest,run);
                        }
                        for(int index=0;index<buttons.size();index++){
                            var panel=PanelPlacement.choose(80,height-36,6,440,128,buttons,index);
                            check(panel.top()>=80 && panel.height()<=440 && panel.height()>0);
                            check(panel.top()+panel.height()<=height-36);
                            check(clear(panel,buttons.get(index),6));
                            if(longest>=128) {
                                check(panel.height()==Math.min(longest,440));
                                for(var b:buttons) check(clear(panel,b,6));
                            }
                            check(panel.equals(PanelPlacement.choose(80,height-36,6,440,128,buttons,index)));
                            check(before.equals(buttons));
                        }
                    }
                }
            }
        }
    }
    public static void main(String[] args){
        exactAvd();crowdedPanels();generatedLayouts();
        System.out.println("AVD, crowded, and 2,400 generated anchor layouts passed");
    }
}
