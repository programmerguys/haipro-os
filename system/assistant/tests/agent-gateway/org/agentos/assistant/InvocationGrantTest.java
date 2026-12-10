package org.agentos.assistant;

import org.json.JSONObject;

/** The power-key one-shot screenshot grant and the `assistInvocation` `begin` fields it rides on. */
public final class InvocationGrantTest {
    private static final String A = "00000000-0000-4000-8000-0000000000a1";
    private static final String B = "00000000-0000-4000-8000-0000000000b2";

    public static void main(String[] args) throws Exception {
        InvocationGrant grant = new InvocationGrant(true, null);
        check(grant.getPending(), "a fresh grant is pending");
        InvocationGrant held = grant.claim(A);
        check(held != null && A.equals(held.getClaimedBy()) && !held.getPending(), "the first request claims it");
        check(held.claim(A) != null, "the same request (a replay) keeps its claim");
        check(held.claim(B) == null, "a second request cannot take a held grant");
        check(held.release(B) == held && held.settle(B, "notSent") == held, "another request cannot return the grant");
        check(held.release(A).getPending(), "a request that fails before it is sent returns the grant");
        check(held.settle(A, "notSent").getPending(), "a message the runtime did not send returns the grant");
        check(held.settle(A, "unknown") == held, "an unknown delivery keeps the claim for a retry of the same request");
        check(!held.settle(A, "accepted").getAvailable(), "an accepted message spends the grant");
        check(!held.settle(A, "queued").getAvailable(), "a queued message spends the grant");
        check(InvocationGrant.NONE.claim(A) == null, "no grant, nothing to claim");

        long now = 1_000L;
        check(InvocationGrant.validBegin(begin(now)), "plain begin");
        check(InvocationGrant.validBegin(begin(now).put("autoScreenshot", true).put("invocationId", A)), "begin with grant and ID");
        check(InvocationGrant.validBegin(begin(now).put("autoScreenshot", false)), "begin declining the grant");
        check(!InvocationGrant.validBegin(begin(now).put("autoScreenshot", "true")), "autoScreenshot must be a boolean");
        check(!InvocationGrant.validBegin(begin(now).put("invocationId", "not-a-uuid")), "invocationId must be a UUID");
        check(!InvocationGrant.validBegin(begin(now).put("invocationId", 7)), "invocationId must be a string");
        check(!InvocationGrant.validBegin(begin(now).put("extra", 1)), "unknown fields are refused");
        check(InvocationGrant.validBegin(begin(now).put("autoScreenshot", true).put("invocationId", A)
                .put("foreground", "com.xingin.xhs/.index.v2.IndexActivityV2")), "begin latches the app in front");
        check(!InvocationGrant.validBegin(begin(now).put("foreground", 7)), "foreground must be a string");
        check(!InvocationGrant.validBegin(begin(now).put("foreground", "x".repeat(513))), "foreground at most 512 characters");
        check(!InvocationGrant.validBegin(new JSONObject().put("operation", "begin").put("capturedAt", "1")), "capturedAt must be a number");
        check(!InvocationGrant.validBegin(new JSONObject().put("operation", "begin")), "capturedAt is required");
        System.out.println("PASS InvocationGrantTest");
    }

    private static JSONObject begin(long capturedAt) throws Exception {
        return new JSONObject().put("operation", "begin").put("capturedAt", capturedAt);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
