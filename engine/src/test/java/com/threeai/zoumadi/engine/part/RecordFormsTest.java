// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.Step;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The records a decision writes, in the forms of the wire contract.
 * A start's workflow is loaded, and its instances stand first at a task.
 */
class RecordFormsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Decision.Limits LIMITS = new Decision.Limits(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024, 1024 * 1024);
    private static final String DATA = "{\"orderId\":{\"type\":\"String\",\"value\":\"ORD-1\"},"
            + "\"amount\":{\"type\":\"Double\",\"value\":1.10},"
            + "\"note\":{\"type\":\"String\",\"value\":null},"
            + "\"order\":{\"type\":\"Json\",\"value\":{\"lines\":[1,2.50],\"total\":123456789012345678901234567890}}}";

    @Test
    void aStartCarriedOutWritesItsInstanceItsJobItsOutcomeAndTheHeadInTheirForms() {
        Decision d = start(3, 17, "{\"requestId\":\"ORD-1\",\"data\":" + DATA + ",\"correlationKey\":\"ORD-2026-000123\"}");
        assertEquals(4, d.records().size());
        assertEquals(List.of(), WireContract.errors("Instance", d.records().get(0).data()));
        assertEquals(List.of(), WireContract.errors("Job", d.records().get(1).data()));
        assertEquals(List.of(), WireContract.errors("Outcome", d.records().get(2).data()));
        assertEquals(List.of(), WireContract.errors("Head", d.records().get(3).data()));
    }

    @Test
    void theRecordsOfAnOperatorsDecisionsAreInTheirForms() {
        String instance = "{\"kind\":\"instance\",\"id\":\"3-17-1\",\"workflow\":\"orders.approval\",\"version\":2,"
                + "\"step\":\"Check\",\"state\":\"ACTIVE\",\"revision\":20,\"data\":" + DATA + ",\"incident\":{\"code\":"
                + "\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"The failure spent the last try of step Check\",\"job\":\"3-17-1-20\"}}";
        String job = "{\"kind\":\"job\",\"id\":\"3-17-1-20\",\"instance\":\"3-17-1\",\"workflow\":\"orders.approval\",\"version\":2,\"step\":\"Check\",\"type\":\"check\","
                + "\"try\":3,\"triesLeft\":0,\"state\":\"INCIDENT\",\"revision\":30,\"data\":" + DATA + ",\"incident\":"
                + "{\"code\":\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"r\",\"failureText\":\"t\"}}";
        Found found = new Found(new Found.Read("rec.3.inst.3-17-1.orders.approval", bytes(instance)),
                new Found.Read("rec.3.job.3-17-1.3-17-1-20.check", bytes(job)));
        Version orders = Loaded.version("orders.approval", 2, Step.task("Check", "check", 3,
                java.time.Duration.ofSeconds(10)), Step.end("End"));
        Steps three = (workflow, version) -> orders;
        for (String kind : List.of("retry", "cancel")) {
            Decision d = Decide.of(3, 41, "cmd.3." + kind + ".operator-1", bytes("{\"instance\":\"3-17-1\"}"),
                    new Head("n1", 3L, 40), LIMITS, found, three);
            assertEquals(4, d.records().size(), kind);
            assertEquals(List.of(), WireContract.errors("Instance", d.records().get(0).data()), kind);
            assertEquals(List.of(), WireContract.errors("Job", d.records().get(1).data()), kind);
            assertEquals(List.of(), WireContract.errors("Outcome", d.records().get(2).data()), kind);
        }
        // An instance whose record cannot be read is Faulted with its identity, its workflow and empty data.
        Decision faulted = Decide.of(3, 41, "cmd.3.restrict.operator-1", bytes("{\"instance\":\"3-17-1\"}"),
                new Head("n1", 3L, 40), LIMITS, new Found(new Found.Read("rec.3.inst.3-17-1.orders.approval",
                        bytes("not json")), null), three);
        assertEquals(List.of(), WireContract.errors("Instance", faulted.records().get(0).data()));
        assertEquals(List.of(), WireContract.errors("Outcome", faulted.records().get(1).data()));
        assertFalse(WireContract.errors("Instance", bytes("{\"kind\":\"instance\",\"id\":\"3-17-1\",\"workflow\":\"w\","
                + "\"state\":\"ACTIVE\",\"revision\":20,\"data\":{}}")).isEmpty(), "an instance not Faulted has a version and a step");
    }

    @Test
    void theInstanceIsNamedByItsPartAndItsStartsPositionAndItsRevisionIsThatPosition() throws Exception {
        Decision d = start(3, 17, "{\"requestId\":\"ORD-1\",\"correlationKey\":\"ORD-2026-000123\"}");
        assertEquals("rec.3.inst.3-17-1.orders.approval", d.records().get(0).subject());
        JsonNode instance = JSON.readTree(d.records().get(0).data());
        assertEquals("instance", instance.get("kind").asText());
        assertEquals("3-17-1", instance.get("id").asText());
        assertEquals(17, instance.get("revision").asLong());
        assertEquals("ACTIVE", instance.get("state").asText());
        assertEquals("ORD-2026-000123", instance.get("correlationKey").asText());
        assertEquals("{}", instance.get("data").toString(), "a start with no data makes an instance with none");
        JsonNode outcome = JSON.readTree(d.records().get(2).data());
        assertEquals("CARRIED_OUT", outcome.get("result").asText());
        assertEquals(17, outcome.get("command").asLong());
        assertEquals("3-17-1", outcome.get("instance").asText());
    }

    @Test
    void theDataIsCarriedAsTheSameJsonValueWithItsNumbersExactly() {
        Decision d = start(3, 17, "{\"requestId\":\"ORD-1\",\"data\":" + DATA + "}");
        String instance = new String(d.records().get(0).data(), StandardCharsets.UTF_8);
        assertTrue(instance.contains("\"data\":" + DATA), instance);
    }

    @Test
    void aRefusedStartWritesItsOutcomeWithItsCodeAndReason() throws Exception {
        String over = "{\"requestId\":\"r\",\"data\":{\"t\":{\"type\":\"String\",\"value\":\"0123456789\"}}}";
        List<String> codes = List.of("VAL_ENVELOPE_UNDECODABLE", "VAL_REQUEST_TOKEN_REQUIRED", "VAL_PAYLOAD_TOO_LARGE");
        List<String> bodies = List.of("not json", "{\"data\":{}}", over);
        for (int k = 0; k < bodies.size(); k++) {
            Decision d = Decision.of(1, 7, "cmd.1.start.caller-1.invoice", bodies.get(k).getBytes(StandardCharsets.UTF_8),
                    new Head("n1", 3L, 6), new Decision.Limits(40, 512 * 1024, 2048, 255, 1024 * 1024, 1024 * 1024));
            assertEquals(2, d.records().size(), "only the outcome and the head");
            assertEquals(List.of(), WireContract.errors("Outcome", d.records().get(0).data()));
            JsonNode outcome = JSON.readTree(d.records().get(0).data());
            assertEquals("REFUSED", outcome.get("result").asText());
            assertEquals(codes.get(k), outcome.get("code").asText());
            assertFalse(outcome.get("reason").asText().isBlank());
        }
    }

    @Test
    void aHeadIsInItsFormBeforeAndAfterItsTakeoverIsKnown() {
        assertEquals(List.of(), WireContract.errors("Head", new Head("n1", null, 30).json()));
        assertEquals(List.of(), WireContract.errors("Head", new Head("n1", 77L, 31).json()));
    }

    @Test
    void aTimeRecordIsInItsFormAsRunningAndAsEnded() throws Exception {
        for (String due : List.of("2027-03-01T12:00:00Z", "2027-03-01T12:00:00.123456789Z",
                java.time.Instant.parse("-0005-01-01T00:00:00Z").toString(),
                java.time.LocalDateTime.MIN.toInstant(java.time.ZoneOffset.UTC).toString())) {
            for (boolean running : new boolean[] {true, false}) {
                Record record = TimeRecord.of(3, "3-17-1", Forms.JSON.createObjectNode().put("event", "Late")
                        .put("due", due).put("start", 17), running);
                assertEquals("rec.3.time.3-17-1.17", record.subject());
                assertEquals(List.of(), WireContract.errors("TimeRecord", record.data()), due);
                org.junit.jupiter.api.Assertions.assertTrue(Forms.moment(due), due);
            }
        }
    }

    @Test
    void theContractRefusesARecordOutOfItsForm() {
        byte[] instance = ("{\"kind\":\"instance\",\"id\":\"3-17\",\"workflow\":\"orders.approval\",\"state\":\"Active\","
                + "\"revision\":1,\"data\":{\"amount\":1}}").getBytes(StandardCharsets.UTF_8);
        // Its version and step left out of the required fields, so that only the three out of their forms are counted.
        assertEquals(3, WireContract.errors("Instance", instance, "version", "step").size(),
                "an identity, a state and a data value out of their forms");
        byte[] outcome = "{\"kind\":\"outcome\",\"command\":5,\"result\":\"REFUSED\",\"code\":\"VAL_ENVELOPE_UNDECODABLE\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertFalse(WireContract.errors("Outcome", outcome).isEmpty(), "a refusal without its reason");
        // A job carries its error while it is Error caught, and in no other state.
        String job = "{\"kind\":\"job\",\"id\":\"3-17-1-20\",\"instance\":\"3-17-1\",\"workflow\":\"orders\",\"version\":2,"
                + "\"step\":\"Check\",\"type\":\"check\",\"try\":1,\"triesLeft\":3,\"state\":\"%s\",\"revision\":30,\"data\":{}%s}";
        String error = ",\"error\":{\"errorCode\":\"X\"}";
        assertEquals(List.of(), WireContract.errors("Job", bytes(String.format(job, "ERROR_CAUGHT", error))));
        assertFalse(WireContract.errors("Job", bytes(String.format(job, "ERROR_CAUGHT", ""))).isEmpty());
        assertFalse(WireContract.errors("Job", bytes(String.format(job, "DONE", error))).isEmpty());
    }

    private static Decision start(int part, long position, String body) {
        return Loaded.decide(part, position, "cmd." + part + ".start.caller-1.orders.approval", body,
                new Head("n1", 12L, position - 1), LIMITS);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
