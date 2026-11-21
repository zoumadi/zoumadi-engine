// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartCommandTest {

    @Test
    void thePartComesFromTheSenderAndTheRequestIdentityAlone() {
        StartCommand a = new StartCommand("caller-1", "order-7", "{\"amount\":1}", "invoice", 8);
        StartCommand b = new StartCommand("caller-1", "order-7", "{\"amount\":2}", "refund", 8);
        assertEquals(a.part(), b.part(), "a start sent again reaches the same part whatever it carries");
        Set<Integer> parts = new HashSet<>();
        for (int k = 0; k < 400; k++) {
            int part = new StartCommand("caller-1", "order-" + k, "{}", "invoice", 8).part();
            assertTrue(part >= 1 && part <= 8, "parts are numbered from 1");
            parts.add(part);
        }
        assertEquals(8, parts.size(), "starts spread over every part");
        assertEquals(1, new StartCommand("caller-1", "order-7", "{}", "invoice", 1).part());
    }

    @Test
    void theChannelNamesThePartTheKindTheSenderAndTheWorkflow() {
        StartCommand start = new StartCommand("caller-1", "order-7", "{}", "invoice", 1);
        assertEquals("cmd.1.start.caller-1.invoice", start.subject());
    }

    @Test
    void theMessageIdentityIsTheSenderTheRequestIdentityAndADigestOfTheContent() {
        StartCommand one = new StartCommand("caller-1", "order-7", "{\"amount\":1}", "invoice", 4);
        StartCommand same = new StartCommand("caller-1", "order-7", "{\"amount\":1}", "invoice", 4);
        StartCommand otherData = new StartCommand("caller-1", "order-7", "{\"amount\":2}", "invoice", 4);
        StartCommand otherWorkflow = new StartCommand("caller-1", "order-7", "{\"amount\":1}", "refund", 4);
        assertEquals(one.messageId(), same.messageId());
        assertNotEquals(one.messageId(), otherData.messageId());
        assertNotEquals(one.messageId(), otherWorkflow.messageId());
        assertTrue(one.messageId().startsWith("caller-1:order-7:"));
    }

    @Test
    void theOutcomeIsKeptUnderTheSenderAndTheCommandsPosition() {
        assertEquals("rec.3.out.caller-1.42", ZoumadiClient.outcomeKey(3, "caller-1", 42));
        assertEquals("PART_3", com.threeai.zoumadi.client.internal.Watch.stream(3));
    }

    @Test
    void aNameThatCannotBeOneTokenOfAChannelIsRefusedBeforeItIsSent() {
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller.1", "r", "{}", "invoice", 1));
        for (String sender : new String[] {"caller 1", "caller*", "caller>", "caller\t1", "caller\r\n1", "caller\u00001",
                ""}) {
            assertThrows(IllegalArgumentException.class, () -> new StartCommand(sender, "r", "{}", "invoice", 1), sender);
        }
        assertEquals("cmd.1.start.billing@eu.invoice", new StartCommand("billing@eu", "r", "{}", "invoice", 1).subject(),
                "a sender's identity is any one token");
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "in voice", 1));
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "invoice", 0));
    }

    @Test
    void aRequestIdentityOutsideItsFormIsRefusedBeforeItIsSent() {
        // A request identity allows no ':', so <sender>:<requestId>:<digest> reads back one way only, even for a sender with a ':'.
        for (String request : new String[] {"", "x".repeat(257), "ORD 1", "b:c", "order\t1"}) {
            assertThrows(IllegalArgumentException.class, () -> new StartCommand("a", request, "{}", "invoice", 1), request);
        }
        assertTrue(new StartCommand("a", "x".repeat(256), "{}", "invoice", 1).messageId().startsWith("a:" + "x".repeat(256) + ":"));
        assertTrue(new StartCommand("a:b", "a/b_c=d.e-f", "{}", "invoice", 1).messageId().startsWith("a:b:a/b_c=d.e-f:"));
    }

    @Test
    void aWorkflowNameInSegmentsJoinedByDotsIsSentWhole() {
        StartCommand start = new StartCommand("caller-1", "r", "{}", "billing.invoice/eu=1", 1);
        assertEquals("cmd.1.start.caller-1.billing.invoice/eu=1", start.subject());
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "billing..invoice", 1));
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", ".invoice", 1));
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "invoice.", 1));
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "billing.*", 1));
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "{}", "x".repeat(257), 1));
    }
}
