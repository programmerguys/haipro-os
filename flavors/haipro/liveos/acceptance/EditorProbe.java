// SPDX-License-Identifier: Apache-2.0
package org.agentos.liveeditprobe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONObject;

/** Snapshot the editor's test IDs without waiting for an idle animation clock or collecting text. */
public final class EditorProbe extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            UiAutomation ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            ui.setServiceInfo(info);
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            JSONObject nodes = new JSONObject();
            collect(root, nodes, 0);
            result.putString("controls", nodes.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Exception failed) {
            result.putString("error", failed.getClass().getSimpleName());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static void collect(AccessibilityNodeInfo node, JSONObject nodes, int depth) throws Exception {
        if (node == null || depth > 80 || !"org.agentos.agent".equals(String.valueOf(node.getPackageName()))) return;
        String key = node.getViewIdResourceName();
        if (node.isVisibleToUser() && key != null && (key.startsWith("live-edit-")
                || key.equals("open-all-tasks") || key.equals("all-tasks-live-edit"))) {
            if (nodes.has(key)) throw new IllegalStateException("ambiguous control");
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            nodes.put(key, new JSONObject().put("bounds", bounds.flattenToString())
                    .put("clickable",node.isClickable()).put("enabled",node.isEnabled())
                    .put("selected",node.isSelected()));
        }
        for (int i = 0; i < node.getChildCount(); i++) collect(node.getChild(i), nodes, depth + 1);
    }
}
