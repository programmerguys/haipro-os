// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

/**
 * A refused {@code hotpatch/*} request. The message is {@code CODE: detail}; {@code NativeBridge} passes it to
 * the caller unchanged, so the code is what the Agent and the host CLI branch on.
 */
final class HotPatchRejected extends Exception {
    private static final long serialVersionUID = 1L;
    final String code;

    HotPatchRejected(String code, String detail) {
        super(detail == null || detail.isEmpty() ? code : code + ": " + detail);
        this.code = code;
    }
}
