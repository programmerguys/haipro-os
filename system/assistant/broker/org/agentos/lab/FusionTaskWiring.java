// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

/**
 * Fusion FM-1: connects {@link FusionTaskActions} to the live broker (loaded by name, so the group and its host test
 * never need the classes below). Phone tasks come from {@link TaskBroker#TASKS} with the open question cards of
 * {@link NativeBridge} and the event bus of {@link ProactiveEvents}, minus the background workspace's tasks (the
 * Assistant's {@code background-screen-tasks.json}: that workspace has its own system surface); Mac delegates from
 * {@code HaiproControl.shared().delegates}. The delegate change hook ({@code RemoteNodeBridge.addEventHook}) is added
 * the first time HaiproControl is there, since the Fusion family may load before it.
 */
final class FusionTaskWiring {
    private FusionTaskWiring() {}

    /** {@code <haipro>/fusion-ledger.json}, the ledger's durable book. */
    static FusionLedger.Store store(java.io.File haiproDirectory) throws Exception {
        HaiproStateFile file = new HaiproStateFile(haiproDirectory, "fusion-ledger", FusionLedger.VERSION);
        return new FusionLedger.Store() {
            @Override public org.json.JSONObject load() throws Exception { return file.load(); }
            @Override public void save(org.json.JSONObject state) throws Exception { file.save(state); }
        };
    }

    static void install(FusionTaskActions actions) {
        java.io.File workspace = new java.io.File("/data/user/0/org.agentos.assistant/files/background-screen-tasks.json");
        actions.addSource(new FusionTaskSources.PhoneTasks(TaskBroker.TASKS, NativeBridge::pendingPhoneQuestions,
                NativeBridge::respond, input -> ProactiveEvents.shared().control(input), () -> FusionTaskSources.workspaceTasks(workspace)));
        boolean[] hooked = {false};
        actions.addSource(new FusionTaskSources.MacDelegates(() -> {
            HaiproControl control;
            try { control = HaiproControl.shared(); } catch (java.io.IOException notYet) { return null; }
            synchronized (hooked) {
                if (!hooked[0] && control.remote != null) {
                    control.remote.addEventHook((node, event) -> actions.wake());
                    hooked[0] = true;
                }
            }
            RemoteDelegateManager delegates = control.delegates;
            return delegates == null ? null : delegates.snapshot();
        }));
    }
}
