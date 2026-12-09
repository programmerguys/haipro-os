// SPDX-License-Identifier: Apache-2.0
package com.haipro.runtime;

/**
 * Minimal metadata anchor for the com.haipro.runtime private APEX skeleton.
 * Keeps the module isolated from mainline AOSP framework.jar and services.jar.
 */
public final class HaiproRuntimeInfo {
    public static final String APEX_NAME = "com.haipro.runtime";
    public static final int SCHEMA_VERSION = 1;
    public static final boolean SUPPORTS_REBOOTLESS_UPDATE = true;

    private HaiproRuntimeInfo() {}
}
