// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A start as the client library writes it, in the form of the wire contract ({@code api/asyncapi.yaml}). */
class StartFormTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DATA = "{\"orderId\":{\"type\":\"String\",\"value\":\"ORD-1\"},"
            + "\"amount\":{\"type\":\"Long\",\"value\":120}}";

    @Test
    void theBodyAndTheMessageIdentityAreInTheirForms() throws Exception {
        StartCommand start = new StartCommand("caller-1", "ORD-2026-000123", DATA, "ORD-2026-000123", "orders.approval", 4);
        assertEquals(List.of(), WireContract.errors("Start", start.body()));
        byte[] headers = JSON.writeValueAsBytes(JSON.createObjectNode().put("Nats-Msg-Id", start.messageId()));
        assertEquals(List.of(), WireContract.errors("StartHeaders", headers));
        JsonNode body = JSON.readTree(start.body());
        assertEquals("ORD-2026-000123", body.get("requestId").asText());
        assertEquals("ORD-2026-000123", body.get("correlationKey").asText());
        assertEquals(JSON.readTree(DATA), body.get("data"));
        assertFalse(body.has("workflow"), "the channel names the workflow");
    }

    @Test
    void aStartWithoutACorrelationKeyLeavesItOut() throws Exception {
        StartCommand start = new StartCommand("caller-1", "r", "{}", "orders.approval", 1);
        assertEquals(List.of(), WireContract.errors("Start", start.body()));
        assertFalse(JSON.readTree(start.body()).has("correlationKey"));
    }

    @Test
    void theDigestIsTheContractsForEachOfItsExamples() throws Exception {
        JsonNode examples = WireContract.spec().path("components").path("messages").path("Start")
                .path("x-message-identity").path("examples");
        assertTrue(examples.size() >= 2);
        for (JsonNode example : examples) {
            JsonNode content = StartCommand.EXACT.readTree(example.path("content").asText());
            assertEquals(example.path("canonical").asText(), Canonical.of(content));
            String key = content.has("correlationKey") ? content.get("correlationKey").asText() : null;
            StartCommand start = new StartCommand("caller-1", "r", content.path("data").toString(), key,
                    content.path("workflow").asText(), 1);
            assertEquals(example.path("digest").asText(), start.digest());
            assertEquals("caller-1:r:" + example.path("digest").asText(), start.messageId());
        }
    }

    @Test
    void theSameContentWrittenAnotherWayHasTheSameMessageIdentity() {
        String one = "{\"b\":{\"type\":\"Long\",\"value\":120},\"a\":{\"type\":\"Double\",\"value\":1.50}}";
        String other = "{ \"a\" : {\"value\":15e-1,\"type\":\"Double\"}, \"b\" : {\"type\":\"Long\",\"value\":1.2E2} }";
        assertEquals(new StartCommand("caller-1", "r", one, "w", 1).messageId(),
                new StartCommand("caller-1", "r", other, "w", 1).messageId());
        assertNotEquals(new StartCommand("caller-1", "r", one, "k", "w", 1).messageId(),
                new StartCommand("caller-1", "r", one, "w", 1).messageId(), "the correlation key is content");
    }

    @Test
    void dataThatIsNotAnObjectOfDataItemsIsRefusedBeforeItIsSent() {
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "[1]", "w", 1).body());
        assertThrows(IllegalArgumentException.class, () -> new StartCommand("caller-1", "r", "not json", "w", 1).body());
    }

    @Test
    void theCanonicalFormSortsByUtf16CodeUnitsAndWritesNumbersByTheirExactValue() throws Exception {
        String smile = new String(Character.toChars(0x1F600));
        String halfwidth = String.valueOf((char) 0xFF61);
        JsonNode keys = StartCommand.EXACT.readTree("{\"" + halfwidth + "\":1,\"" + smile + "\":2,\"a\":3}");
        assertEquals("{\"a\":3,\"" + smile + "\":2,\"" + halfwidth + "\":1}", Canonical.of(keys));
        JsonNode numbers = StartCommand.EXACT.readTree("[0.0,100,120,42,-1.50,0.001,1E+400,-0]");
        assertEquals("[0,1e2,12e1,42,-15e-1,1e-3,1e400,0]", Canonical.of(numbers));
        JsonNode text = StartCommand.EXACT.readTree("\"a\\\"\\\\\\n\\u0007" + smile + "\"");
        assertEquals("\"a\\\"\\\\\\n\\u0007" + smile + "\"", Canonical.of(text));
        assertEquals("[true,false,null]", Canonical.of(StartCommand.EXACT.readTree("[true, false, null]")));
    }
}
