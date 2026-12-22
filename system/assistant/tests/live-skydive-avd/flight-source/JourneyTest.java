package org.haipro.liveos.journey;

import java.util.HashMap;
import java.util.Map;

/** Host JVM checks. No device, SDK, network, or access to user data. */
public final class JourneyTest {
    private static void require(boolean pass, String name) {
        if (!pass) throw new AssertionError(name);
    }

    private static void invalid(String name, String value) {
        try {
            new Journey(Map.of(name, value)::get);
            throw new AssertionError("Accepted invalid " + name);
        } catch (IllegalArgumentException | java.time.DateTimeException expected) {
            // Invalid data should display the explicit error state, not a different ticket.
        }
    }

    public static void main(String[] args) {
        Journey standard = new Journey(k -> null);
        require(standard.flight.equals("DEMO826"),"flight");
        require(standard.date.contains("2027年1月8日") && standard.date.endsWith("周五"),"date");
        require(standard.origin.equals("萧山机场") && standard.destination.equals("天府机场"), "airports");
        require(standard.duration.equals("2小时45分钟") && !standard.overnight,"default duration");
        Map<String,String> extras = new HashMap<>();
        extras.put("from", "广州");
        extras.put("to", "上海");
        extras.put("origin", "白云机场");
        extras.put("destination", "虹桥");
        extras.put("originCode", "CAN");
        extras.put("destinationCode", "SHA");
        extras.put("originTerminal", "T1");
        extras.put("destinationTerminal", "T2");
        extras.put("date","2028-02-29");
        extras.put("depart", "23:10");
        extras.put("arrive", "01:20");
        extras.put("flight", "DEMO418");
        Journey alternate = new Journey(extras::get);
        require(alternate.from.equals("广州") && alternate.to.equals("上海"), "alternate cities");
        require(alternate.origin.equals("白云机场") && alternate.destination.equals("虹桥机场"), "suffix");
        require(alternate.originCode.equals("CAN") && alternate.destinationCode.equals("SHA"), "IATA");
        require(alternate.originTerminal.equals("T1") && alternate.destinationTerminal.equals("T2"), "terminals");
        require(alternate.flight.equals("DEMO418") && alternate.date.contains("2028年2月29日"), "leap");
        require(alternate.overnight && alternate.duration.equals("2小时10分钟"), "midnight");
        require(new Journey(Map.of("arrive","11:20")::get).duration.equals("1小时"),"whole hour");
        require(new Journey(Map.of("arrive","10:55")::get).duration.equals("35分钟"),"partial hour");
        invalid("date","2027-02-29");
        invalid("depart","24:00");
        invalid("arrive","10:20");
        invalid("from","杭州\n隐藏");
        invalid("flight","DEMO-826\n");
        invalid("destinationCode","--");
        System.out.println("Journey data checks passed");
    }
}
