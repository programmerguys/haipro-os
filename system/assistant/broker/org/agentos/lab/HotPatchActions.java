// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import org.json.JSONObject;

/**
 * The {@code hotpatch/*} family of the {@code haipro} op (Live-OS spec §4.3), loaded by {@link LiveOsFamilies}.
 * Everything is served by one resident {@link OnDeviceHotPatchService}; the constructor only records paths, so a
 * broker start never waits on disk here.
 *
 * <table>
 *   <tr><td>{@code hotpatch/status}</td><td>{@code effectiveSnapshot?, receiptBuildId?}</td></tr>
 *   <tr><td>{@code hotpatch/enable}</td><td>— (device key, trust file entry, {@code hot_slots/auto_cut})</td></tr>
 *   <tr><td>{@code hotpatch/kit/install}</td><td>{@code path} (an evolve-kit.zip on the phone)</td></tr>
 *   <tr><td>{@code hotpatch/module/get}</td><td>{@code key}, or {@code query}/{@code limit} to list module keys</td></tr>
 *   <tr><td>{@code hotpatch/apply}</td><td>{@code modules:[{key?, source}]}, {@code remove:[key]}, {@code note}, {@code waitMs}</td></tr>
 *   <tr><td>{@code hotpatch/reset}</td><td>{@code waitMs}</td></tr>
 * </table>
 *
 * <p>Paths can be redirected with the system properties {@code haipro.evolve.root}, {@code haipro.hotpatch.appData}
 * and {@code haipro.hotpatch.trustFile} (host tests, other images).
 */
final class HotPatchActions implements LiveOsFamilies.Family {
    private final OnDeviceHotPatchService service;

    HotPatchActions(File haiproDirectory) {
        this(defaultConfig());
    }

    HotPatchActions(OnDeviceHotPatchService.Config config) {
        this.service = new OnDeviceHotPatchService(config);
    }

    static OnDeviceHotPatchService.Config defaultConfig() {
        OnDeviceHotPatchService.Config config = new OnDeviceHotPatchService.Config();
        String root = System.getProperty("haipro.evolve.root");
        if (root != null && !root.isEmpty()) config.evolveRoot = new File(root);
        String app = System.getProperty("haipro.hotpatch.appData");
        if (app != null && !app.isEmpty()) config.appData = new File(app);
        String trust = System.getProperty("haipro.hotpatch.trustFile");
        if (trust != null && !trust.isEmpty()) config.trustFile = new File(trust);
        return config;
    }

    OnDeviceHotPatchService service() { return service; }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec;
        String actor = callerConversationId == null || callerConversationId.isEmpty() ? null : "agent:" + callerConversationId;
        switch (action) {
            case "hotpatch/status":
                return service.status(args);
            case "hotpatch/enable":
                return service.enable();
            case "hotpatch/kit/install":
                return service.installKit(args.optString("path", ""));
            case "hotpatch/module/get":
                return service.moduleGet(args);
            case "hotpatch/apply":
                return service.apply(args.optJSONArray("modules"), args.optJSONArray("remove"), args.optString("note", ""),
                        args.optLong("waitMs", -1), actor, args);
            case "hotpatch/reset":
                return service.reset(args.optLong("waitMs", -1), actor, args);
            default:
                throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }
}
