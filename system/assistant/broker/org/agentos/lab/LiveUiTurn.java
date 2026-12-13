// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** Per authenticated turn. Only an authorized live_ui worker reads the installed
 * design references. No chat matching, mutable workspace input or model-supplied path. */
final class LiveUiTurn {
    volatile boolean stopped;
    private boolean sentDefaults;
    private static final String ROOT = "assets/skills/haipro-live-os/references/";

    synchronized JSONObject annotate(String action, JSONObject result) throws Exception {
        boolean checked = "preview".equals(action) && "checked".equals(result.optString("outcome"));
        if (stopped || !(checked || "status".equals(action) || "search".equals(action) || "slice".equals(action)))
            return result;

        // An agent can go directly to preview with hashes from a prior turn.
        // Keep advice out of the signed plan, its digest and the checks it reports.
        if (!sentDefaults) sentDefaults = attach(result, "designDefaults", "design.md");
        if (checked) attach(result, "designReview", "design-review.md");
        return result;
    }

    private boolean attach(JSONObject result, String field, String asset) throws Exception {
        String guide;
        try {
            guide = HarnessCatalog.asset(ROOT + asset).trim();
        } catch (Exception missing) {
            // A mixed-version installation must still be able to edit and recover.
            return false;
        }
        if (stopped || guide.isEmpty() || guide.length() > 2048) return false;
        result.put(field, guide);
        return true;
    }
}
