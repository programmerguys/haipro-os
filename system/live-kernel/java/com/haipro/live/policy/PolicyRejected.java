// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

/**
 * Why a port spec, policy table or trace was refused. {@link #code} is one of the stable strings below; it goes into
 * receipts and logs unchanged, so never rename one. {@link #detail} is for people (a JSON path and a reason).
 *
 * <p>Which code a refusal gets:
 * <ul>
 *   <li>{@code POLICY_JSON_INVALID}: not strict JSON (bad UTF-8, duplicate key, lone surrogate, out-of-range
 *       number, trailing bytes), a field of the wrong JSON type, or a required field missing.</li>
 *   <li>{@code POLICY_TOO_LARGE}: more bytes than the kernel accepts ({@link PolicyParser#MAX_BYTES}).</li>
 *   <li>{@code POLICY_LIMIT}: nesting, string length, or a count (states, flags, rules, ops) over a limit.</li>
 *   <li>{@code POLICY_ARG_INVALID}: the right type but a value outside its domain (a name's syntax, an event or op
 *       argument, a trial mode, two conditions that contradict each other).</li>
 *   <li>The rest name the thing that did not resolve against the port: schema, id, abi, field, state, event, op,
 *       flag, parameter range; {@code POLICY_QUARANTINED} is the host refusing a digest it rolled back before.</li>
 * </ul>
 * Constructed without a stack trace: rejections are expected input, not bugs, and a host may see many.
 */
public final class PolicyRejected extends Exception {
    public static final String JSON_INVALID = "POLICY_JSON_INVALID";
    public static final String TOO_LARGE = "POLICY_TOO_LARGE";
    public static final String SCHEMA_UNSUPPORTED = "POLICY_SCHEMA_UNSUPPORTED";
    public static final String ID_MISMATCH = "POLICY_ID_MISMATCH";
    public static final String PORT_ABI = "POLICY_PORT_ABI";
    public static final String FIELD_UNKNOWN = "POLICY_FIELD_UNKNOWN";
    public static final String STATE_UNKNOWN = "POLICY_STATE_UNKNOWN";
    public static final String EVENT_UNKNOWN = "POLICY_EVENT_UNKNOWN";
    public static final String OP_UNKNOWN = "POLICY_OP_UNKNOWN";
    public static final String FLAG_UNKNOWN = "POLICY_FLAG_UNKNOWN";
    public static final String ARG_INVALID = "POLICY_ARG_INVALID";
    public static final String PARAM_RANGE = "POLICY_PARAM_RANGE";
    public static final String LIMIT = "POLICY_LIMIT";
    public static final String QUARANTINED = "POLICY_QUARANTINED";

    /** Every rejection code, in the order of the spec (§1.3). */
    public static final String[] CODES = {
        JSON_INVALID, TOO_LARGE, SCHEMA_UNSUPPORTED, ID_MISMATCH, PORT_ABI, FIELD_UNKNOWN, STATE_UNKNOWN,
        EVENT_UNKNOWN, OP_UNKNOWN, FLAG_UNKNOWN, ARG_INVALID, PARAM_RANGE, LIMIT, QUARANTINED,
    };

    private static final long serialVersionUID = 1L;

    public final String code;
    public final String detail;

    public PolicyRejected(String code, String detail) {
        super(code + ": " + detail, null, false, false);
        this.code = code;
        this.detail = detail;
    }
}
