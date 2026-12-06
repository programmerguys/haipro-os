package org.haipro.inkboard.core;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro InkBoard's pure core: parsing errors stay readable, text metrics, wrapping, easings and arrow-edge snapping. */
public final class InkboardCoreTest {
    static int checks;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static String refused(JSONObject raw) {
        try { Board.parse(raw); return null; } catch (Board.BoardException e) { return e.getMessage(); }
    }

    public static void main(String[] args) throws Exception {
        check(refused(null).contains("no board"), "missing board");
        check(refused(new JSONObject().put("title", "t")).contains("no beats"), "no beats");
        check(refused(new JSONObject().put("beats", new JSONArray().put(new JSONObject()))).contains("no title"), "no title");
        check(refused(new JSONObject().put("schema", "haipro.inkboard/9").put("title", "t")).contains("Unsupported"), "foreign schema");
        JSONObject noType = new JSONObject().put("title", "t").put("beats", new JSONArray().put(new JSONObject()
                .put("draw", new JSONArray().put(new JSONObject().put("id", "a")))));
        check(refused(noType).contains("Beat 1, prop 1"), "a prop without a type names where it is");
        Board ok = Board.parse(new JSONObject().put("title", "t").put("beats", new JSONArray().put(new JSONObject().put("say", "只讲不画"))));
        check(ok.width == 1200 && ok.height == 680 && ok.beats.get(0).title().equals("只讲不画"), "defaults and a beat titled by its narration");

        check(Layout.width("白板", 20) == 40.0, "CJK is one em");
        check(Layout.width("Ab", 10) == 12.0, "Latin by class");
        List<String> lines = Layout.wrap("钥匙只在本机有效钥匙只在本机有效", 16, 64, 6);
        check(lines.size() == 4 && lines.get(0).equals("钥匙只在"), "CJK wraps between characters: " + lines);
        List<String> words = Layout.wrap("token key revoked", 10, 40, 6);
        check(words.get(0).equals("token") && !words.get(1).startsWith(" "), "Latin wraps at spaces: " + words);
        check(Layout.wrap("a\nb", 10, 100, 6).size() == 2, "explicit line breaks");

        for (String e : new String[]{"linear", "inQuad", "outQuad", "inOutQuad", "outCubic", "inOutCubic", "outBack"}) {
            check(Math.abs(Ease.apply(e, 0)) < 1e-12 && Math.abs(Ease.apply(e, 1) - 1) < 1e-12, e + " runs 0..1");
        }
        check(Ease.apply("outBack", 0.7) > 1, "outBack overshoots");
        check(Ease.apply("inOutCubic", 0.5) == 0.5, "inOutCubic midpoint");

        double[] box = {0, 0, 100, 50};
        double[] right = Layout.edge(box, 300, 25, 8, false);
        check(Math.abs(right[0] - 108) < 1e-9 && Math.abs(right[1] - 25) < 1e-9, "edge snaps to the frame plus the gap");
        double[] round = Layout.edge(box, 50, 300, 0, true);
        check(Math.abs(round[1] - 50) < 1e-9, "ellipse edge");
        System.out.println("InkboardCoreTest: " + checks + " checks passed");
    }
}
