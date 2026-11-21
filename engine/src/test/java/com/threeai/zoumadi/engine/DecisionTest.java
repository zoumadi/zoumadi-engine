// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.engine.part.Decision;
import com.threeai.zoumadi.engine.part.Head;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Decision.Limits LIMITS = new Decision.Limits(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024, 1024 * 1024);

    @Test
    void aStartDecidedWithNothingReadFindsItsWorkflowNotLoadedAndWritesItsOutcomeAndTheHeadLast() throws Exception {
        Decision d = Decision.of(2, 41, "cmd.2.start.caller-1.invoice",
                "{\"requestId\":\"order-7\",\"data\":{\"amount\":{\"type\":\"Long\",\"value\":1}}}".getBytes(StandardCharsets.UTF_8),
                new Head("n1", 17L, 40), LIMITS);
        assertEquals(2, d.records().size());
        assertEquals("refused", d.result());
        assertEquals("rec.2.out.caller-1.41", d.records().get(0).subject());
        assertEquals("rec.2.head", d.records().get(1).subject());
        assertEquals("BUS_UNKNOWN_PROCESS", json(d.records().get(0).data()).get("code").asText());
        assertEquals(new Head("n1", 17L, 41), d.head());
        assertEquals(d.head(), Head.parse(d.records().get(1).data()));
    }

    @Test
    void aStartThatCannotBeReadIsRefusedAndOnlyItsOutcomeAndTheHeadAreWritten() throws Exception {
        Decision d = Decision.of(1, 5, "cmd.1.start.caller-1.invoice", "not json".getBytes(StandardCharsets.UTF_8),
                new Head("n1", 3L, 4), LIMITS);
        assertEquals(2, d.records().size());
        assertEquals("refused", d.result());
        JsonNode outcome = json(d.records().get(0).data());
        assertEquals("REFUSED", outcome.get("result").asText());
        assertEquals("VAL_ENVELOPE_UNDECODABLE", outcome.get("code").asText());
        assertEquals(new Head("n1", 3L, 5), d.head());
    }

    @Test
    void aStartWithoutARequestIdentityIsRefused() throws Exception {
        Decision d = Decision.of(1, 6, "cmd.1.start.caller-1.invoice", "{\"data\":{}}".getBytes(StandardCharsets.UTF_8),
                new Head("n1", 3L, 5), LIMITS);
        assertEquals("VAL_REQUEST_TOKEN_REQUIRED", json(d.records().get(0).data()).get("code").asText());
    }

    @Test
    void aStartOverTheCommandLimitIsRefusedAndMakesNoInstance() throws Exception {
        byte[] body = "{\"requestId\":\"r\",\"data\":{\"text\":{\"type\":\"String\",\"value\":\"0123456789\"}}}".getBytes(StandardCharsets.UTF_8);
        Decision d = Decision.of(1, 7, "cmd.1.start.caller-1.invoice", body, new Head("n1", 3L, 6),
                new Decision.Limits(10, 512 * 1024, 2048, 255, 1024 * 1024, 1024 * 1024));
        assertEquals(2, d.records().size());
        assertEquals("refused", d.result());
        assertEquals("rec.1.out.caller-1.7", d.records().get(0).subject());
        assertEquals("VAL_PAYLOAD_TOO_LARGE", json(d.records().get(0).data()).get("code").asText());
        assertEquals(new Head("n1", 3L, 7), d.head());
    }

    @Test
    void theHeadOfATakeoverNamesItsHolderAndKeepsTheLastCommandDecided() {
        Head before = new Head("n2", 9L, 30);
        Head takeover = before.takenBy("n1");
        assertEquals(new Head("n1", null, 30), takeover);
        assertEquals(takeover, Head.parse(takeover.json()));
        assertEquals(new Head("n1", 77L, 30), takeover.at(77));
        assertTrue(new Head("n1", 77L, 31).equals(Head.parse(new Head("n1", 77L, 31).json())));
        assertNotEquals(new Head("n1", 77L, 31), new Head("n1", 78L, 31), "another takeover's head is not this one's");
        assertFalse(Head.NONE.isHeld());
    }

    private static JsonNode json(byte[] data) throws Exception {
        return JSON.readTree(data);
    }
}
