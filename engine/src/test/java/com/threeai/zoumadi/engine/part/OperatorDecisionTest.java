// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.Step;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retry, restrict, lift and cancel, for each state of the instance, with the checks of a command, and an instance
 * Faulted by a record the engine cannot read.
 */
class OperatorDecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Head HEAD = new Head("n1", 3L, 40);
    private static final long AT = 41;
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final String INSTANCE = "1-7-1";
    private static final String JOB = "1-7-1-20";
    private static final String INSTANCE_SUBJECT = "rec.1.inst.1-7-1.orders.approval";
    private static final String JOB_SUBJECT = "rec.1.job.1-7-1.1-7-1-20.check.credit";
    /** Every service task gives three tries. */
    private static final Version ORDERS = Loaded.version("orders.approval", 2,
            Step.task("Check", "check.credit", 3, Duration.ofSeconds(10)), Step.end("End"));
    private static final Steps STEPS = (workflow, version) -> ORDERS;

    // ---- retry ----------------------------------------------------------------------------------------------------

    @Test
    void aRetryOfAnActiveInstanceWhoseStepHasAnIncidentMakesItsJobWaitingOnANewTryWithTheWorkflowsTries() throws Exception {
        Decision d = decide("retry", instance("ACTIVE", ",\"incident\":{\"code\":\"BUS_RETRIES_EXHAUSTED\","
                + "\"reason\":\"The failure spent the last try of step Check\",\"job\":\"1-7-1-20\"}"), job("INCIDENT", 2, 0,
                ",\"incident\":{\"code\":\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"r\",\"failureText\":\"t\"}"));
        assertCarriedOut(d, 4);
        JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
        assertEquals("ACTIVE", instance.get("state").asText());
        assertFalse(instance.has("incident"), "the step's incident is gone");
        assertEquals(AT, instance.get("revision").asLong());
        assertEquals(42, instance.get("data").get("amount").get("value").asInt(), "no command changes the data");
        JsonNode job = record(d, 1, JOB_SUBJECT);
        assertEquals("WAITING", job.get("state").asText());
        assertEquals(3, job.get("try").asInt(), "a retry begins a new try");
        assertEquals(3, job.get("triesLeft").asInt(), "with the tries the workflow gives");
        assertFalse(job.has("incident"));
        assertEquals(AT, job.get("revision").asLong());
    }

    @Test
    void aRetryIsRefusedByEveryOtherStateOfTheInstance() throws Exception {
        String incident = ",\"incident\":{\"code\":\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"r\",\"job\":\"1-7-1-20\"}";
        refused(decide("retry", instance("ACTIVE", ""), job("WAITING", 1, 3, "")), "BUS_INVALID_STATE");
        refused(decide("retry", instance("RESTRICTED", incident), job("INCIDENT", 1, 0, "")), "RES_INSTANCE_RESTRICTED");
        refused(decide("retry", instance("RESTRICTED", ""), job("WAITING", 1, 3, "")), "RES_INSTANCE_RESTRICTED");
        for (String state : List.of("COMPLETE", "TERMINATED", "FAULTED")) {
            refused(decide("retry", instance(state, ""), null), "BUS_INVALID_STATE");
        }
    }

    @Test
    void aReasonNamesTheStateAsTheSpecGivesItWhateverTheMachinesLanguage() throws Exception {
        // In Turkish a capital I becomes a dotless ı when made small; a reason is the product's text, not the
        // machine's.
        java.util.Locale before = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
            Decision d = decide("retry", instance("TERMINATED", ""), null);
            refused(d, "BUS_INVALID_STATE");
            assertEquals("The instance is Terminated",
                    JSON.readTree(d.records().get(0).data()).get("reason").asText());
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    // ---- restrict and lift ----------------------------------------------------------------------------------------

    @Test
    void aRestrictStopsAnActiveInstanceAndLeavesItsJobAsItIs() throws Exception {
        Decision d = decide("restrict", instance("ACTIVE", ""), null);
        assertCarriedOut(d, 3);
        assertEquals("RESTRICTED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
        for (String state : List.of("RESTRICTED", "COMPLETE", "TERMINATED", "FAULTED")) {
            refused(decide("restrict", instance(state, ""), null), "BUS_INVALID_STATE");
        }
    }

    @Test
    void aLiftMovesARestrictedInstanceAgainAndItsWaitingOrTakenJobIsWaitingWithNoTrySpent() throws Exception {
        for (String state : List.of("WAITING", "IN_PROCESSING")) {
            Decision d = decide("lift", instance("RESTRICTED", ""), job(state, 2, 2, ""));
            assertCarriedOut(d, 4);
            assertEquals("ACTIVE", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
            JsonNode job = record(d, 1, JOB_SUBJECT);
            assertEquals("WAITING", job.get("state").asText(), state);
            assertEquals(2, job.get("try").asInt(), "no try is spent");
            assertEquals(2, job.get("triesLeft").asInt());
            assertEquals(AT, job.get("revision").asLong(), "written again, so that it is given anew");
        }
        for (String state : List.of("INCIDENT", "RETRY_WAITING")) {
            Decision d = decide("lift", instance("RESTRICTED", ""), job(state, 2, 1, ""));
            assertCarriedOut(d, 3);
            assertEquals("ACTIVE", record(d, 0, INSTANCE_SUBJECT).get("state").asText(), "an incident stays until a retry");
        }
        assertCarriedOut(decide("lift", instance("RESTRICTED", ""), null), 3);
        for (String state : List.of("ACTIVE", "COMPLETE", "TERMINATED", "FAULTED")) {
            refused(decide("lift", instance(state, ""), null), "BUS_INVALID_STATE");
        }
    }

    // ---- cancel ---------------------------------------------------------------------------------------------------

    @Test
    void aCancelEndsARootThatHasNotEndedAndCancelsItsOpenJob() throws Exception {
        for (String state : List.of("ACTIVE", "RESTRICTED", "FAULTED")) {
            for (String job : List.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "INCIDENT")) {
                Decision d = decide("cancel", instance(state, ""), job(job, 1, 2, ""));
                assertCarriedOut(d, 4);
                assertEquals("TERMINATED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
                assertEquals("CANCELLED", record(d, 1, JOB_SUBJECT).get("state").asText(), state + " " + job);
                assertFalse(record(d, 1, JOB_SUBJECT).has("incident"), "a Cancelled job carries no incident");
                assertFalse(record(d, 1, JOB_SUBJECT).has("wait"), "the wait is kept only while the job is Retry waiting");
                assertEquals(List.of(), WireContract.errors("Job", d.records().get(1).data()), state + " " + job);
            }
        }
        // The latest job is a finished job of an earlier step: it stays as it is.
        Decision d = decide("cancel", instance("ACTIVE", ""), job("DONE", 1, 3, "").replace("\"Check\"", "\"Earlier\""));
        assertCarriedOut(d, 3);
        assertCarriedOut(decide("cancel", instance("ACTIVE", ""), null), 3);
    }

    @Test
    void aCancelOfACalledOrEndedInstanceIsRefused() throws Exception {
        refused(decide("cancel", instance("ACTIVE", ",\"callingInstance\":\"1-3-1\""), null), "BUS_INVALID_STATE");
        for (String state : List.of("COMPLETE", "TERMINATED")) {
            refused(decide("cancel", instance(state, ""), null), "BUS_INVALID_STATE");
        }
    }

    // ---- The command's checks ---------------------------------------------------------------------------------------

    @Test
    void anOperatorCommandIsCheckedAsDm12SaysInItsOrder() throws Exception {
        refused(decide("cmd.1.retry.operator-1", "not json", null, null), "VAL_ENVELOPE_UNDECODABLE");
        refused(decide("cmd.1.retry.operator-1", "{\"instance\":7}", null, null), "VAL_ENVELOPE_UNDECODABLE");
        refused(decide("cmd.1.retry.operator-1", "{\"instance\":\"1-7\"}", null, null), "VAL_ENVELOPE_UNDECODABLE");
        refused(decide("cmd.1.retry.operator-1.extra", "{\"instance\":\"1-7-1\"}", null, null),
                "VAL_COMMAND_CARRIER_MISMATCH");
        refused(decide("cmd.1.retry.operator-1", "{}", null, null), "VAL_REQUIRED_FIELD");
        refused(decide("cmd.1.cancel.operator-1", "{\"instance\":\"1-7-1\"}", null, null), "RES_NOT_FOUND");
        refused(decide("cmd.1.cancel.operator-1", "{\"instance\":\"2-7-1\"}", null, null), "RES_NOT_FOUND");
        String large = "{\"instance\":\"1-7-1\",\"note\":\"" + "x".repeat(300) + "\"}";
        Decision.Limits small = Decision.Limits.of(100, 512 * 1024, 2048, 255, 1024 * 1024);
        refused(Decide.of(1, AT, "cmd.1.restrict.operator-1", bytes(large), HEAD, small,
                new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance("ACTIVE", ""))), null), STEPS), "VAL_PAYLOAD_TOO_LARGE");
        // Check 8 comes before check 10.
        refused(Decide.of(1, AT, "cmd.1.restrict.operator-1", bytes(large), HEAD, small,
                new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance("COMPLETE", ""))), null), STEPS), "BUS_INVALID_STATE");
    }

    @Test
    void eachCommandReadsWhatItNamesAndAnIdentityOfAnotherPartOrOutsideItsFormIsNotRead() {
        // A retry asks the tries its step's version gives; a retry and a lift at a call ask that call.
        assertEquals(new Needs("1-7-1", null, true, true), Decide.needs(1, "cmd.1.retry.op", bytes("{\"instance\":\"1-7-1\"}"), LIMITS));
        assertEquals(new Needs("1-7-1", null, true, true), Decide.needs(1, "cmd.1.lift.op", bytes("{\"instance\":\"1-7-1\"}"), LIMITS));
        assertEquals(new Needs("1-7-1", null, true), Decide.needs(1, "cmd.1.cancel.op", bytes("{\"instance\":\"1-7-1\"}"), LIMITS));
        assertEquals(new Needs("1-7-1", null, false), Decide.needs(1, "cmd.1.restrict.op", bytes("{\"instance\":\"1-7-1\"}"), LIMITS));
        assertEquals(Needs.NOTHING, Decide.needs(1, "cmd.1.retry.op", bytes("{\"instance\":\"2-7-1\"}"), LIMITS));
        assertEquals(Needs.NOTHING, Decide.needs(1, "cmd.1.retry.op", bytes("{\"instance\":\"1-7\"}"), LIMITS));
        assertEquals(Needs.NOTHING, Decide.needs(1, "cmd.1.retry.op", bytes("{}"), LIMITS));
        assertEquals(Needs.latest(java.util.List.of("invoice"), java.util.List.of()),
                Decide.needs(1, "cmd.1.start.caller.invoice", bytes("{\"requestId\":\"r\"}"), LIMITS));
    }

    // ---- Faulted --------------------------------------------------------------------------------------------------

    @Test
    void anInstanceWhoseRecordCannotBeReadIsFaultedAndTheCommandRefused() throws Exception {
        // The last three are in their form but for a link to another instance that is no instance identity; the
        // last of them holds an identity and more.
        for (String unreadable : List.of("not json", "{\"kind\":\"instance\"}", "[]",
                instance("ACTIVE", ",\"callingInstance\":\"*\""), instance("ACTIVE", ",\"calledInstance\":\"1-7\""),
                instance("ACTIVE", ",\"callingInstance\":\"x1-6-1\""))) {
            Decision d = Decide.of(1, AT, "cmd.1.restrict.operator-1", bytes("{\"instance\":\"1-7-1\"}"), HEAD, LIMITS,
                    new Found(new Found.Read(INSTANCE_SUBJECT, bytes(unreadable)), null), STEPS);
            assertEquals(3, d.records().size(), unreadable);
            JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
            assertEquals("FAULTED", instance.get("state").asText());
            assertEquals("1-7-1", instance.get("id").asText());
            assertEquals("orders.approval", instance.get("workflow").asText(), "its subject names its workflow");
            assertEquals("SYS_FOLD_UNPROCESSABLE", instance.get("fault").get("code").asText());
            assertEquals(AT, instance.get("revision").asLong());
            assertEquals(0, instance.get("data").size());
            JsonNode outcome = record(d, 1, "rec.1.out.operator-1.41");
            assertEquals("REFUSED", outcome.get("result").asText());
            assertEquals("SYS_FOLD_UNPROCESSABLE", outcome.get("code").asText());
            assertEquals(new Head("n1", 3L, AT), d.head());
        }
    }

    @Test
    void anInstanceWhoseJobsRecordCannotBeReadIsFaultedKeepingItsDataAndItsJobIsNotChanged() throws Exception {
        Decision d = Decide.of(1, AT, "cmd.1.lift.operator-1", bytes("{\"instance\":\"1-7-1\"}"), HEAD, LIMITS,
                new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance("RESTRICTED", ""))),
                        new Found.Read(JOB_SUBJECT, bytes("{\"kind\":\"job\""))), STEPS);
        assertEquals(3, d.records().size());
        JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
        assertEquals("FAULTED", instance.get("state").asText());
        assertEquals(42, instance.get("data").get("amount").get("value").asInt());
        assertEquals("SYS_FOLD_UNPROCESSABLE", record(d, 1, "rec.1.out.operator-1.41").get("code").asText());
    }

    @Test
    void aCancelOfAnInstanceFaultedFromARecordThatCouldNotBeReadCancelsItsOpenJob() throws Exception {
        // As the engine writes an instance whose record it could not read: its identity and workflow, which its subject
        // names, and no data, version or step. Its open job is still its step's.
        String faulted = "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders.approval\",\"data\":{},"
                + "\"state\":\"FAULTED\",\"revision\":40,\"fault\":{\"code\":\"SYS_FOLD_UNPROCESSABLE\","
                + "\"reason\":\"The engine could not read the instance's record\"}}";
        for (String job : List.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "INCIDENT")) {
            Decision d = decide("cancel", faulted, job(job, 1, 2, ""));
            assertCarriedOut(d, 4);
            assertEquals("TERMINATED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
            assertEquals("CANCELLED", record(d, 1, JOB_SUBJECT).get("state").asText(), job);
        }
        // A finished job stays as it is, and so does one whose error was caught.
        assertCarriedOut(decide("cancel", faulted, job("DONE", 1, 3, "")), 3);
        assertCarriedOut(decide("cancel", faulted, job("ERROR_CAUGHT", 1, 3, ",\"error\":{\"errorCode\":\"X\"}")), 3);
    }

    @Test
    void aCancelOfARootEndsItWhateverItsJobsRecordHolds() throws Exception {
        Decision d = Decide.of(1, AT, "cmd.1.cancel.operator-1", bytes("{\"instance\":\"1-7-1\"}"), HEAD, LIMITS,
                new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance("FAULTED", ",\"fault\":{\"code\":"
                        + "\"SYS_FOLD_UNPROCESSABLE\",\"reason\":\"r\"}"))), new Found.Read(JOB_SUBJECT, bytes("garbage"))), STEPS);
        assertCarriedOut(d, 3);
        assertEquals("TERMINATED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
    }

    @Test
    void aRetryThatNeedsAVersionTheEngineDoesNotKnowFaultsTheInstance() throws Exception {
        String incident = ",\"incident\":{\"code\":\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"r\",\"job\":\"1-7-1-20\"}";
        Decision d = Decide.of(1, AT, "cmd.1.retry.operator-1", bytes("{\"instance\":\"1-7-1\"}"), HEAD, LIMITS,
                new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance("ACTIVE", incident))),
                        new Found.Read(JOB_SUBJECT, bytes(job("INCIDENT", 1, 0, "")))), Steps.NONE);
        assertEquals("FAULTED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
        assertEquals("SYS_FOLD_UNPROCESSABLE", record(d, 1, "rec.1.out.operator-1.41").get("code").asText());
        assertTrue(record(d, 0, INSTANCE_SUBJECT).has("incident"), "the Faulted instance keeps what it was");
    }

    // ---- at a gateway, and at a task's input ---------------------------------------------------------------------

    private static Walk incidentAtAGateway() throws Exception {
        Walk walk = new Walk(Step.gateway("Gate", List.of(Walk.path("yes", "Check", "${a > 10}"),
                Walk.path("no", "End", null)), "no"), Step.task("Check", "check", 3, Duration.ofSeconds(10)), Step.end("End"));
        walk.start("");
        assertEquals("Gate", walk.at());
        return walk;
    }

    @Test
    void aRetryAtAGatewayWorksItsConditionsOutAgainAndMovesTheInstanceOnOrLeavesItIncident() throws Exception {
        Walk walk = incidentAtAGateway();
        String before = Walk.incident(walk.instance());
        Decision again = walk.operator("retry");
        assertEquals(before, Walk.incident(walk.instance()), "the same data finds the same incident");
        assertEquals(List.of(new Decision.Raised("BUS_CONDITION_NO_VALUE", "3-10-1", "orders", null)), again.raised());
        assertEquals(11, walk.instance().get("revision").asLong());
        assertEquals(3, again.records().size());
        walk.set("a", Walk.number(11));
        Decision taken = walk.operator("retry");
        assertEquals("Check none", walk.at() + " " + Walk.incident(walk.instance()));
        assertEquals(List.of("check"), taken.issued());
        assertEquals("3-10-1-12 WAITING", walk.job().get("id").asText() + " " + walk.job().get("state").asText());
        walk = incidentAtAGateway();
        walk.set("a", Walk.number(1));
        walk.operator("retry");
        assertEquals("End complete", walk.at());
    }

    @Test
    void aLiftLeavesAGatewaysIncidentAndACancelTerminatesItsInstanceWithNoJob() throws Exception {
        Walk walk = incidentAtAGateway();
        String incident = Walk.incident(walk.instance());
        walk.operator("restrict");
        assertEquals("RES_INSTANCE_RESTRICTED", walk.decide("cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}").code());
        Decision lifted = walk.operator("lift");
        assertEquals("ACTIVE " + incident, walk.instance().get("state").asText() + " " + Walk.incident(walk.instance()));
        assertEquals(3, lifted.records().size());
        Decision cancelled = walk.operator("cancel");
        assertEquals("TERMINATED", walk.instance().get("state").asText());
        assertEquals(3, cancelled.records().size(), "the instance, the outcome and the head");
        // One whose earlier task's job is Done: the cancel leaves that job as it is.
        Walk later = new Walk(Step.task("Check", "check", 3, Duration.ofSeconds(10)), Step.gateway("Gate",
                List.of(Walk.path("only", "End", "${a}")), null), Step.end("End"));
        later.start("");
        later.done("");
        assertEquals("Gate", later.at());
        assertEquals(3, later.operator("cancel").records().size());
        assertEquals("DONE", later.job().get("state").asText());
    }

    @Test
    void aRetryOfAnInputsIncidentWorksTheInputsOutAgainOnTheInstancesData() throws Exception {
        Walk walk = new Walk(Step.task("Check", "check", 3, Duration.ofSeconds(10)).with(List.of(
                new Step.Parameter("first", "1"), new Step.Parameter("big", "${a > 10}")), List.of()), Step.end("End"));
        walk.start("");
        String before = Walk.incident(walk.job());
        Decision again = walk.operator("retry");
        assertEquals(before, Walk.incident(walk.job()));
        assertEquals("INCIDENT 1 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        assertEquals(List.of(new Decision.Raised("BUS_PARAMETER_NO_VALUE", "3-10-1", "orders", "check")), again.raised());
        walk.set("a", Walk.text("x"));
        walk.operator("retry");
        assertTrue(walk.job().get("incident").get("reason").asText().endsWith("orders a text and a whole number"),
                "the cause it finds now");
        walk.set("a", Walk.number(11));
        walk.operator("retry");
        assertEquals("WAITING 2 3 none none", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft") + " " + Walk.incident(walk.job()) + " " + Walk.incident(walk.instance()));
        assertEquals("{\"a\":" + Walk.number(11) + ",\"first\":" + Walk.text("1") + ",\"big\":" + Walk.yes(true) + "}",
                walk.job().get("data").toString());
        walk.done("");
        assertEquals("End complete", walk.at());
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static String instance(String state, String more) {
        return "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders.approval\",\"version\":2,\"step\":\"Check\","
                + "\"state\":\"" + state + "\",\"revision\":20,\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42}}" + more + "}";
    }

    private static String job(String state, int tryNumber, int triesLeft, String more) {
        return "{\"kind\":\"job\",\"id\":\"1-7-1-20\",\"instance\":\"1-7-1\",\"workflow\":\"orders.approval\",\"version\":2,\"step\":\"Check\",\"type\":\"check.credit\","
                + "\"try\":" + tryNumber + ",\"triesLeft\":" + triesLeft + ",\"state\":\"" + state + "\",\"revision\":30,"
                + "\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42}}"
                + (state.equals("RETRY_WAITING") ? ",\"wait\":\"PT10S\"" : "") + more + "}";
    }

    private static Decision decide(String kind, String instance, String job) {
        return decide("cmd.1." + kind + ".operator-1", "{\"instance\":\"" + INSTANCE + "\"}", instance, job);
    }

    private static Decision decide(String subject, String body, String instance, String job) {
        Found found = new Found(instance == null ? null : new Found.Read(INSTANCE_SUBJECT, bytes(instance)),
                job == null ? null : new Found.Read(JOB_SUBJECT, bytes(job)));
        return Decide.of(1, AT, subject, bytes(body), HEAD, LIMITS, found, STEPS);
    }

    private static void assertCarriedOut(Decision d, int records) throws Exception {
        assertEquals("carried out", d.result(),
                () -> new String(d.records().get(d.records().size() - 2).data(), StandardCharsets.UTF_8));
        assertEquals(records, d.records().size(), "the instance, its job when it changes, the outcome and the head");
        JsonNode outcome = JSON.readTree(d.records().get(records - 2).data());
        assertEquals("CARRIED_OUT", outcome.get("result").asText());
        assertEquals("rec.1.head", d.records().get(records - 1).subject());
        assertEquals(new Head("n1", 3L, AT), d.head());
    }

    private static void refused(Decision d, String code) throws Exception {
        assertEquals(2, d.records().size(), code + ": only the outcome and the head");
        JsonNode outcome = JSON.readTree(d.records().get(0).data());
        assertEquals("REFUSED", outcome.get("result").asText());
        assertEquals(code, outcome.get("code").asText(), outcome.get("reason").asText());
        assertTrue(d.records().get(0).subject().startsWith("rec.1.out.operator-1."));
    }

    private static JsonNode record(Decision d, int index, String subject) throws Exception {
        assertEquals(subject, d.records().get(index).subject());
        return JSON.readTree(d.records().get(index).data());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
