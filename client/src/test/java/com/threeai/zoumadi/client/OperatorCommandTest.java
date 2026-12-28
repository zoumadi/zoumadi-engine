// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The commands the client library writes for callers and operators, in the form of the wire contract
 * ({@code api/asyncapi.yaml}): each one's channel, part, body and headers.
 */
class OperatorCommandTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String FILE = "<?xml version=\"1.0\"?><bpmn:definitions/>";

    private final ZoumadiClient client = ZoumadiClient.offline("operator-1", 4);

    @Test
    void aStartCarriesItsCorrelationKeyAndTheTraceItsProgramGives() throws Exception {
        StartRequest start = client.newStart("orders.approval", "ORD-1")
                .data("{\"amount\":{\"type\":\"Long\",\"value\":120}}").correlationKey("ORD-2026-000123")
                .trace(TRACEPARENT, "vendor=a");
        assertEquals(List.of(), WireContract.errors("Start", start.body()));
        assertEquals("ORD-2026-000123", JSON.readTree(start.body()).get("correlationKey").asText());
        assertEquals("cmd." + start.part() + ".start.operator-1.orders.approval", start.subject());
        assertEquals(new StartCommand("operator-1", "ORD-1", "{\"amount\":{\"type\":\"Long\",\"value\":120}}",
                "ORD-2026-000123", "orders.approval", 4).messageId(), start.headers().getFirst("Nats-Msg-Id"));
        assertEquals(TRACEPARENT, start.headers().getFirst("traceparent"));
        assertEquals("vendor=a", start.headers().getFirst("tracestate"));
        assertEquals(List.of(), WireContract.errors("StartHeaders", headers(start)));
    }

    @Test
    void aStartWithoutTraceCarriesNoTraceHeader() {
        StartRequest start = client.newStart("w", "r");
        assertNull(start.headers().getFirst("traceparent"));
        assertNull(start.headers().getFirst("tracestate"));
    }

    @Test
    void aLoadGoesToPartOneWithItsFiles() throws Exception {
        Request load = client.newLoad(List.of(FILE, FILE + " ")).trace(TRACEPARENT, null);
        assertEquals(1, load.part());
        assertEquals("cmd.1.load.operator-1", load.subject());
        assertEquals(List.of(), WireContract.errors("Load", load.body()));
        assertEquals(2, JSON.readTree(load.body()).get("files").size());
        assertEquals(TRACEPARENT, load.headers().getFirst("traceparent"));
        assertNull(load.headers().getFirst("Nats-Msg-Id"), "only a start carries a message identity");
        assertEquals(List.of(), WireContract.errors("CommandHeaders", headers(load)));
    }

    @Test
    void anInstanceCommandGoesToTheInstancesPartOnItsOwnChannel() throws Exception {
        for (String kind : List.of("retry", "restrict", "lift", "cancel")) {
            Request request = switch (kind) {
                case "retry" -> client.newRetry("3-17-1");
                case "restrict" -> client.newRestrict("3-17-1");
                case "lift" -> client.newLift("3-17-1");
                default -> client.newCancel("3-17-1");
            };
            assertEquals(3, request.part(), kind);
            assertEquals("cmd.3." + kind + ".operator-1", request.subject());
            assertEquals(List.of(), WireContract.errors("InstanceCommand", request.body()));
            assertEquals("3-17-1", JSON.readTree(request.body()).get("instance").asText());
        }
    }

    @Test
    void whatTheWireWouldRefuseIsRefusedBeforeItIsSent() {
        assertThrows(IllegalArgumentException.class, () -> client.newLoad(List.of()));
        assertThrows(IllegalArgumentException.class, () -> client.newLoad(List.of("")));
        assertThrows(IllegalArgumentException.class, () -> client.newRetry("3-17"));
        assertThrows(IllegalArgumentException.class, () -> client.newCancel("0-1-1"));
        assertThrows(IllegalArgumentException.class, () -> client.newLift("3-17-1.x"));
        assertThrows(IllegalArgumentException.class, () -> client.newRestrict("3-17-1").trace("not a trace", null));
        assertThrows(IllegalArgumentException.class, () -> client.newStart("w", "r").trace(null, "vendor=a"));
    }

    @Test
    void anInstanceIsReadUnderTheKeyThatNamesItsWorkflow() {
        assertEquals("rec.3.inst.3-17-1.orders.approval", ZoumadiClient.instanceKey("3-17-1", "orders.approval"));
        assertEquals(3, ZoumadiClient.partOf("3-17-1"));
        assertThrows(IllegalArgumentException.class, () -> ZoumadiClient.instanceKey("3-17-1", "a..b"));
    }

    @Test
    void anOutcomeReadsTheVersionsOfALoadAndTheRefusalsOfAnother() {
        Outcome loaded = Outcome.read(9, ("{\"kind\":\"outcome\",\"command\":9,\"result\":\"CARRIED_OUT\","
                + "\"versions\":[{\"workflow\":\"orders.approval\",\"version\":2}]}").getBytes());
        assertEquals(List.of(new Outcome.Version("orders.approval", 2)), loaded.versions());
        assertEquals(List.of(), loaded.refusals());
        Outcome refused = Outcome.read(10, ("{\"kind\":\"outcome\",\"command\":10,\"result\":\"REFUSED\","
                + "\"code\":\"VAL_BPMN_DIALECT_VIOLATION\",\"reason\":\"r\",\"refusals\":[{\"workflow\":\"a\","
                + "\"code\":\"VAL_BPMN_DIALECT_VIOLATION\",\"reason\":\"r\"},{\"code\":\"VAL_BPMN_PARSE_FAILED\","
                + "\"reason\":\"file 2\"}]}").getBytes());
        assertFalse(refused.carriedOut());
        assertEquals("VAL_BPMN_DIALECT_VIOLATION", refused.code());
        assertEquals(List.of(new Outcome.Refusal("a", "VAL_BPMN_DIALECT_VIOLATION", "r"),
                new Outcome.Refusal(null, "VAL_BPMN_PARSE_FAILED", "file 2")), refused.refusals());
        Outcome started = Outcome.read(17, "{\"kind\":\"outcome\",\"command\":17,\"result\":\"CARRIED_OUT\",\"instance\":\"3-17-1\"}".getBytes());
        assertEquals("3-17-1", started.instance());
    }

    @Test
    void anInstanceReadsItsStateDataIncidentAndFault() throws Exception {
        JsonNode examples = WireContract.spec().path("components").path("messages").path("Instance").path("examples");
        Instance atIncident = null;
        Instance faulted = null;
        for (JsonNode example : examples) {
            Instance instance = Instance.read(JSON.writeValueAsBytes(example.path("payload")));
            if ("at an incident".equals(example.path("name").asText())) atIncident = instance;
            if ("faulted".equals(example.path("name").asText())) faulted = instance;
            if ("active".equals(example.path("name").asText())) {
                assertEquals("3-17-1", instance.id());
                assertEquals("orders.approval", instance.workflow());
                assertEquals(2, instance.version());
                assertEquals("CheckCredit", instance.step());
                assertEquals("ACTIVE", instance.state());
                assertEquals(17, instance.revision());
                assertEquals(example.path("payload").path("data"), JSON.readTree(instance.data()));
                assertEquals("ORD-2026-000123", instance.correlationKey());
                assertNull(instance.incident());
                assertNull(instance.time(), "a step with no time");
            }
            if ("calling and called".equals(example.path("name").asText())) {
                assertEquals("3-17-1", instance.callingInstance());
            }
        }
        assertEquals(new Instance.Incident("BUS_RETRIES_EXHAUSTED", "The failure spent the last try of step CheckCredit",
                "3-17-1-17", "The credit service did not answer", null, null, null, null, null, null, null, null),
                atIncident.incident());
        assertEquals("SYS_FOLD_UNPROCESSABLE", faulted.fault().code());
        assertEquals("FAULTED", faulted.state());
    }

    @Test
    void anExpressionsIncidentReadsItsPathOrItsParameterAndItsExpression() {
        String record = "{\"kind\":\"instance\",\"id\":\"3-17-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                + "\"state\":\"ACTIVE\",\"revision\":17,\"data\":{\"none\":{\"type\":\"Null\",\"value\":null}},\"incident\":{"
                + "\"code\":\"C\",\"reason\":\"r\",";
        String[][] causes = {{"\"path\":\"toManual\",\"expression\":\"${amount > 1000}\"", null, "toManual", null, null,
                "${amount > 1000}"},
                {"\"job\":\"3-17-1-17\",\"input\":\"limit\",\"expression\":\"${!a}\"", "3-17-1-17", null, "limit", null, "${!a}"},
                {"\"job\":\"3-17-1-17\",\"input\":\"limit\"", "3-17-1-17", null, "limit", null, null},
                {"\"job\":\"3-17-1-17\",\"output\":\"total\",\"expression\":\"${!a}\"", "3-17-1-17", null, null, "total", "${!a}"}};
        for (String[] c : causes) {
            byte[] read = (record + c[0] + "}}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Instance instance = Instance.read(read);
            assertEquals(new Instance.Incident("C", "r", c[1], null, null, null, c[2], c[3], c[4], c[5], null, null),
                    instance.incident());
            assertEquals("{\"none\":{\"type\":\"Null\",\"value\":null}}", instance.data());
        }
    }

    @Test
    void anErrorsIncidentReadsTheCallingInstanceThatWasNotAsked() {
        String record = "{\"kind\":\"instance\",\"id\":\"3-17-2\",\"workflow\":\"billing\",\"version\":2,\"step\":\"Lost\","
                + "\"state\":\"ACTIVE\",\"revision\":17,\"data\":{},\"callingInstance\":\"3-17-1\",\"incident\":{"
                + "\"code\":\"BUS_UNHANDLED_BPMN_ERROR\",\"reason\":\"r\",\"errorCode\":\"LOST\"";
        Instance stopped = Instance.read((record + ",\"notAsked\":\"3-17-1\"}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(new Instance.Incident("BUS_UNHANDLED_BPMN_ERROR", "r", null, null, "LOST", null, null, null, null,
                null, "3-17-1", null), stopped.incident());
        assertEquals("3-17-1", stopped.incident().notAsked());
        // An incident whose search asked every instance above names none.
        assertNull(Instance.read((record + "}}").getBytes(java.nio.charset.StandardCharsets.UTF_8)).incident()
                .notAsked());
    }

    @Test
    void anInstanceWhoseStepHasATimeGivesItsTimerEventItsDueMomentAndWhetherItCameDuringARestriction() {
        String record = "{\"kind\":\"instance\",\"id\":\"3-17-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                + "\"state\":\"RESTRICTED\",\"revision\":19,\"data\":{},\"time\":{\"event\":\"TooLate\","
                + "\"due\":\"2027-03-01T13:00:00.5Z\",\"start\":17";
        Instant due = Instant.parse("2027-03-01T13:00:00.500Z");
        assertEquals(new Instance.Time("TooLate", due, false), read(record + "}}").time());
        assertEquals(new Instance.Time("TooLate", due, true), read(record + ",\"come\":true}}").time());
        // The earliest moment the engine writes: what a duration far below zero leads to.
        assertEquals(java.time.LocalDateTime.MIN.toInstant(java.time.ZoneOffset.UTC), read(record.replace(
                "2027-03-01T13:00:00.5Z", "-999999999-01-01T00:00:00Z") + "}}").time().due());
    }

    @Test
    void anIncidentOfATimeThatIsNotUsableNamesItsTimerEventAndItsExpression() {
        String record = "{\"kind\":\"instance\",\"id\":\"3-17-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Pause\","
                + "\"state\":\"ACTIVE\",\"revision\":17,\"data\":{},\"incident\":{\"code\":\"BUS_TIMER_NO_VALUE\","
                + "\"reason\":\"r\",\"timer\":\"Pause\"";
        Instance.Incident incident = read(record + ",\"expression\":\"${due}\"}}").incident();
        assertEquals(new Instance.Incident("BUS_TIMER_NO_VALUE", "r", null, null, null, null, null, null, null, "${due}",
                null, "Pause"), incident);
        assertEquals("Pause", incident.timer());
        // A constant that leads past the last time carries no expression.
        assertNull(read(record + "}}").incident().expression());
    }

    private static Instance read(String record) {
        return Instance.read(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static byte[] headers(Request request) throws Exception {
        var node = JSON.createObjectNode();
        for (String key : request.headers().keySet()) node.put(key, request.headers().getFirst(key));
        return JSON.writeValueAsBytes(node);
    }
}
