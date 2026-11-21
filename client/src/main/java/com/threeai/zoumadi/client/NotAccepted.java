// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

/**
 * The broker did not accept the command, and nothing was stored: its room is full
 * ({@code SYS_COMMAND_LOG_CAPACITY_EXHAUSTED}), it refused it for another reason, named by its number
 * ({@code SYS_COMMAND_LOG_BROKER_REFUSAL_<n>}), or its permissions did not accept it
 * ({@code AUTH_PRINCIPAL_NOT_PERMITTED}).
 */
public final class NotAccepted extends Exception {

    private final String code;

    public NotAccepted(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }

    /** The code that names why. */
    public String code() {
        return code;
    }
}
