// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A start is checked in the order of its checks, and the first check that fails gives the refusal; one that passes
 * binds the latest version of its workflow and stands at its first step. Unless a test says otherwise, every workflow a
 * start names is loaded, its instances standing first at a task.
 */
class StartDecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Head HEAD = new Head("n1", 3L, 6);
    private static final String START = "cmd.1.start.caller-1.invoice";
    // A character outside the Basic Multilingual Plane, which Java holds in two chars.
    private static final String SMILE = new String(Character.toChars(0x1F600));
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);

    @Test
    void check1AStartThatCannotBeReadInItsFormIsRefusedUndecodable() throws Exception {
        for (String body : new String[] {"not json", "[1]", "{\"requestId\":7}", "{\"requestId\":\"r\",\"data\":[]}",
                "{\"requestId\":\"r\",\"data\":{\"amount\":5}}",
                "{\"requestId\":\"r\",\"data\":{\"amount\":{\"type\":5,\"value\":5}}}",
                "{\"requestId\":\"r\",\"data\":{\"amount\":{\"value\":5}}}", "{\"requestId\":\"r\",\"correlationKey\":7}"}) {
            refused(START, body, LIMITS, "VAL_ENVELOPE_UNDECODABLE");
        }
    }

    @Test
    void check2AKindThisEngineDoesNotDecideIsRefusedAsNotSentAsTheKindItSays() throws Exception {
        refused("cmd.1.launch.caller-1.invoice", "{\"requestId\":\"r\"}", LIMITS, "VAL_COMMAND_CARRIER_MISMATCH");
    }

    @Test
    void check3AStartWithoutARequestIdentityIsRefused() throws Exception {
        refused(START, "{\"data\":{}}", LIMITS, "VAL_REQUEST_TOKEN_REQUIRED");
        refused(START, "{\"requestId\":null}", LIMITS, "VAL_REQUEST_TOKEN_REQUIRED");
    }

    @Test
    void check4ARequestIdentityOutsideItsFormIsRefusedUnsafe() throws Exception {
        for (String request : new String[] {"", "ORD 1", "a:b", "x".repeat(257), "sipariş"}) {
            refused(START, "{\"requestId\":" + JSON.writeValueAsString(request) + "}", LIMITS, "VAL_UNSAFE_REQUEST_TOKEN");
        }
        carriedOut(START, "{\"requestId\":\"" + "x".repeat(256) + "\"}", LIMITS);
    }

    @Test
    void check5AStartThatNamesNoWorkflowOrOneBreakingTheNameRuleIsRefusedUnknown() throws Exception {
        refused("cmd.1.start.caller-1", "{\"requestId\":\"r\"}", LIMITS, "BUS_UNKNOWN_PROCESS");
        refused("cmd.1.start.caller-1.invoice@eu", "{\"requestId\":\"r\"}", LIMITS, "BUS_UNKNOWN_PROCESS");
        refused("cmd.1.start.caller-1." + "w".repeat(257), "{\"requestId\":\"r\"}", LIMITS, "BUS_UNKNOWN_PROCESS");
        carriedOut("cmd.1.start.caller-1." + "w".repeat(256), "{\"requestId\":\"r\"}", LIMITS);
    }

    @Test
    void check6ACorrelationKeyOverTheLimitIsRefusedCountedInCharacters() throws Exception {
        refused(START, start("\"correlationKey\":\"" + "k".repeat(256) + "\""), LIMITS, "VAL_CORRELATION_KEY_TOO_LONG");
        carriedOut(START, start("\"correlationKey\":\"" + "k".repeat(255) + "\""), LIMITS);
        // Characters outside the Basic Multilingual Plane count once each, though Java holds each in two chars.
        carriedOut(START, start("\"correlationKey\":\"" + SMILE.repeat(255) + "\""), LIMITS);
        Decision.Limits thousand = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 1000, 1024 * 1024);
        carriedOut(START, start("\"correlationKey\":\"" + "k".repeat(1000) + "\""), thousand);
    }

    @Test
    void check7ADataItemNameWithAControlCharacterOrOneOutsideTheBasicPlaneOrNoneIsRefused() throws Exception {
        for (String name : new String[] {"a\u0001b", "a\u007Fb", "a\u0085b", SMILE, ""}) {
            refused(START, start("\"data\":{" + JSON.writeValueAsString(name) + ":{\"type\":\"String\",\"value\":\"v\"}}"),
                    LIMITS, "VAL_DATA_NAME_INVALID");
        }
        carriedOut(START, start("\"data\":{\"müşteri adı\":{\"type\":\"String\",\"value\":\"v\"}}"), LIMITS);
    }

    @Test
    void check8AValueOfATypeTheProductDoesNotCarryIsRefusedNamingWhatToSendInstead() throws Exception {
        JsonNode integer = refused(START, start("\"data\":{\"n\":{\"type\":\"Integer\",\"value\":1}}"), LIMITS,
                "VAL_VARIABLE_TYPE_UNSUPPORTED");
        assertTrue(integer.get("reason").asText().contains("Integer") && integer.get("reason").asText().contains("Long"),
                integer.get("reason").asText());
        for (String type : new String[] {"Short", "Xml", "Object", "File", "Money"}) {
            refused(START, start("\"data\":{\"n\":{\"type\":\"" + type + "\",\"value\":1}}"), LIMITS,
                    "VAL_VARIABLE_TYPE_UNSUPPORTED");
        }
        // A reason echoes no text the command carries, so a refusal's outcome stays small whatever the command holds.
        JsonNode unknown = refused(START, start("\"data\":{\"" + "n".repeat(40_000) + "\":{\"type\":\""
                + "T".repeat(100_000) + "\",\"value\":1}}"), LIMITS, "VAL_VARIABLE_TYPE_UNSUPPORTED");
        assertTrue(unknown.get("reason").asText().length() < 200, unknown.get("reason").asText().substring(0, 80));
        StringBuilder every = new StringBuilder("\"data\":{");
        for (String type : new String[] {"String", "Long", "Double", "Boolean", "Date", "Json", "Bytes", "Null"}) {
            every.append('"').append(type).append("\":{\"type\":\"").append(type).append("\",\"value\":null},");
        }
        carriedOut(START, start(every.substring(0, every.length() - 1) + "}"), LIMITS);
    }

    @Test
    void check8AValueOutOfItsTypesFormIsRefusedNamingTheItemAndTheForm() throws Exception {
        String[][] out = {{"String", "1"}, {"Long", "\"1\""}, {"Long", "1.5"}, {"Long", "9223372036854775808"},
                {"Double", "\"1.5\""}, {"Double", "true"}, {"Boolean", "\"true\""}, {"Boolean", "1"},
                {"Date", "\"2026-12-15\""}, {"Date", "\"2026-13-15T10:00:00.000+0300\""}, {"Date", "\"2026-02-30T10:00:00.000+0300\""},
                {"Date", "\"2026-12-15T24:00:00.000+0300\""}, {"Date", "1"},
                {"Bytes", "\"a\""}, {"Bytes", "\"YW*=\""}, {"Bytes", "\"Y===\""}, {"Bytes", "1"}, {"Null", "1"},
                {"Null", "\"\""}};
        for (String[] item : out) {
            String reason = refused(START, start("\"data\":{\"due\":{\"type\":\"" + item[0] + "\",\"value\":" + item[1]
                    + "}}"), LIMITS, "VAL_VARIABLE_TYPE_UNSUPPORTED").get("reason").asText();
            assertTrue(reason.startsWith("The data item due is of type " + item[0] + ", and its value is not "), reason);
        }
        assertEquals("The data item due is of type Date, and its value is not a date written as "
                + "yyyy-MM-dd'T'HH:mm:ss.SSSZ or null", refused(START, start("\"data\":{\"due\":{\"type\":\"Date\","
                + "\"value\":\"x\"}}"), LIMITS, "VAL_VARIABLE_TYPE_UNSUPPORTED").get("reason").asText());
        // A name as long as a command holds is cut in the reason.
        assertTrue(refused(START, start("\"data\":{\"" + "n".repeat(40_000) + "\":{\"type\":\"Long\",\"value\":true}}"),
                LIMITS, "VAL_VARIABLE_TYPE_UNSUPPORTED").get("reason").asText().length() < 400);
        String[][] in = {{"String", "\"\""}, {"Long", "-9223372036854775808"}, {"Long", "9223372036854775807"},
                {"Double", "1"}, {"Double", "1.50"}, {"Boolean", "false"}, {"Date", "\"2026-12-15T10:00:00.000+0300\""},
                {"Bytes", "\"\""}, {"Bytes", "\"YQ==\""}, {"Bytes", "\"YWI=\""}, {"Bytes", "\"YWJj\""}, {"Json", "1"},
                {"Json", "[1,{\"a\":null}]"}, {"Json", "\"text\""}, {"Null", "null"}};
        for (String[] item : in) {
            carriedOut(START, start("\"data\":{\"a\":{\"type\":\"" + item[0] + "\",\"value\":" + item[1] + "}}"), LIMITS);
        }
    }

    @Test
    void aStartWhoseFirstStepIsAGatewayMovesOnFromItOrIsIncidentAtIt() throws Exception {
        Step[] steps = {Step.gateway("Gate", List.of(Walk.path("p", "Check", "${a > 1}"), Walk.path("q", "End", null)), "q"),
                Step.task("Check", "check", 3, Duration.ofSeconds(10)), Step.end("End")};
        String[][] rows = {{Walk.number(2), "Check none"}, {Walk.number(1), "End complete none"}, {Walk.text("x"),
                "Gate {\"code\":\"BUS_CONDITION_NO_VALUE\",\"path\":\"p\",\"expression\":\"${a > 1}\"}"}};
        for (String[] row : rows) {
            Walk walk = new Walk(steps);
            walk.start("\"a\":" + row[0]);
            assertEquals(row[1], walk.at() + " " + Walk.incident(walk.instance()));
        }
    }

    @Test
    void check9AStartOverTheCommandLimitIsRefused() throws Exception {
        String body = start("\"data\":{\"t\":{\"type\":\"String\",\"value\":\"" + "x".repeat(200) + "\"}}");
        Decision.Limits small = Decision.Limits.of(body.length() - 1, 512 * 1024, 2048, 255, 1024 * 1024);
        refused(START, body, small, "VAL_PAYLOAD_TOO_LARGE");
        carriedOut(START, body, Decision.Limits.of(body.length(), 512 * 1024, 2048, 255, 1024 * 1024));
    }

    @Test
    void check11AnInstanceOverTheInstanceLimitOrTheLargestRecordIsRefused() throws Exception {
        String body = start("\"data\":{\"t\":{\"type\":\"String\",\"value\":\"" + "x".repeat(200) + "\"}}");
        int data = "{\"t\":{\"type\":\"String\",\"value\":\"\"}}".length() + 200;
        // A start's data is part of its body, so the instance limit, at least the command limit, is set lower here.
        refused(START, body, Decision.Limits.of(body.length(), data - 1, 2048, 255, 1024 * 1024),
                "VAL_VARIABLE_MAP_TOO_LARGE");
        carriedOut(START, body, Decision.Limits.of(body.length(), data, 2048, 255, 1024 * 1024));
        // The instance's record, its data and its own fields, must fit in the largest record the broker takes.
        refused(START, body, new Decision.Limits(256 * 1024, 512 * 1024, 2048, 255, data + 20, 1024 * 1024),
                "VAL_PAYLOAD_TOO_LARGE");
    }

    @Test
    void check10AStartOfAWorkflowWithNoVersionIsRefusedUnknown() throws Exception {
        Decision d = Loaded.start(1, 7, START, "{\"requestId\":\"r\"}", HEAD, LIMITS, Map.of());
        assertEquals("refused", d.result());
        assertEquals(2, d.records().size(), "only the outcome and the head");
        assertEquals("BUS_UNKNOWN_PROCESS", JSON.readTree(d.records().get(0).data()).get("code").asText());
        // The public decision reads nothing, so it finds no workflow loaded.
        Decision unread = Decision.of(1, 7, START, "{\"requestId\":\"r\"}".getBytes(StandardCharsets.UTF_8), HEAD, LIMITS);
        assertEquals("BUS_UNKNOWN_PROCESS", JSON.readTree(unread.records().get(0).data()).get("code").asText());
    }

    @Test
    void aStartReadsTheLatestVersionOfItsWorkflowOnlyWhenItPassesTheChecksBeforeCheck10() {
        assertEquals(Needs.latest(List.of("billing.invoice"), List.of()), Decide.needs(1,
                "cmd.1.start.caller-1.billing.invoice", "{\"requestId\":\"r\"}".getBytes(StandardCharsets.UTF_8), LIMITS));
        Decision.Limits small = Decision.Limits.of(10, 512 * 1024, 2048, 255, 1024 * 1024);
        for (String[] start : new String[][] {{START, "not json"}, {START, "{}"}, {"cmd.1.start.caller-1", "{\"requestId\":\"r\"}"},
                {START, "{\"requestId\":\"r\",\"data\":{\"n\":{\"type\":\"Integer\",\"value\":1}}}"}}) {
            assertEquals(Needs.NOTHING, Decide.needs(1, start[0], start[1].getBytes(StandardCharsets.UTF_8), LIMITS), start[1]);
        }
        assertEquals(Needs.NOTHING, Decide.needs(1, START, "{\"requestId\":\"r\"}".getBytes(StandardCharsets.UTF_8), small));
    }

    @Test
    void aStartBindsTheLatestVersionAndItsJobWaitsAtItsFirstTask() throws Exception {
        Version three = Loaded.version("invoice", 3, Step.task("Check", "check.credit", 5, Duration.ofSeconds(30)),
                Step.end("End"));
        Decision d = Loaded.start(1, 7, START, start("\"data\":{\"amount\":{\"type\":\"Long\",\"value\":5}}"), HEAD, LIMITS,
                Map.of("invoice", three));
        assertEquals("carried out", d.result());
        assertEquals(List.of("rec.1.inst.1-7-1.invoice", "rec.1.job.1-7-1.1-7-1-7.check.credit", "rec.1.out.caller-1.7",
                "rec.1.head"), d.records().stream().map(Record::subject).toList());
        JsonNode instance = JSON.readTree(d.records().get(0).data());
        assertEquals(3, instance.get("version").asLong());
        assertEquals("Check", instance.get("step").asText());
        assertEquals("ACTIVE", instance.get("state").asText());
        JsonNode job = JSON.readTree(d.records().get(1).data());
        assertEquals("{\"kind\":\"job\",\"id\":\"1-7-1-7\",\"instance\":\"1-7-1\",\"workflow\":"
                + "\"invoice\",\"version\":3,\"step\":\"Check\",\"type\":\"check.credit\",\"try\":1,\"triesLeft\":5,\"state\":\"WAITING\",\"revision\":7,\"data\":"
                + "{\"amount\":{\"type\":\"Long\",\"value\":5}}}", job.toString());
        // Its job waits on the channel of its type once the decision is stored.
        assertEquals(1, d.messages().size());
        assertEquals("job.1.check.credit.1-7-1-7", d.messages().get(0).subject());
        assertEquals("1-7-1-7:7", d.messages().get(0).id());
        assertArrayEquals(d.records().get(1).data(), d.messages().get(0).data());
        assertEquals("1-7-1", JSON.readTree(d.records().get(2).data()).get("instance").asText());
        assertEquals(new Head("n1", 3L, 7), d.head());
    }

    @Test
    void aStartWhoseFirstStepIsTheEndIsCompleteAtOnce() throws Exception {
        Decision d = Loaded.start(1, 7, START, "{\"requestId\":\"r\"}", HEAD, LIMITS,
                Map.of("invoice", Loaded.version("invoice", 2, Step.end("Done"))));
        assertEquals(List.of("rec.1.inst.1-7-1.invoice", "rec.1.out.caller-1.7", "rec.1.head"),
                d.records().stream().map(Record::subject).toList());
        JsonNode instance = JSON.readTree(d.records().get(0).data());
        assertEquals("COMPLETE", instance.get("state").asText());
        assertEquals("Done", instance.get("step").asText());
        assertEquals(2, instance.get("version").asLong());
        assertTrue(d.messages().isEmpty());
    }

    @Test
    void aStartWhoseFirstStepIsACallAsksForTheCalledWorkflowsLatestVersionFirst() throws Exception {
        // Read on part one, and the start decided again with it (CallDecisionTest makes the call).
        Decision d = Loaded.start(1, 7, START, "{\"requestId\":\"r\"}", HEAD, LIMITS, Map.of("invoice",
                Loaded.version("invoice", 1, Step.call("Pay", "billing", Step.Binding.LATEST, null), Step.end("End"))));
        assertEquals(List.of("billing"), d.more().latest());
        assertEquals(List.of(), d.records(), "nothing is written before it is read");
    }

    @Test
    void aLatestVersionNotInItsFormIsAnErrorTheEngineDidNotForesee() throws Exception {
        Map<String, Version> unreadable = new HashMap<>();
        unreadable.put("invoice", null);
        Decision d = Loaded.start(1, 7, START, "{\"requestId\":\"r\"}", HEAD, LIMITS, unreadable);
        assertEquals(2, d.records().size(), "no instance is made");
        assertEquals("SYS_FOLD_UNPROCESSABLE", JSON.readTree(d.records().get(0).data()).get("code").asText());
    }

    @Test
    void aFieldWhoseValueIsNullIsTakenAsOneNotCarried() throws Exception {
        Decision d = Loaded.decide(1, 7, START, "{\"requestId\":\"r\",\"data\":null,\"correlationKey\":null}", HEAD,
                LIMITS);
        assertEquals("carried out", d.result());
        JsonNode written = JSON.readTree(d.records().get(0).data());
        assertEquals(0, written.get("data").size());
        assertTrue(!written.has("correlationKey"));
    }

    @Test
    void theFirstCheckThatFailsGivesTheRefusal() throws Exception {
        // 4 before 7, 5 before 6, 6 before 9, 7 before 8, 8 before 9 and 11.
        refused(START, "{\"requestId\":\"\",\"data\":{\"\":{\"type\":\"String\",\"value\":\"v\"}}}", LIMITS,
                "VAL_UNSAFE_REQUEST_TOKEN");
        refused("cmd.1.start.caller-1", start("\"correlationKey\":\"" + "k".repeat(256) + "\""), LIMITS,
                "BUS_UNKNOWN_PROCESS");
        String longKey = start("\"correlationKey\":\"" + "k".repeat(256) + "\"");
        refused(START, longKey, Decision.Limits.of(10, 512 * 1024, 2048, 255, 1024 * 1024), "VAL_CORRELATION_KEY_TOO_LONG");
        refused(START, start("\"data\":{\"\":{\"type\":\"Integer\",\"value\":1}}"), LIMITS, "VAL_DATA_NAME_INVALID");
        refused(START, start("\"data\":{\"n\":{\"type\":\"Integer\",\"value\":1}}"),
                Decision.Limits.of(10, 10, 2048, 255, 1024 * 1024), "VAL_VARIABLE_TYPE_UNSUPPORTED");
        // 9 before 10, and 10 before 11.
        String over = start("\"data\":{\"t\":{\"type\":\"String\",\"value\":\"" + "x".repeat(200) + "\"}}");
        Decision tooLarge = Loaded.start(1, 7, START, over, HEAD, Decision.Limits.of(10, 512 * 1024, 2048, 255, 1024 * 1024),
                Map.of());
        assertEquals("VAL_PAYLOAD_TOO_LARGE", JSON.readTree(tooLarge.records().get(0).data()).get("code").asText());
        Decision unknown = Loaded.start(1, 7, START, over, HEAD, Decision.Limits.of(over.length(), 10, 2048, 255, 1024 * 1024),
                Map.of());
        assertEquals("BUS_UNKNOWN_PROCESS", JSON.readTree(unknown.records().get(0).data()).get("code").asText());
    }

    @Test
    void aStartThatPassesEveryCheckMakesTheInstanceWithItsDataAsCarried() throws Exception {
        Decision d = Loaded.decide(1, 7, "cmd.1.start.caller-1.billing.invoice", start(
                "\"data\":{\"amount\":{\"type\":\"Double\",\"value\":1.10},\"n\":{\"type\":\"Json\",\"value\":123456789012345678901234567890}},"
                        + "\"correlationKey\":\"ORD-1\",\"instance\":\"9-9-9\""), HEAD, LIMITS);
        assertEquals("carried out", d.result());
        assertEquals("rec.1.inst.1-7-1.billing.invoice", d.records().get(0).subject());
        String instance = new String(d.records().get(0).data(), StandardCharsets.UTF_8);
        assertTrue(instance.contains("\"value\":1.10") && instance.contains("123456789012345678901234567890"), instance);
        JsonNode written = JSON.readTree(d.records().get(0).data());
        assertEquals("1-7-1", written.get("id").asText(), "the identity a start carries is not used");
        assertEquals("ORD-1", written.get("correlationKey").asText());
        assertEquals("ACTIVE", written.get("state").asText());
        assertEquals(7, written.get("revision").asLong());
        assertEquals(1, written.get("version").asLong());
        assertEquals("Check", written.get("step").asText());
        JsonNode outcome = JSON.readTree(d.records().get(2).data());
        assertEquals("CARRIED_OUT", outcome.get("result").asText());
        assertEquals("1-7-1", outcome.get("instance").asText());
        assertEquals(new Head("n1", 3L, 7), d.head());
    }

    private static String start(String rest) {
        return "{\"requestId\":\"r\"," + rest + "}";
    }

    private static JsonNode refused(String subject, String body, Decision.Limits limits, String code) throws Exception {
        Decision d = Loaded.decide(1, 7, subject, body, HEAD, limits);
        assertEquals(2, d.records().size(), code + ": only the outcome and the head");
        assertEquals("refused", d.result(), code);
        String sender = subject.split("\\.")[3];
        assertEquals("rec.1.out." + sender + ".7", d.records().get(0).subject());
        JsonNode outcome = JSON.readTree(d.records().get(0).data());
        assertEquals("REFUSED", outcome.get("result").asText());
        assertEquals(code, outcome.get("code").asText(), body);
        assertTrue(!outcome.get("reason").asText().isEmpty(), "a refusal gives its reason");
        assertEquals(new Head("n1", 3L, 7), d.head());
        return outcome;
    }

    private static void carriedOut(String subject, String body, Decision.Limits limits) {
        Decision d = Loaded.decide(1, 7, subject, body, HEAD, limits);
        assertEquals("carried out", d.result(), () -> new String(d.records().get(0).data(), StandardCharsets.UTF_8));
    }
}
