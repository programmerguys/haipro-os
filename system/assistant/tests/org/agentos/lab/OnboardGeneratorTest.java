package org.agentos.lab;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Host-only tests of the image decision, preview handoff and final RN source. No Android or network. */
public final class OnboardGeneratorTest {
    private static final String CODE = "export default function Onboard(props: OnboardProps) { return null; }";
    private static final String QUERY = "lighthouse winter storm";
    private static final String PLAN = new JSONObject().put("query", QUERY).toString();
    private static final OnboardGenerator.Photos NO_SEARCH = q -> { throw new AssertionError("Unexpected search"); };
    private static int checks;

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static JSONObject event(String kind, Object allowed) {
        return new JSONObject().put("event", kind).put("context", "private answer")
                .put("capabilities", new JSONObject().put("publicImageSearch", allowed));
    }

    private static String jpeg(int width) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static JSONObject photo(int index) throws IOException {
        return new JSONObject().put("id", "p" + index).put("title", "Photo " + index)
                .put("preview", jpeg(index)).put("image", jpeg(20 + index)).put("author", "Author " + index)
                .put("source", "https://example.test/" + index).put("license", "CC BY 4.0")
                .put("licenseUrl", "https://creativecommons.org/licenses/by/4.0/");
    }

    private static final class Model implements OnboardGenerator.Model {
        final List<JSONArray> inputs = new ArrayList<>();
        final String[] replies;
        Model(String... replies) { this.replies = replies; }
        public String complete(String instructions, JSONArray content) {
            if (inputs.size() == replies.length) throw new AssertionError("Unexpected generation");
            inputs.add(content);
            return replies[inputs.size() - 1];
        }
    }

    private static void noImage(JSONObject event, String decision, OnboardGenerator.Photos photos,
                                String... replies) throws Exception {
        Model model = new Model(replies);
        JSONObject result = OnboardGenerator.generate("Generate", event, model, photos);
        JSONObject visual = result.getJSONObject("visual");
        check(decision.equals(visual.getString("decision")), "Expected " + decision + ", got " + visual);
        check(result.getString("text").equals(CODE) && visual.getJSONArray("selected").length() == 0,
                decision + ": no alt source or orphaned credits");
        check(model.inputs.size() == replies.length, decision + ": turn count");
        JSONArray last = model.inputs.get(model.inputs.size() - 1);
        if (!decision.equals("declined")) {
            check(last.length() == 1 && last.getJSONObject(0).getString("text").equals(event.toString()),
                    decision + ": image-free request");
        }
    }

    private static void previewAndSelection() throws Exception {
        JSONObject first = photo(1), chosen = photo(4);
        Model model = new Model(PLAN, CODE + "\nconst shot = 'livephoto:p4';");
        JSONObject result = OnboardGenerator.generate("Generate", event("answered", true), model, query -> {
            check(QUERY.equals(query), "Search sees only the requested subject");
            return new JSONArray().put(first).put(chosen);
        });
        check(model.inputs.size() == 2 && model.inputs.get(0).length() == 1, "Plan then review");
        JSONArray review = model.inputs.get(1);
        check(review.length() == 5, "Event plus two title/preview pairs");
        for (int i = 0; i < 2; i++) {
            JSONObject photo = i == 0 ? first : chosen;
            JSONObject label = new JSONObject(review.getJSONObject(1 + i * 2).getString("text"));
            JSONObject preview = review.getJSONObject(2 + i * 2);
            check(label.getString("id").equals(photo.getString("id")) && label.length() == 2
                    && label.getString("title").equals(photo.getString("title")), "Correct label");
            check(preview.getString("type").equals("image_url") &&
                    preview.getJSONObject("image_url").getString("url").equals(photo.getString("preview")),
                    "Only JPEG preview goes to the model");
        }
        JSONObject visual = result.getJSONObject("visual");
        check(visual.getInt("candidates") == 2 && visual.getJSONArray("selected").length() == 1, "Selection count");
        JSONObject credit = visual.getJSONArray("selected").getJSONObject(0);
        check(credit.similar(new JSONObject(chosen, "id", "author", "source", "title", "license", "licenseUrl")),
                "Only selected attribution, without image bytes");
        String source = result.getString("text");
        check(source.contains(chosen.getString("image")) && !source.contains(first.getString("image"))
                && !source.contains("livephoto:") && source.contains("Author 4") && !source.contains("Author 1"),
                "Bind full image and attribution of the chosen non-first result");
    }

    public static void main(String[] args) throws Exception {
        previewAndSelection();
        String home = "export default function Desktop(props: DesktopProps) { return null; }";
        JSONObject desktop = event("desktop", true);
        try {
            OnboardGenerator.generate("Home", desktop, new Model(home), NO_SEARCH);
            throw new AssertionError("No desktop without confirmed answers");
        } catch (IOException expected) { check("ONBOARD_MISSING_ANSWERS".equals(expected.getMessage()), "Empty setup rejected"); }
        desktop.put("answers", new JSONArray().put(new JSONObject().put("question","q").put("answer","a")));
        JSONObject result = OnboardGenerator.generate("Home", desktop, new Model("{\"query\":\"\"}", home), NO_SEARCH);
        check(result.getString("text").equals(home), "Home is arbitrary RN code, not an onboarding page");
        try {
            OnboardGenerator.generate("Home", desktop, new Model("{\"query\":\"\"}", CODE), NO_SEARCH);
            throw new AssertionError("Setup page accepted as Home");
        } catch (IOException expected) { check("ONBOARD_INVALID_PROGRAM".equals(expected.getMessage()), "Reject wrong surface"); }
        for (Object invalid : new Object[]{false, "true", 1, JSONObject.NULL, null}) {
            noImage(event("initialize", invalid), "disabled", NO_SEARCH, CODE);
        }
        noImage(event("finish", true), "disabled", NO_SEARCH, CODE);
        noImage(event("unknown", true), "disabled", NO_SEARCH, CODE);
        JSONObject start = event("initialize", true);
        noImage(start, "unnecessary", NO_SEARCH, "{\"query\":\"\"}", CODE);
        for (String bad : new String[]{"not json", "{\"query\":\"https://example.test\"}",
                "{\"query\":\"city 123\"}", "{\"query\":\"blue sky\",\"extra\":1}"}) {
            noImage(start, "invalid_query", NO_SEARCH, bad, CODE);
        }
        noImage(start, "unavailable", q -> { throw new IOException("offline"); }, PLAN, CODE);
        noImage(start, "unavailable", q -> { throw new JSONException("invalid response"); }, PLAN, CODE);
        noImage(start, "unavailable", q -> null, PLAN, CODE);
        noImage(start, "no_results", q -> new JSONArray(), PLAN, CODE);
        noImage(start, "no_previews", q -> new JSONArray().put(photo(2).put("preview", "broken")), PLAN, CODE);
        OnboardGenerator.Photos one = q -> new JSONArray().put(photo(2));
        noImage(event("revised", true), "declined", one, PLAN, CODE);
        for (String bad : new String[]{"'livephoto:p1'", "'livephoto:p9'", "'livephoto:p2', 'livephoto:p2'",
                "'https://example.test/image.jpg'", "'file:///tmp/image.jpg'"}) {
            noImage(start, "invalid_selection", one, PLAN, CODE + "\nconst src = [" + bad + "];", CODE);
        }
        try {
            OnboardGenerator.generate("Generate", start, new Model(PLAN), q -> { throw new SecurityException(); });
            throw new AssertionError("Revoked access must abort generation");
        } catch (SecurityException expected) { /* no retry */ }
        System.out.println("PASS OnboardGeneratorTest: " + checks + " checks");
    }
}
