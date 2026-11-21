// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import io.nats.client.Options;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine connects to the server beside it alone: the client takes
 * no other server the server names, which it would otherwise try in turn — and a credential every server refuses would
 * then never be refused to the start, its server running on without its engine — and it
 * does not connect again by itself.
 */
class ConnectionOptionsTest {

    @Test
    void theConnectionIsToTheServerBesideTheEngineAloneAndIsNotMadeAgain() {
        Options options = Start.connectionOptions("tls://localhost:4222").build();
        assertEquals(1, options.getServers().size(), options.getServers().toString());
        assertTrue(options.isIgnoreDiscoveredServers(), "no other server the server names is taken");
        assertEquals(0, options.getMaxReconnect());
    }
}
