// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.EnumMap;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** One admitted local author run, measured with a monotonic clock. Only the private task trace
 * receives these counters. The non-overlapping stage totals exclude orchestration and journal I/O.
 * Runner and publication receipts are nested observations, never extra elapsed time or frames. */
final class LiveAuthorTiming {
    enum Stage { MODEL_SETUP, LOCATE, PREPARE, MODEL_REQUEST, TOOL, BEFORE_CONTROL, REPAIR_PREVIEW, TYPE_CHECK, CALLBACK_TEST, PUBLISH, HOST_CHECK, SOURCE_CHECK, AFTER_CONTROL }
    interface Operation<T> { T run() throws Exception; }

    private final LongSupplier clock;
    private final long start;
    private final EnumMap<Stage, Long> durations = new EnumMap<>(Stage.class);
    private final JSONArray calls = new JSONArray();

    LiveAuthorTiming(LongSupplier nanos) {
        clock = nanos;
        start = clock.getAsLong();
    }

    <T> T time(Stage stage, Operation<T> operation) throws Exception {
        long before = clock.getAsLong();
        boolean returned = false;
        T result = null;
        try {
            result = operation.run();
            returned = true;
            return result;
        } finally {
            long duration = clock.getAsLong() - before;
            durations.merge(stage, duration, Long::sum);
            if (stage == Stage.MODEL_REQUEST || stage == Stage.PUBLISH) {
                JSONObject call = new JSONObject().put("stage", stage.name()).put("returned", returned)
                        .put("startMs", ms(before - start)).put("durationMs", ms(duration));
                if (result instanceof JSONObject response) {
                    if (stage == Stage.MODEL_REQUEST) {
                        // A cold first request may also wait for weights. Only the worker knows its
                        // own generation time. A cancelled request has no such measurements.
                        call.put("runner", numbers(response, "elapsed_ms", "prefill_ms", "decode_ms"));
                    } else {
                        // Failure during dry-run has no apply. The apply's commitMs starts inside
                        // the hotpatch service, after compilation. It does not measure presentation.
                        JSONObject preview = response.optJSONObject("previewTiming");
                        if (preview != null) call.put("preview", numbers(preview, "totalMs", "compileMs", "esbuildMs"));
                        if (response.has("checkedPlanDigest")) {
                            call.put("apply", numbers(response, "totalMs", "compileMs", "esbuildMs",
                                    "linkMicros", "signMicros", "deliverMs", "commitMs"));
                        } else {
                            call.put("preview", numbers(response, "totalMs", "compileMs", "esbuildMs"));
                        }
                    }
                }
                calls.put(call);
            }
        }
    }

    private static JSONObject numbers(JSONObject from, String... fields) throws Exception {
        JSONObject safe = new JSONObject();
        for (String key : fields) {
            if (from.opt(key) instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0)
                safe.put(key, n);
        }
        return safe;
    }

    private static double ms(long nanos) { return nanos / 1_000_000.0; }

    JSONObject snapshot() throws Exception {
        JSONObject stages = new JSONObject();
        for (var row : durations.entrySet()) stages.put(row.getKey().name(), ms(row.getValue()));
        return new JSONObject().put("elapsedMs", ms(clock.getAsLong() - start)).put("stagesMs", stages).put("calls", calls);
    }
}
