// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

/**
 * The broker's answer was lost on the way, so the sender cannot know whether the command was stored. It may send the
 * command again: a start takes effect once within the repeat window, a report takes
 * effect at most once, and any other command is decided by the state it finds.
 */
public final class NotKnown extends Exception {

    public NotKnown(Throwable cause) {
        super("the broker's answer was not received", cause);
    }
}
