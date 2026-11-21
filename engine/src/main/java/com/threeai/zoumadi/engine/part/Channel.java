// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.util.Arrays;

/**
 * A command's channel, {@code cmd.<part>.<kind>.<sender>} followed for some kinds by a name. The engine reads a
 * command's kind, its sender and a start's workflow or a worker command's job type from the channel, never from the
 * body. Each part's commands take only channels that name a kind and a sender, so every
 * command has both.
 *
 * @param kind   the kind, or null for a token that names no kind this engine decides
 * @param sender the sender, under which the command's outcome is written
 * @param name   what follows the sender — a workflow or a job type, with its dots — or null when nothing does
 */
record Channel(Kind kind, String sender, String name) {

    static Channel of(String subject) {
        String[] tokens = subject.split("\\.");
        String name = tokens.length > 4 ? String.join(".", Arrays.copyOfRange(tokens, 4, tokens.length)) : null;
        return new Channel(Kind.of(tokens[2]), tokens[3], name);
    }

    /**
     * Whether the channel names a kind this engine decides, with what that kind's channel names (check 2 of a
     * command's checks). A start whose channel names no workflow is refused by the start's check 5 instead.
     */
    boolean fits() {
        return kind != null && (kind == Kind.START || kind.named == (name != null));
    }
}
