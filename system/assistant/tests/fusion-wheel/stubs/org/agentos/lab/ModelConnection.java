// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

/** Host-test stand-in with the real signature; FusionWheelTest stands its own model in and never calls it. */
final class ModelConnection {
    private ModelConnection() {}
    static String model() { return ""; }
}
