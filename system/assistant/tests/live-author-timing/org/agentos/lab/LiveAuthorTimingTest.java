// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveAuthorTiming.Stage.*;

/** Synthetic monotonic intervals. This is a recording contract test, never a latency benchmark. */
public final class LiveAuthorTimingTest {
    private static int assertions;
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        assertions++;
    }

    public static void main(String[] args) throws Exception {
        AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 123);
        LiveAuthorTiming timing = new LiveAuthorTiming(clock::get);
        timing.time(MODEL_SETUP, () -> clock.addAndGet(500_000));
        timing.time(LOCATE, () -> clock.addAndGet(250_000));
        timing.time(PREPARE, () -> clock.addAndGet(1_000_000));
        timing.time(TOOL, () -> clock.addAndGet(250_000));
        clock.addAndGet(500_000); // orchestration outside an attributed stage
        JSONObject generated = new JSONObject().put("elapsed_ms", 7).put("decode_ms", 3)
                .put("prefill_ms", 4).put("text", "private-sample");
        check(timing.time(MODEL_REQUEST, () -> {
            clock.addAndGet(10_000_000);
            return generated;
        }) == generated, "unchanged result");
        IOException stop = new IOException("private-error");
        try {
            timing.time(MODEL_REQUEST, () -> { clock.addAndGet(125_000); throw stop; });
            throw new AssertionError("swallowed cancellation");
        } catch (IOException expected) {
            check(expected == stop, "preserves cancellation");
        }
        timing.time(PUBLISH, () -> {
            clock.addAndGet(500_000);
            return new JSONObject().put("outcome", "compile_failed").put("compileMs", 0.25)
                    .put("totalMs", 0.4).put("esbuildMs", -1).put("errors", "private-diagnostic");
        });
        timing.time(PUBLISH, () -> {
            clock.addAndGet(4_000_000);
            return new JSONObject().put("checkedPlanDigest", "private-hash")
                    .put("previewTiming", new JSONObject().put("compileMs", 0.25).put("totalMs", 0.75))
                    .put("compileMs", 0.5).put("esbuildMs", "private-source")
                    .put("totalMs", 3).put("deliverMs", 0.1).put("commitMs", 2)
                    .put("linkMicros", 10).put("signMicros", 15).put("firstFrameMs", 999);
        });
        timing.time(HOST_CHECK, () -> clock.addAndGet(500_000));
        timing.time(SOURCE_CHECK, () -> clock.addAndGet(250_000));
        timing.time(HOST_CHECK, () -> clock.addAndGet(250_000));
        JSONObject record = timing.snapshot();
        JSONObject stages = record.getJSONObject("stagesMs");
        check(record.getDouble("elapsedMs") == 18.125, "elapsed includes unattributed time and survives rollover");
        check(stages.getDouble("MODEL_REQUEST") == 10.125, "failed and returned model calls included");
        check(stages.getDouble("PUBLISH") == 4.5, "publication retries included once");
        check(stages.getDouble("HOST_CHECK") == 0.75 && stages.getDouble("SOURCE_CHECK") == 0.25,
                "host and source confirmation separate");
        check(!stages.has("AFTER_CONTROL"), "no visual evidence invented");
        JSONArray samples = record.getJSONArray("calls");
        check(samples.length() == 4, "request and publication attempts retained");
        check(samples.getJSONObject(0).getDouble("startMs") == 2.5, "relative monotonic offsets");
        check(samples.getJSONObject(0).getJSONObject("runner").getInt("elapsed_ms") == 7,
                "runner timing separate from enclosing latency");
        check(!samples.getJSONObject(1).getBoolean("returned") && !samples.getJSONObject(1).has("runner"),
                "cancelled request has duration, no runner result");
        check(samples.getJSONObject(1).getDouble("durationMs") == 0.125, "submillisecond precision");
        JSONObject failed = samples.getJSONObject(2);
        check(!failed.has("apply") && !failed.getJSONObject("preview").has("esbuildMs"), "failed preview only");
        JSONObject published = samples.getJSONObject(3);
        check(published.getJSONObject("preview").getDouble("compileMs") == 0.25, "preview clock");
        check(published.getJSONObject("apply").getDouble("compileMs") == 0.5, "second compilation");
        check(published.getJSONObject("apply").getDouble("deliverMs") == 0.1
                && published.getJSONObject("apply").getDouble("commitMs") == 2, "delivery and commit separate");
        check(!record.toString().contains("firstFrame") && !record.toString().contains("private-"),
                "no derived frame proxy or sensitive values");
        System.out.println("LiveAuthorTimingTest: " + assertions + " checks passed (synthetic clocks)");
    }
}
