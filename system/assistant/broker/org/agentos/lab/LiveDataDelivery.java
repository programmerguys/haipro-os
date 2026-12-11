// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

/**
 * The phone's delivery for {@code livedata/*} ({@link LiveDataActions}): TakuAgent's {@code files/live_data/bus.json}
 * through the Live Policy Bus file transport (a temporary dot-file with the directory's owner and SELinux label, then
 * a rename), the same primitive FusionFeed uses for {@code files/fusion/feed.json}. Loaded by name so host tests of
 * the family compile without the transport.
 */
final class LiveDataDelivery {
    static final String FILE_ID = "bus";

    private LiveDataDelivery() {}

    static LiveDataActions.Sink sink(String directory) {
        LivePolicyHosts.FileTransport transport = new LivePolicyHosts.FileTransport(
                new LivePolicyHosts.Config("livedata", LivePolicyHosts.FILE, "org.agentos.agent", directory, null),
                LivePolicyHosts.platform(), id -> null);
        return bytes -> LivePolicyHosts.DELIVERED.equals(transport.deliver(FILE_ID, bytes).state);
    }
}
