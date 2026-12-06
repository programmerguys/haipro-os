package org.haipro.suite.core;

import org.json.JSONObject;

/**
 * One reply of the Assistant's open-access provider ({@code content://org.agentos.assistant.open-access}).
 * The provider answers {@code {ok:true, result}} inline, {@code {ok:true, resultUri}} when the result is
 * larger than 256 KiB (read once from that URI within 30 s), or {@code {ok:false, code}}.
 */
public final class Envelope {
    public static final String AUTHORITY = "org.agentos.assistant.open-access";
    private static final String CODE = "[A-Z][A-Z0-9_]{2,80}";

    public final boolean ok;
    public final JSONObject result;
    public final String code;
    public final String resultUri;

    private Envelope(boolean ok, JSONObject result, String code, String resultUri) {
        this.ok = ok; this.result = result; this.code = code; this.resultUri = resultUri;
    }

    /** Parses the provider's {@code Bundle.result} string. Anything malformed is {@code SOURCE_UNAVAILABLE}. */
    public static Envelope parse(String raw) {
        if (raw == null || raw.isEmpty()) return failure("SOURCE_UNAVAILABLE");
        JSONObject value;
        try { value = new JSONObject(raw); } catch (Exception malformed) { return failure("SOURCE_UNAVAILABLE"); }
        if (!value.optBoolean("ok")) return failure(code(value.optString("code", value.optString("error"))));
        String uri = value.optString("resultUri");
        if (!uri.isEmpty()) {
            if (!isResultUri(uri)) return failure("SOURCE_UNAVAILABLE");
            return new Envelope(true, null, "", uri);
        }
        JSONObject result = value.optJSONObject("result");
        return new Envelope(true, result == null ? new JSONObject() : result, "", "");
    }

    public static Envelope failure(String code) { return new Envelope(false, null, code(code), ""); }

    /** Only a one-shot result URI on the same authority is followed; nothing else is opened. */
    public static boolean isResultUri(String uri) {
        String prefix = "content://" + AUTHORITY + "/result/";
        if (uri == null || !uri.startsWith(prefix)) return false;
        String token = uri.substring(prefix.length());
        return token.matches("[0-9a-fA-F-]{8,64}");
    }

    /** A machine code as the provider uses it; free text (a stack message) becomes {@code SOURCE_UNAVAILABLE}. */
    public static String code(String raw) {
        return raw != null && raw.matches(CODE) ? raw : "SOURCE_UNAVAILABLE";
    }

    /** True when the user still has to grant this app {@code taku.root} in the App Permission Center. */
    public boolean needsGrant() { return !ok && "PERMISSION_DENIED".equals(code); }
}
