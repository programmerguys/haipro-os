package org.agentos.lab;

import android.os.SystemClock;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** One QA event. All model turns, image selection and retrieval run on this AVD. */
public final class Generate {
    public static void main(String[] args) throws Exception {
        JSONObject result = run(new File(args[0]), new File(args[1]), System.in.readAllBytes());
        System.out.println("OUTPUT " + result);
        System.exit(0);
    }

    static JSONObject run(File executable, File base, byte[] event) throws Exception {
        long start = SystemClock.elapsedRealtime();
        JSONArray calls = new JSONArray();
        JSONObject result;
        try (AndroidAgy agy = new AndroidAgy(executable, new File(base, "home"), new File(base, "work"))) {
            JSONObject request = new JSONObject(new String(event, StandardCharsets.UTF_8));
            result = OnboardGenerator.generate(request.getString("instructions"), request.getJSONObject("event"),
                    (instructions, parts) -> {
                        calls.put("model:" + parts.length());
                        return agy.complete(instructions, parts);
                    }, query -> {
                        calls.put("search:" + query);
                        JSONArray photos = OnboardPhotos.search(query);
                        calls.put("found:" + photos.length());
                        return photos;
                    });
        } catch (Exception error) {
            // Neither a raw protocol error nor an input fragment should reach the host's logs.
            String code = error.getMessage();
            String reason = "ONBOARD_" + error.getClass().getSimpleName().toUpperCase(java.util.Locale.ROOT)
                    + (calls.length()==0 ? "_INIT" : calls.length()==1 ? "_FIRST" : "_NEXT");
            result = new JSONObject().put("error", code != null && code.matches("(AGY|ONBOARD)_[A-Z_]+")
                    ? code : reason);
        }
        result.put("ms", SystemClock.elapsedRealtime() - start).put("calls", calls);
        return result;
    }
}
