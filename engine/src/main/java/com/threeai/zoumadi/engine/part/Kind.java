// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

/**
 * The kinds of command the part processor decides, each as its channel names it.
 * A token that names none of them is a kind this engine does not
 * decide.
 */
enum Kind {

    START("start", true),
    RETRY("retry", false),
    RESTRICT("restrict", false),
    LIFT("lift", false),
    CANCEL("cancel", false),
    TAKE("take", true),
    WORKING("working", true),
    DONE("done", true),
    FAILURE("failure", true),
    ERROR("error", true),
    LOAD("load", false),
    WAIT_PASSED("wait-passed", false),
    BOUND_PASSED("bound-passed", false),
    TIME_PASSED("time-passed", false),
    GO_ON("go-on", false);

    /** The kind's token in a channel, after the part. */
    final String token;
    /** Whether the channel names a workflow or a job type after the sender. */
    final boolean named;

    Kind(String token, boolean named) {
        this.token = token;
        this.named = named;
    }

    /** The kind a channel's token names, or null. */
    static Kind of(String token) {
        for (Kind kind : values()) {
            if (kind.token.equals(token)) return kind;
        }
        return null;
    }
}
