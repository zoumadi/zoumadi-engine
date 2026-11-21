// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import io.nats.client.Nats;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The connection's limit on a line fitted to the engine's credential, which its first line carries and which grows with
 * the parts its grant names; and a server's refusal of a line longer than its control line, which refuses the start.
 */
class ControlLineTest {

    /** The client's own limit on a line, NATS's default. */
    private static final int CLIENT = 4096;

    @Test
    void aCredentialLongerThanTheClientsLimitRaisesItToTheCredentialAndAKibibyte(@TempDir Path directory) throws Exception {
        // The engine's credential for six parts and five engines, as the parity environment issues it: 5203 characters.
        Path credentials = creds(directory, "engine.creds", 5203);
        assertEquals(5203 + 1024, Start.controlLine(Nats.credentials(credentials.toString()), CLIENT));
    }

    @Test
    void aShorterCredentialLeavesTheClientsLimit(@TempDir Path directory) throws Exception {
        // 2000 characters and a kibibyte fit the client's own 4096.
        Path credentials = creds(directory, "engine.creds", 2000);
        assertEquals(CLIENT, Start.controlLine(Nats.credentials(credentials.toString()), CLIENT));
        assertEquals(CLIENT, Start.controlLine(null, CLIENT), "no credential: the server asks for none");
    }

    @Test
    void aServersRefusalOfALongLineIsTheControlLines() {
        assertTrue(Start.controlLineRefused("maximum control line exceeded"));
        assertTrue(Start.controlLineRefused("'Maximum Control Line Exceeded'"));
        assertFalse(Start.controlLineRefused("Authorization Violation"));
        assertFalse(Start.controlLineRefused(null));
    }

    /** A credentials file whose JWT is {@code length} characters, in the form the identity service writes. */
    private static Path creds(Path directory, String name, int length) throws Exception {
        Path file = directory.resolve(name);
        Files.writeString(file, "-----BEGIN NATS USER JWT-----\n" + "e".repeat(length) + "\n------END NATS USER JWT------\n\n"
                + "-----BEGIN USER NKEY SEED-----\nSUAIBDPBAUTWCWBKIO6XHQNINK5FWJW4OHLXC3HQ2KFE4PEJUA44CNHTC4\n"
                + "------END USER NKEY SEED------\n");
        return file;
    }
}
