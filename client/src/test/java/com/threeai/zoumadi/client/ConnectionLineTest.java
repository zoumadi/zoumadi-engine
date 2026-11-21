// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.threeai.zoumadi.client.internal.Send;
import io.nats.client.Nats;
import io.nats.client.Options;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The libraries fit their connection's limit on a line to the credential the program's options carry, since the
 * connection's first line carries it and a grant grows with the parts.
 */
class ConnectionLineTest {

    private static final char[] SEED = "SUAIBDPBAUTWCWBKIO6XHQNINK5FWJW4OHLXC3HQ2KFE4PEJUA44CNHTC4".toCharArray();

    @Test
    void aCredentialLongerThanTheProgramsLimitRaisesItToTheCredentialAndAKibibyte() {
        // A caller's credential for sixteen parts, as the parity environment issues it: 4953 characters.
        Options.Builder program = new Options.Builder().server("nats://localhost:4222")
                .authHandler(Nats.staticCredentials("c".repeat(4953).toCharArray(), SEED));
        assertEquals(4953 + 1024, Send.listening(program).on(program).build().getMaxControlLine());
    }

    @Test
    void aShorterCredentialOrAProgramsLongerLimitIsLeftAsItIs() {
        Options.Builder program = new Options.Builder().server("nats://localhost:4222")
                .authHandler(Nats.staticCredentials("c".repeat(1534).toCharArray(), SEED));
        assertEquals(Options.DEFAULT_MAX_CONTROL_LINE, Send.listening(program).on(program).build().getMaxControlLine());
        Options.Builder longer = new Options.Builder().server("nats://localhost:4222").maxControlLine(64 * 1024)
                .authHandler(Nats.staticCredentials("c".repeat(4953).toCharArray(), SEED));
        assertEquals(64 * 1024, Send.listening(longer).on(longer).build().getMaxControlLine());
        Options.Builder none = new Options.Builder().server("nats://localhost:4222");
        assertEquals(Options.DEFAULT_MAX_CONTROL_LINE, Send.listening(none).on(none).build().getMaxControlLine());
    }
}
