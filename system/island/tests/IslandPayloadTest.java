/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
import com.android.systemui.taku.island.IslandPayload;
import com.android.systemui.taku.island.IslandPayload.Publisher;
import com.android.systemui.taku.island.IslandPayloadReference;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host checks for the Taku Island protocol (taku.island.v2). Android's own JSON stack is covered by IslandParserTests. */
public final class IslandPayloadTest {
    private static final Publisher TAKU = new Publisher("org.agentos.agent", true);
    private static final Publisher NOTEBOOK = new Publisher("org.agentos.notebook", true);
    private static final Publisher THIRD = new Publisher("org.example.delivery", false);
    private static final Publisher FAKE_TAKU = new Publisher("org.agentos.agent", false);
    private static int checks;
    /** Every (payload, publisher) this test parses; the payloads without `fusion` replay through the frozen parser. */
    private static final List<Object[]> corpus = new ArrayList<>();

    private static IslandPayload.Result raw(String json, Publisher publisher) {
        corpus.add(new Object[]{json, publisher});
        return IslandPayload.parse(json, publisher);
    }
    private static IslandPayload.Result v2(JSONObject payload, Publisher publisher) {
        return raw(payload.toString(), publisher);
    }
    private static JSONObject valid(JSONObject payload, Publisher publisher, String what) {
        checks++;
        IslandPayload.Result result = v2(payload, publisher);
        if (!result.isValid()) throw new AssertionError(what + ": " + result.error);
        return result.payload;
    }
    private static void invalid(JSONObject payload, Publisher publisher, String error, String what) {
        checks++;
        IslandPayload.Result result = v2(payload, publisher);
        if (result.isValid() || !error.equals(result.error)) throw new AssertionError(what + ": " + result.error);
    }
    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) throw new AssertionError(what);
    }
    private static JSONObject base() throws Exception {
        return new JSONObject().put("version", 2)
                .put("expanded", new JSONObject().put("template", "basic").put("title", "Order ready"));
    }
    private static JSONObject with(String path, Object value) throws Exception {
        JSONObject payload = base();
        String[] parts = path.split("\\.");
        JSONObject target = payload;
        for (int i = 0; i < parts.length - 1; i++) {
            if (!target.has(parts[i])) target.put(parts[i], new JSONObject());
            target = target.getJSONObject(parts[i]);
        }
        target.put(parts[parts.length - 1], value);
        return payload;
    }

    public static void main(String[] args) throws Exception {
        // Shape, renames and optional capsule.
        valid(base(), THIRD, "card-only activity needs no capsule or category");
        JSONObject full = with("compact", new JSONObject()
                .put("a", new JSONObject().put("type", "icon").put("pic", "logo").put("animate", true).put("progress", .4).put("tint", false))
                .put("b", new JSONObject().put("type", "text").put("text", "A123").put("emphasis", "accent")));
        full.put("tap", "open").put("cardPosition", "below").put("alert", true).put("timeoutS", 43200).put("staleAfterS", 600);
        valid(full, THIRD, "full third-party payload");
        invalid(with("compact", new JSONObject()), THIRD, "empty_compact", "empty compact");
        for (String old : new String[]{"category", "relevance", "bigIsland", "smallIsland", "statusBar", "islandTimeoutS"})
            invalid(with(old, "x"), THIRD, "unknown_field", "v1 field " + old + " is not v2");
        invalid(with("version", 1), THIRD, "number_range", "version is 2");
        invalid(with("timeoutS", 43201), THIRD, "number_range", "12 h cap");
        invalid(with("staleAfterS", 0), THIRD, "number_range", "stale lower bound");
        invalid(with("tap", "toggle"), THIRD, "invalid_enum", "tap enum");
        invalid(with("cardPosition", "auto"), THIRD, "invalid_enum", "cardPosition enum");
        invalid(with("alert", "yes"), THIRD, "expected_boolean", "alert type");

        // Group A and B content.
        invalid(with("compact.a", new JSONObject().put("type", "text").put("text", "x")), THIRD, "invalid_enum", "A holds no text");
        valid(with("compact.a", new JSONObject().put("type", "progress").put("value", 1)), THIRD, "A progress ring");
        for (JSONObject b : new JSONObject[]{
                new JSONObject().put("type", "number").put("value", "12").put("unit", "min"),
                new JSONObject().put("type", "timer").put("startEpochMs", 1),
                new JSONObject().put("type", "countdown").put("endEpochMs", 9007199254740991L),
                new JSONObject().put("type", "progress"),
                new JSONObject().put("type", "icon").put("pic", "wave")})
            valid(with("compact.b", b), THIRD, "B " + b.getString("type"));
        invalid(with("compact.b", new JSONObject().put("type", "text").put("text", "seventeen chars!!")), THIRD, "text_length", "B text cap");
        invalid(with("compact.b", new JSONObject().put("type", "number").put("value", "1a")), THIRD, "invalid_digits", "B digits");
        invalid(with("compact.a", new JSONObject().put("type", "icon").put("pic", "Logo")), THIRD, "invalid_key", "pic key grammar");
        invalid(with("compact.a", new JSONObject().put("type", "icon").put("pic", "logo").put("progress", 2)), THIRD, "number_range", "ring range");

        // Animations: every current system animation is Taku Agent's.
        JSONObject working = new JSONObject().put("type", "animation").put("name", "ai-working");
        valid(with("compact.a", working), TAKU, "Taku Agent working loader");
        invalid(with("compact.a", working), NOTEBOOK, "invalid_animation", "platform app cannot use AI loader");
        invalid(with("compact.a", working), FAKE_TAKU, "invalid_animation", "package name alone is not Taku Agent");
        invalid(with("compact.b", new JSONObject().put("type", "animation").put("name", "confetti")), TAKU, "invalid_animation", "unknown animation");

        // Templates.
        JSONObject assistant = base();
        assistant.getJSONObject("expanded").put("template", "assistant").put("actions", new JSONArray().put("open"))
                .put("assistant", new JSONObject().put("token", "t").put("phase", "message").put("heightDp", 300)
                        .put("suggestions", new JSONArray().put("open")));
        valid(assistant, TAKU, "assistant card for Taku Agent");
        invalid(assistant, NOTEBOOK, "reserved_template", "assistant card reserved");
        invalid(with("expanded.template", "assistant"), THIRD, "reserved_template", "assistant template reserved");
        invalid(with("expanded.template", "progress"), THIRD, "missing_progress", "progress needs progress");
        JSONObject progress = with("expanded.template", "progress");
        progress.getJSONObject("expanded").put("progress", new JSONObject());
        valid(progress, THIRD, "indeterminate progress");
        progress.getJSONObject("expanded").put("progress", new JSONObject().put("type", "progress"));
        invalid(progress, THIRD, "unknown_field", "v2 progress has value only");
        invalid(with("expanded.template", "highlight"), THIRD, "missing_highlight", "highlight needs highlight");
        JSONObject highlight = with("expanded.template", "highlight");
        highlight.getJSONObject("expanded").put("highlight", new JSONObject().put("text", "A123").put("label", "Pickup code"));
        valid(highlight, THIRD, "highlight template");
        highlight.getJSONObject("expanded").getJSONObject("highlight").put("text", "thirteen char");
        invalid(highlight, THIRD, "text_length", "highlight text cap");
        invalid(with("expanded.highlight", new JSONObject().put("text", "A1")), THIRD, "highlight_template_only", "highlight only on its template");
        invalid(with("expanded.template", "text"), THIRD, "invalid_enum", "v1 template names are not v2");

        // Actions: no design limit, a technical bound of 32.
        JSONArray many = new JSONArray();
        for (int i = 0; i < 32; i++) many.put("a" + i);
        valid(with("expanded.actions", many), THIRD, "32 actions");
        invalid(with("expanded.actions", new JSONArray(many.toString()).put("a32")), THIRD, "too_many_actions", "33 actions");
        invalid(with("expanded.actions", new JSONArray().put("go").put("go")), THIRD, "duplicate_action", "unique actions");
        JSONObject primary = with("expanded.actions", new JSONArray().put("go"));
        primary.getJSONObject("expanded").put("primaryAction", "stop");
        invalid(primary, THIRD, "missing_primary_action", "primary must be listed");
        valid(with("expanded.tapAction", "open_order"), THIRD, "tap action outside the chip row");
        invalid(with("expanded.tapAction", "Open"), THIRD, "invalid_key", "tap action key grammar");

        // Accent colour contrast against the card.
        valid(with("expanded.accentColor", "#FF8A3D"), THIRD, "orange accent");
        valid(with("expanded.accentColor", "#ffffff"), THIRD, "lowercase hex");
        invalid(with("expanded.accentColor", "#333333"), THIRD, "low_contrast", "dark accent");
        invalid(with("expanded.accentColor", "orange"), THIRD, "text_length", "named colour");
        invalid(with("expanded.accentColor", "#GG0000"), THIRD, "invalid_color", "hex grammar");

        // Template style: a background colour (a white card) with an accent that contrasts with it.
        valid(with("expanded.backgroundColor", "#FFFFFF"), THIRD, "white card");
        JSONObject white = with("expanded.backgroundColor", "#FFFFFF");
        white.getJSONObject("expanded").put("accentColor", "#0A5BD3");
        valid(white, THIRD, "dark accent on a white card");
        white.getJSONObject("expanded").put("accentColor", "#FF8A3D");
        invalid(white, THIRD, "low_contrast", "accent contrast follows the background");
        invalid(with("expanded.backgroundColor", "white"), THIRD, "text_length", "named background");
        invalid(with("expanded.backgroundColor", "#FFFFFZ"), THIRD, "invalid_color", "background hex grammar");

        // Remote content surfaces stay with platform-signed publishers.
        JSONObject content = with("expanded.content", new JSONObject().put("service", "org.example.delivery/.Card"));
        invalid(content, THIRD, "reserved_content", "third party cannot embed surfaces");
        valid(with("expanded.content", new JSONObject().put("service", "org.agentos.notebook/.Card")), NOTEBOOK, "platform app surface");
        invalid(with("expanded.content", new JSONObject().put("service", "org.example.delivery/.Card")), NOTEBOOK, "foreign_service", "own service only");

        // Reader bounds.
        checks++;
        if (raw("{\"version\":2,\"version\":2,\"expanded\":{}}", THIRD).isValid()) throw new AssertionError("duplicate key");
        checks++;
        if (!"payload_too_large".equals(raw("{\"x\":\"" + "y".repeat(9000) + "\"}", THIRD).error)) throw new AssertionError("size");
        checks++;
        if (!"too_deep".equals(raw("[[[[[[[[[]]]]]]]]]", THIRD).error)) throw new AssertionError("depth");
        checks++;
        if (!"unbalanced_json".equals(raw("{\"version\":2,", THIRD).error)) throw new AssertionError("unbalanced");
        checks++;
        if (!"invalid_payload".equals(raw("{\"version\":2 \"x\":1}", THIRD).error)) throw new AssertionError("malformed");
        checks++;
        if (!"missing_payload".equals(raw(null, THIRD).error)) throw new AssertionError("null");

        // The previous wire version is gone: one protocol only.
        invalid(new JSONObject("{\"version\":1,\"category\":\"progress\",\"bigIsland\":{},\"expanded\":{\"template\":\"text\",\"title\":\"x\"}}"),
                THIRD, "unknown_field", "v1 fields are rejected");
        // The exact shapes Taku Agent posts (IslandPublisherService, OnboardingIsland).
        JSONObject takuCard = new JSONObject().put("version", 2).put("timeoutS", 28800)
                .put("expanded", new JSONObject().put("template", "assistant").put("title", "Taku is working")
                        .put("body", "Building your app").put("steps", new JSONArray())
                        .put("actions", new JSONArray().put("stop").put("open")).put("primaryAction", "open").put("tapAction", "open")
                        .put("assistant", new JSONObject().put("token", "thread:1").put("phase", "working")
                                .put("suggestions", new JSONArray()).put("heightDp", 300)))
                .put("compact", new JSONObject().put("a", working)
                        .put("b", new JSONObject().put("type", "text").put("text", "Building...")));
        valid(takuCard, TAKU, "Taku Agent building card");
        takuCard.remove("compact");
        valid(takuCard, TAKU, "Taku Agent card without a capsule");
        JSONObject onboarding = new JSONObject().put("version", 2).put("timeoutS", 900)
                .put("compact", new JSONObject().put("a", working).put("b", new JSONObject().put("type", "text").put("text", "Signing...")))
                .put("expanded", new JSONObject().put("template", "basic").put("title", "Signing in to ChatGPT")
                        .put("body", "Finish signing in on the ChatGPT page, then Taku continues setup.")
                        .put("actions", new JSONArray().put("open")).put("primaryAction", "open").put("tapAction", "open"));
        valid(onboarding, TAKU, "Taku onboarding signing island");

        // The published schema's examples must pass the production validator.
        JSONObject schema = new JSONObject(new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("../../spec/taku-island-v2.schema.json")), java.nio.charset.StandardCharsets.UTF_8));
        JSONArray examples = schema.getJSONArray("examples");
        for (int i = 0; i < examples.length(); i++) valid(examples.getJSONObject(i), THIRD, "schema example " + i);
        fusion();
        unchanged(examples);
        System.out.println("PASS: " + checks + " island payload checks");
    }

    private static JSONObject fusionPayload(JSONObject fusion) throws Exception {
        return base().put("fusion", fusion);
    }
    private static JSONObject line(String mode, String tone) throws Exception {
        return new JSONObject().put("mode", mode).put("tone", tone);
    }
    private static JSONObject hint(String text, int ms) throws Exception {
        return new JSONObject().put("text", text).put("ms", ms);
    }

    /** FM-C1 (contract 3.9): every legal and illegal shape of the optional `fusion` key. */
    private static void fusion() throws Exception {
        // Legal shapes: each line mode and tone, progress with and without a value, hints, the camera tap target.
        for (String mode : new String[]{"sweep", "progress", "solid", "lit", "off"})
            for (String tone : new String[]{"brand", "green", "error"})
                valid(fusionPayload(new JSONObject().put("line", line(mode, tone))), TAKU, "line " + mode + " " + tone);
        valid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", 0))), TAKU, "progress 0");
        valid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", 1))), TAKU, "progress 1");
        valid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", .37))), TAKU, "progress .37");
        valid(fusionPayload(new JSONObject().put("hint", hint("已完成", 1800))), TAKU, "hint");
        valid(fusionPayload(new JSONObject().put("hint", hint("x".repeat(40), 200).put("plain", true))), TAKU, "hint 40 chars, 200 ms, plain");
        valid(fusionPayload(new JSONObject().put("hint", hint("😀".repeat(40), 6000))), TAKU, "hint counts code points");
        valid(fusionPayload(new JSONObject().put("tapTarget", "camera")), TAKU, "tap target alone");
        JSONObject done = fusionPayload(new JSONObject().put("line", line("lit", "green"))
                .put("hint", hint("回复好了", 1800)).put("tapTarget", "camera"));
        done.put("tap", "expand").put("timeoutS", 15);
        JSONObject parsed = valid(done, TAKU, "done: lit line, hint, camera tap, no capsule");
        check(parsed.toString().equals(done.toString()), "a fusion payload is rendered as posted");
        JSONObject withCapsule = with("compact", new JSONObject().put("a", new JSONObject().put("type", "animation").put("name", "ai-working")));
        withCapsule.put("fusion", new JSONObject().put("line", line("sweep", "brand")));
        valid(withCapsule, TAKU, "line under a capsule");

        // Publisher: Taku Agent only, checked before anything else about the key.
        JSONObject plain = fusionPayload(new JSONObject().put("line", line("sweep", "brand")));
        invalid(plain, NOTEBOOK, "reserved_fusion", "platform app");
        invalid(plain, THIRD, "reserved_fusion", "third party");
        invalid(plain, FAKE_TAKU, "reserved_fusion", "package name alone is not Taku Agent");
        invalid(base().put("fusion", 5), THIRD, "reserved_fusion", "third party learns nothing about the shape");

        // Shape of the key itself.
        invalid(base().put("fusion", 5), TAKU, "expected_object", "fusion is an object");
        invalid(base().put("fusion", new JSONArray()), TAKU, "expected_object", "not an array");
        invalid(fusionPayload(new JSONObject()), TAKU, "empty_fusion", "empty fusion");
        invalid(fusionPayload(new JSONObject().put("glow", true)), TAKU, "unknown_field", "unknown fusion key");
        invalid(fusionPayload(new JSONObject().put("line", line("sweep", "brand")).put("plate", true)), TAKU, "unknown_field", "plate is SystemUI's switch");
        invalid(fusionPayload(new JSONObject().put("tapTarget", "capsule")), TAKU, "invalid_enum", "tap target enum");
        invalid(fusionPayload(new JSONObject().put("tapTarget", true)), TAKU, "expected_string", "tap target type");

        // Line.
        invalid(fusionPayload(new JSONObject().put("line", "sweep")), TAKU, "expected_object", "line is an object");
        invalid(fusionPayload(new JSONObject().put("line", line("sweep", "brand").put("width", 76))), TAKU, "unknown_field", "unknown line key");
        invalid(fusionPayload(new JSONObject().put("line", new JSONObject().put("tone", "brand"))), TAKU, "invalid_payload", "mode required (missing required strings keep the parser's code)");
        invalid(fusionPayload(new JSONObject().put("line", new JSONObject().put("mode", "sweep"))), TAKU, "invalid_payload", "tone required");
        invalid(fusionPayload(new JSONObject().put("line", line("pulse", "brand"))), TAKU, "invalid_enum", "mode enum");
        invalid(fusionPayload(new JSONObject().put("line", line("sweep", "orange"))), TAKU, "invalid_enum", "tone enum");
        invalid(fusionPayload(new JSONObject().put("line", line("sweep", "#FF5A1F"))), TAKU, "invalid_enum", "tone is a name, not a colour");
        invalid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", 1.01))), TAKU, "number_range", "value above 1");
        invalid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", -0.01))), TAKU, "number_range", "value below 0");
        invalid(fusionPayload(new JSONObject().put("line", line("progress", "brand").put("value", "0.5"))), TAKU, "expected_number", "value type");
        checks++;
        String nonfinite = fusionPayload(new JSONObject().put("line", line("progress", "brand"))).toString()
                .replace("\"mode\":\"progress\"", "\"mode\":\"progress\",\"value\":1e999");
        if (!"nonfinite_number".equals(raw(nonfinite, TAKU).error)) throw new AssertionError("nonfinite value");

        // Hint.
        invalid(fusionPayload(new JSONObject().put("hint", "done")), TAKU, "expected_object", "hint is an object");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x".repeat(41), 1800))), TAKU, "text_length", "hint over 40 code points");
        invalid(fusionPayload(new JSONObject().put("hint", hint("😀".repeat(41), 1800))), TAKU, "text_length", "hint over 40 emoji");
        invalid(fusionPayload(new JSONObject().put("hint", hint("", 1800))), TAKU, "text_length", "empty hint");
        invalid(fusionPayload(new JSONObject().put("hint", new JSONObject().put("ms", 1800))), TAKU, "invalid_payload", "hint text required");
        invalid(fusionPayload(new JSONObject().put("hint", new JSONObject().put("text", "x"))), TAKU, "missing_integer", "hint ms required");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x", 199))), TAKU, "number_range", "hint under 200 ms");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x", 6001))), TAKU, "number_range", "hint over 6 s");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x", 1800).put("ms", 1800.5))), TAKU, "expected_integer", "hint ms integer");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x", 1800).put("plain", "yes"))), TAKU, "expected_boolean", "plain type");
        invalid(fusionPayload(new JSONObject().put("hint", hint("x", 1800).put("icon", "check"))), TAKU, "unknown_field", "unknown hint key");

        // Still protocol 2, and the rest of the payload is validated first (its codes are unchanged).
        invalid(fusionPayload(new JSONObject().put("tapTarget", "camera")).put("version", 3), TAKU, "number_range", "version stays 2");
        JSONObject both = fusionPayload(new JSONObject().put("glow", true));
        both.put("timeoutS", 0);
        invalid(both, TAKU, "number_range", "an invalid v2 field reports first");
    }

    /**
     * Contract 3.9 DoD / appendix C: a payload without `fusion` gives byte-for-byte the result the parser gave before
     * FM-C1 (IslandPayloadReference, frozen from 53e5a213): validity, error code and the rendered payload.
     */
    private static void unchanged(JSONArray examples) throws Exception {
        List<Object[]> cases = new ArrayList<>(corpus);
        for (int i = 0; i < examples.length(); i++) cases.add(new Object[]{examples.getJSONObject(i).toString(), THIRD});
        // Deterministic mutations of every object payload: each key dropped, and each key (top level and one level
        // down) replaced by odd values, so the comparison reaches error paths the hand-written cases do not.
        Object[] odd = {JSONObject.NULL, 0, -1, 2.5, "", "x", true, new JSONObject(), new JSONArray()};
        for (Object[] item : new ArrayList<>(cases)) {
            String json = (String) item[0];
            if (json == null || !json.startsWith("{")) continue;
            JSONObject payload;
            try { payload = new JSONObject(json); } catch (Exception unreadable) { continue; }
            for (String key : JSONObject.getNames(payload) == null ? new String[0] : JSONObject.getNames(payload)) {
                JSONObject dropped = new JSONObject(json);
                dropped.remove(key);
                cases.add(new Object[]{dropped.toString(), item[1]});
                for (Object value : odd) cases.add(new Object[]{new JSONObject(json).put(key, value).toString(), item[1]});
                Object inner = payload.get(key);
                if (!(inner instanceof JSONObject) || JSONObject.getNames((JSONObject) inner) == null) continue;
                for (String sub : JSONObject.getNames((JSONObject) inner)) {
                    for (Object value : odd) {
                        JSONObject mutated = new JSONObject(json);
                        mutated.getJSONObject(key).put(sub, value);
                        cases.add(new Object[]{mutated.toString(), item[1]});
                    }
                }
            }
        }
        int compared = 0;
        for (Object[] item : cases) {
            String json = (String) item[0];
            Publisher publisher = (Publisher) item[1];
            if (json != null && json.contains("\"fusion\"")) continue;
            for (Publisher who : new Publisher[]{publisher, TAKU, NOTEBOOK, THIRD, FAKE_TAKU}) {
                IslandPayload.Result now = IslandPayload.parse(json, who);
                IslandPayloadReference.Result before = IslandPayloadReference.parse(json,
                        new IslandPayloadReference.Publisher(who.packageName, who.platform));
                checks++;
                compared++;
                if (now.isValid() != before.isValid() || !java.util.Objects.equals(now.error, before.error)
                        || (now.isValid() && !now.payload.toString().equals(before.payload.toString())))
                    throw new AssertionError("changed without fusion for " + who.packageName + ": " + json
                            + " now=" + (now.isValid() ? now.payload : now.error) + " before=" + (before.isValid() ? before.payload : before.error));
            }
        }
        check(compared > 10000, "the unchanged corpus is the whole suite (" + compared + ")");
        // A pre-FM-C1 parser (today's ROM) rejects every fusion payload whole: why Home gates on capabilities.
        for (Object[] item : corpus) {
            String json = (String) item[0];
            if (json == null || !json.contains("\"fusion\"")) continue;
            checks++;
            IslandPayloadReference.Result before = IslandPayloadReference.parse(json, new IslandPayloadReference.Publisher(IslandPayload.TAKU_PACKAGE, true));
            if (before.isValid()) throw new AssertionError("old ROM accepted fusion: " + json);
        }
    }
}
