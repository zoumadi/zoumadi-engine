// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.Step;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Take, still working, done, failure and business error for each state of the job and of its
 * instance, with the checks of a worker command; and the time keeper's commands by the job's revision.
 */
class JobDecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Head HEAD = new Head("n1", 3L, 40);
    private static final long AT = 41;
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 10, 255, 1024 * 1024);
    private static final String INSTANCE_SUBJECT = "rec.1.inst.1-7-1.orders";
    private static final String JOB_SUBJECT = "rec.1.job.1-7-1.1-7-1-20.check.credit";
    private static final String NEXT_JOB_SUBJECT = "rec.1.job.1-7-1.1-7-1-41.ship";
    private static final String REFERENCE = "\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"1-7-1-20\"";
    /** Check, then Ship, a service task of type ship with two tries, then the end. */
    private static final Version ORDERS = Loaded.version("orders", 2,
            Step.task("Check", "check.credit", 3, Duration.ofSeconds(10)), Step.task("Ship", "ship", 2, Duration.ofSeconds(10)),
            Step.end("End"));
    private static final Steps STEPS = (workflow, version) -> ORDERS;
    private static final List<String> STATES = List.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "DONE", "INCIDENT",
            "ERROR_CAUGHT", "CANCELLED");

    // ---- Take and still working ----------------------------------------------------------------------------------

    @Test
    void aTakeGivesAWaitingJobAndIsRefusedInEveryOtherState() throws Exception {
        Decision d = worker("take", "{" + REFERENCE + "}", instance("ACTIVE", "Check"), job("WAITING", 1, 3));
        carriedOut(d, 3);
        JsonNode job = record(d, 0, JOB_SUBJECT);
        assertEquals("IN_PROCESSING", job.get("state").asText());
        assertEquals(AT, job.get("revision").asLong());
        for (String state : STATES.subList(1, STATES.size())) {
            refused(worker("take", "{" + REFERENCE + "}", instance("ACTIVE", "Check"), job(state, 1, 3)), "BUS_INVALID_STATE");
        }
    }

    @Test
    void stillWorkingWritesATakenJobAgainAndIsRefusedInEveryOtherState() throws Exception {
        Decision d = worker("working", "{" + REFERENCE + "}", instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3));
        carriedOut(d, 3);
        assertEquals("IN_PROCESSING", record(d, 0, JOB_SUBJECT).get("state").asText());
        assertEquals(AT, record(d, 0, JOB_SUBJECT).get("revision").asLong(), "the work bound runs from this decision");
        for (String state : List.of("WAITING", "RETRY_WAITING", "DONE", "INCIDENT", "CANCELLED")) {
            refused(worker("working", "{" + REFERENCE + "}", instance("ACTIVE", "Check"), job(state, 1, 3)), "BUS_INVALID_STATE");
        }
    }

    // ---- Done ----------------------------------------------------------------------------------------------------

    @Test
    void aDoneForTheTryOfAWaitingOrTakenJobPutsItsDataInAndMovesTheInstanceToItsNextStepsJob() throws Exception {
        for (String state : List.of("WAITING", "IN_PROCESSING")) {
            Decision d = worker("done", "{" + REFERENCE + ",\"try\":1,\"data\":{\"amount\":{\"type\":\"Long\",\"value\":7},"
                    + "\"ok\":{\"type\":\"Boolean\",\"value\":true}}}", instance("ACTIVE", "Check"), job(state, 1, 3));
            carriedOut(d, 5);
            JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
            assertEquals("Ship", instance.get("step").asText());
            assertEquals(7, instance.get("data").get("amount").get("value").asInt(), "an item of the same name is replaced");
            assertEquals("ORD-1", instance.get("data").get("order").get("value").asText(), "the other items stay");
            assertTrue(instance.get("data").get("ok").get("value").asBoolean());
            assertEquals(AT, instance.get("revision").asLong());
            JsonNode done = record(d, 1, JOB_SUBJECT);
            assertEquals("DONE", done.get("state").asText());
            assertEquals(42, done.get("data").get("amount").get("value").asInt(), "a job keeps the data it was issued with");
            JsonNode next = record(d, 2, NEXT_JOB_SUBJECT);
            assertEquals("1-7-1-41", next.get("id").asText());
            assertEquals("Ship", next.get("step").asText());
            assertEquals("ship", next.get("type").asText());
            assertEquals("WAITING", next.get("state").asText());
            assertEquals(1, next.get("try").asInt());
            assertEquals(2, next.get("triesLeft").asInt(), "with the tries its service task gives");
            assertEquals(instance.get("data"), next.get("data"), "with the instance's data as it stands");
            assertEquals(List.of(), WireContract.errors("Job", d.records().get(2).data()));
            assertEquals(List.of(), WireContract.errors("Instance", d.records().get(0).data()));
        }
    }

    @Test
    void aDoneAtTheLastStepCompletesTheInstance() throws Exception {
        Decision d = worker("done", "{\"instance\":\"1-7-1\",\"step\":\"Ship\",\"job\":\"1-7-1-20\",\"try\":1}",
                instance("ACTIVE", "Ship"), job("IN_PROCESSING", 1, 2).replace("\"Check\"", "\"Ship\""));
        carriedOut(d, 4);
        JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
        assertEquals("COMPLETE", instance.get("state").asText());
        assertEquals("End", instance.get("step").asText());
        assertEquals("DONE", record(d, 1, JOB_SUBJECT).get("state").asText());
    }

    @Test
    void aReportIsRefusedForAnotherTryOrAJobNotWaitingOrTaken() throws Exception {
        for (String state : List.of("RETRY_WAITING", "DONE", "INCIDENT", "ERROR_CAUGHT", "CANCELLED")) {
            for (String kind : List.of("done", "failure", "error")) {
                refused(worker(kind, report(1, kind), instance("ACTIVE", "Check"), job(state, 1, 3)), "BUS_INVALID_STATE");
            }
        }
        Decision caught = worker("done", report(1, "done"), instance("ACTIVE", "Check"), job("ERROR_CAUGHT", 1, 3));
        assertEquals("The job is Error caught", JSON.readTree(caught.records().get(0).data()).get("reason").asText());
        for (String kind : List.of("done", "failure", "error")) {
            refused(worker(kind, report(2, kind), instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3)), "BUS_INVALID_STATE");
            refused(worker(kind, report(1, kind), instance("ACTIVE", "Check"), job("IN_PROCESSING", 2, 3)), "BUS_INVALID_STATE");
        }
    }

    // ---- Failure -----------------------------------------------------------------------------------------------

    @Test
    void aFailureWithTriesLeftAfterItMakesTheJobRetryWaitingWithFewerTriesNeverMore() throws Exception {
        assertFailure(3, "", "RETRY_WAITING", 2);
        assertFailure(3, ",\"triesLeft\":1", "RETRY_WAITING", 1);
        assertFailure(3, ",\"triesLeft\":5", "RETRY_WAITING", 2);
        assertFailure(3, ",\"wait\":\"PT1S\"", "RETRY_WAITING", 2);
        assertFailure(3, ",\"triesLeft\":0", "INCIDENT", 0);
        assertFailure(1, "", "INCIDENT", 0);
        assertFailure(1, ",\"triesLeft\":4", "INCIDENT", 0);
        // More tries than are left, however many: past what an int or a long holds, the tries left still apply.
        for (String asked : List.of("2147483648", "4294967296", "9223372036854775808", "18446744073709551616")) {
            assertFailure(3, ",\"triesLeft\":" + asked, "RETRY_WAITING", 2);
        }
    }

    @Test
    void aTryOrTriesLeftPastWhatALongHoldsIsReadByItsWholeValue() throws Exception {
        String instance = instance("ACTIVE", "Check");
        String job = job("IN_PROCESSING", 1, 3);
        // A try that has not begun, however large, is a try the job has not had.
        for (String tryNumber : List.of("9223372036854775808", "18446744073709551617")) {
            for (String kind : List.of("done", "failure", "error")) {
                refused(worker(kind, report(1, kind).replace("\"try\":1", "\"try\":" + tryNumber), instance, job),
                        "BUS_INVALID_STATE");
            }
        }
        // Below its least, however far: out of its form.
        refused(worker("done", "{" + REFERENCE + ",\"try\":-18446744073709551615}", instance, job),
                "VAL_ENVELOPE_UNDECODABLE");
        refused(worker("failure", "{" + REFERENCE + ",\"try\":1,\"triesLeft\":-18446744073709551614}", instance, job),
                "VAL_ENVELOPE_UNDECODABLE");
    }

    @Test
    void aFailureWithTriesLeftKeepsTheWorkflowsWaitOrTheFailuresShorterOneNeverALongerOne() throws Exception {
        assertEquals("PT10S", failed("").get("wait").asText(), "the workflow's wait");
        assertEquals("PT1S", failed(",\"wait\":\"PT1S\"").get("wait").asText(), "the failure's shorter wait");
        assertEquals("PT0S", failed(",\"wait\":\"PT0S\"").get("wait").asText(), "a wait of zero");
        assertEquals("PT10S", failed(",\"wait\":\"PT1M\"").get("wait").asText(), "never longer than the workflow's");
        assertEquals("PT10S", failed(",\"wait\":\"P1D\"").get("wait").asText(), "never longer than the workflow's");
    }

    @Test
    void aWaitWithMoreThanNineDigitsAfterTheSecondsPointOrOf2To63SecondsIsOutOfItsFormAndFaultsNothing() throws Exception {
        for (String wait : List.of("PT1.0000000001S", "P99999999999999999999D", "PT9223372036854775808S")) {
            Decision d = worker("failure", "{" + REFERENCE + ",\"try\":1,\"wait\":\"" + wait + "\"}",
                    instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3));
            refused(d, "VAL_ENVELOPE_UNDECODABLE");
        }
        assertEquals("PT1S", failed(",\"wait\":\"PT1.000000000S\"").get("wait").asText(), "nine digits");
    }

    @Test
    void theFailureThatSpendsTheLastTryLeavesAnIncidentOnTheJobAndTheInstanceKeepingItsTextCut() throws Exception {
        String text = "ğ".repeat(6);
        Decision d = worker("failure", "{" + REFERENCE + ",\"try\":1,\"failureText\":\"" + text + "\"}",
                instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 1));
        carriedOut(d, 4);
        JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
        assertEquals("BUS_RETRIES_EXHAUSTED", instance.get("incident").get("code").asText());
        assertEquals("1-7-1-20", instance.get("incident").get("job").asText());
        JsonNode job = record(d, 1, JOB_SUBJECT);
        assertEquals("INCIDENT", job.get("state").asText());
        assertEquals("BUS_RETRIES_EXHAUSTED", job.get("incident").get("code").asText());
        // Ten bytes, cut at a character's end: five two-byte characters.
        assertEquals("ğ".repeat(5), job.get("incident").get("failureText").asText());
        assertEquals("ğ".repeat(5), instance.get("incident").get("failureText").asText());
        assertFalse(job.has("wait"), "an Incident job waits for an operator, not for a time");
        assertEquals(List.of(), WireContract.errors("Job", d.records().get(1).data()));
        assertEquals(List.of(), WireContract.errors("Instance", d.records().get(0).data()));
    }

    // ---- Business error ----------------------------------------------------------------------------------------

    @Test
    void aBusinessErrorLeavesAnIncidentWithTheWorkersCodeAndDetailWithoutSpendingATry() throws Exception {
        for (String state : List.of("WAITING", "IN_PROCESSING")) {
            Decision d = worker("error", "{" + REFERENCE + ",\"try\":1,\"errorCode\":\"LOAN_REFUSED\",\"errorDetail\":\"d\"}",
                    instance("ACTIVE", "Check"), job(state, 1, 3));
            carriedOut(d, 4);
            JsonNode job = record(d, 1, JOB_SUBJECT);
            assertEquals("INCIDENT", job.get("state").asText());
            assertEquals(3, job.get("triesLeft").asInt(), "no try is spent");
            assertEquals("BUS_UNHANDLED_BPMN_ERROR", job.get("incident").get("code").asText());
            assertEquals("LOAN_REFUSED", job.get("incident").get("errorCode").asText());
            assertEquals("d", job.get("incident").get("errorDetail").asText());
            JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
            assertEquals("LOAN_REFUSED", instance.get("incident").get("errorCode").asText());
            assertFalse(instance.get("incident").get("reason").asText().contains("LOAN_REFUSED"), "a reason echoes no text");
        }
    }

    // ---- The instance not Active -------------------------------------------------------------------------------

    @Test
    void aRestrictedInstanceRefusesTakesAndReportsAndTakesStillWorkingForATakenJob() throws Exception {
        refused(worker("take", "{" + REFERENCE + "}", instance("RESTRICTED", "Check"), job("WAITING", 1, 3)),
                "RES_INSTANCE_RESTRICTED");
        for (String kind : List.of("done", "failure", "error")) {
            refused(worker(kind, report(1, kind), instance("RESTRICTED", "Check"), job("IN_PROCESSING", 1, 3)),
                    "RES_INSTANCE_RESTRICTED");
        }
        carriedOut(worker("working", "{" + REFERENCE + "}", instance("RESTRICTED", "Check"), job("IN_PROCESSING", 1, 3)), 3);
        refused(worker("working", "{" + REFERENCE + "}", instance("RESTRICTED", "Check"), job("WAITING", 1, 3)),
                "BUS_INVALID_STATE");
        for (String state : List.of("FAULTED", "COMPLETE", "TERMINATED")) {
            for (String kind : List.of("take", "working", "done")) {
                refused(worker(kind, report(1, kind), instance(state, "Check"), job("IN_PROCESSING", 1, 3)),
                        "BUS_INVALID_STATE");
            }
        }
    }

    // ---- The worker command's checks ------------------------------------------------------------------------------------------------

    @Test
    void aWorkerCommandIsCheckedAsDm12SaysInItsOrder() throws Exception {
        String instance = instance("ACTIVE", "Check");
        String job = job("IN_PROCESSING", 1, 3);
        for (String body : List.of("not json", "{\"instance\":\"1-7\",\"step\":\"Check\",\"job\":\"1-7-1-20\"}",
                "{\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"1-7-1\"}", "{" + REFERENCE + ",\"try\":0}",
                "{" + REFERENCE + ",\"try\":\"1\"}", "{" + REFERENCE + ",\"try\":1,\"data\":[]}",
                "{" + REFERENCE + ",\"try\":1,\"step\":\"\"}")) {
            refused(worker("done", body, instance, job), "VAL_ENVELOPE_UNDECODABLE");
        }
        refused(worker("failure", "{" + REFERENCE + ",\"try\":1,\"wait\":\"10s\"}", instance, job), "VAL_ENVELOPE_UNDECODABLE");
        refused(worker("failure", "{" + REFERENCE + ",\"try\":1,\"triesLeft\":-1}", instance, job), "VAL_ENVELOPE_UNDECODABLE");
        refused(worker("error", "{" + REFERENCE + ",\"try\":1,\"errorCode\":\"\"}", instance, job), "VAL_ENVELOPE_UNDECODABLE");
        refused(decide("cmd.1.take.worker-1", "{" + REFERENCE + "}", instance, job), "VAL_COMMAND_CARRIER_MISMATCH");
        refused(worker("take", "{\"instance\":\"1-7-1\",\"job\":\"1-7-1-20\"}", instance, job), "VAL_REQUIRED_FIELD");
        refused(worker("done", "{" + REFERENCE + "}", instance, job), "VAL_REQUIRED_FIELD");
        refused(worker("error", "{" + REFERENCE + ",\"try\":1}", instance, job), "VAL_REQUIRED_FIELD");
        refused(worker("take", "{" + REFERENCE + "}", null, job), "RES_NOT_FOUND");
        refused(worker("take", "{\"instance\":\"2-7-1\",\"step\":\"Check\",\"job\":\"1-7-1-20\"}", instance, job), "RES_NOT_FOUND");
        refused(worker("take", "{" + REFERENCE + "}", instance, null), "RES_NOT_FOUND");
        refused(worker("take", "{\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"2-7-1-20\"}", instance, job), "RES_NOT_FOUND");
        // 6: the job read by its own identity is of another instance, or of another step.
        refused(worker("take", "{\"instance\":\"1-8-1\",\"step\":\"Check\",\"job\":\"1-7-1-20\"}",
                instance.replace("1-7-1", "1-8-1"), job("WAITING", 1, 3)), "VAL_JOB_KEY_INCONSISTENT");
        refused(worker("take", "{\"instance\":\"1-7-1\",\"step\":\"Other\",\"job\":\"1-7-1-20\"}", instance,
                job("WAITING", 1, 3)), "VAL_JOB_KEY_INCONSISTENT");
        // 7: a job of another type than the channel names.
        refused(decide("cmd.1.take.worker-1.ship", "{" + REFERENCE + "}", instance, job("WAITING", 1, 3)),
                "VAL_COMMAND_CARRIER_MISMATCH");
    }

    @Test
    void check10ADonesDataIsCheckedAsAStartsAndTheInstanceAfterItAgainstTheInstanceLimit() throws Exception {
        String instance = instance("ACTIVE", "Check");
        String job = job("IN_PROCESSING", 1, 3);
        refused(worker("done", "{" + REFERENCE + ",\"try\":1,\"data\":{\"a\\u0001\":{\"type\":\"String\",\"value\":\"v\"}}}",
                instance, job), "VAL_DATA_NAME_INVALID");
        refused(worker("done", "{" + REFERENCE + ",\"try\":1,\"data\":{\"n\":{\"type\":\"Integer\",\"value\":1}}}",
                instance, job), "VAL_VARIABLE_TYPE_UNSUPPORTED");
        String big = "{" + REFERENCE + ",\"try\":1,\"data\":{\"t\":{\"type\":\"String\",\"value\":\"" + "x".repeat(300) + "\"}}}";
        refused(decide("cmd.1.done.worker-1.check.credit", big, instance, job,
                Decision.Limits.of(200, 512 * 1024, 10, 255, 1024 * 1024)), "VAL_PAYLOAD_TOO_LARGE");
        // The done's body is within the command limit; the instance's data after it, about 410 bytes, is over 400.
        refused(decide("cmd.1.done.worker-1.check.credit", big, instance, job,
                Decision.Limits.of(500, 400, 10, 255, 1024 * 1024)), "VAL_VARIABLE_MAP_TOO_LARGE");
        refused(decide("cmd.1.take.worker-1.check.credit", "{" + REFERENCE + ",\"pad\":\"" + "x".repeat(300) + "\"}", instance,
                job("WAITING", 1, 3), Decision.Limits.of(200, 512 * 1024, 10, 255, 1024 * 1024)), "VAL_PAYLOAD_TOO_LARGE");
        // Check 9 comes before check 10.
        refused(decide("cmd.1.done.worker-1.check.credit", big, instance, job("DONE", 1, 3),
                Decision.Limits.of(200, 512 * 1024, 10, 255, 1024 * 1024)), "BUS_INVALID_STATE");
    }

    @Test
    void aDecisionThatWouldWriteARecordOverTheLargestTheBrokerTakesIsRefused() throws Exception {
        // The next step's job carries the instance's data, and must fit as every record must.
        Decision.Limits small = new Decision.Limits(256 * 1024, 512 * 1024, 10, 255, 150, 1024 * 1024);
        refused(decide("cmd.1.done.worker-1.check.credit", "{" + REFERENCE + ",\"try\":1}", instance("ACTIVE", "Check"),
                job("IN_PROCESSING", 1, 3), small), "VAL_PAYLOAD_TOO_LARGE");
    }

    // ---- the time keeper ------------------------------------------------------------------------------------------

    @Test
    void aWaitTimePassedMakesTheJobWaitingOnANewTryIfNoLaterDecisionChangedIt() throws Exception {
        Decision d = keeper("wait-passed", 30, instance("ACTIVE", "Check"), job("RETRY_WAITING", 1, 2));
        carriedOut(d, 3, "n2");
        JsonNode job = record(d, 0, JOB_SUBJECT);
        assertEquals("WAITING", job.get("state").asText());
        assertEquals(2, job.get("try").asInt(), "a new try begins");
        assertEquals(2, job.get("triesLeft").asInt());
        assertFalse(job.has("wait"), "the wait is kept only while the job is Retry waiting");
        assertEquals(List.of(), WireContract.errors("Job", d.records().get(0).data()));
        refused(keeper("wait-passed", 29, instance("ACTIVE", "Check"), job("RETRY_WAITING", 1, 2)), "BUS_INVALID_STATE", "n2");
        refused(keeper("wait-passed", 30, instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 2)), "BUS_INVALID_STATE", "n2");
    }

    @Test
    void aWorkBoundPassedMakesATakenJobWaitingOnTheSameTryIfNoLaterDecisionChangedIt() throws Exception {
        Decision d = keeper("bound-passed", 30, instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3));
        carriedOut(d, 3, "n2");
        JsonNode job = record(d, 0, JOB_SUBJECT);
        assertEquals("WAITING", job.get("state").asText());
        assertEquals(1, job.get("try").asInt(), "no try is spent");
        refused(keeper("bound-passed", 29, instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3)), "BUS_INVALID_STATE", "n2");
        refused(keeper("bound-passed", 30, instance("ACTIVE", "Check"), job("WAITING", 1, 3)), "BUS_INVALID_STATE", "n2");
    }

    @Test
    void aTimeKeepersCommandForAnInstanceWhoseRecordCannotBeReadMakesItFaulted() throws Exception {
        // The second is in its form but for a link to another instance that is no instance identity.
        String link = instance("ACTIVE", "Check").replace("\"data\":", "\"callingInstance\":\"1-7\",\"data\":");
        for (String unreadable : List.of("not json", link)) {
            for (String kind : List.of("wait-passed", "bound-passed")) {
                Decision d = keeper(kind, 30, unreadable, job("RETRY_WAITING", 1, 2));
                assertEquals(3, d.records().size(), kind + ": the Faulted instance, the outcome and the head");
                JsonNode faulted = record(d, 0, INSTANCE_SUBJECT);
                assertEquals("FAULTED The engine could not read the instance's record", faulted.get("state").asText() + " "
                        + faulted.path("fault").path("reason").asText(), kind);
                assertEquals("SYS_FOLD_UNPROCESSABLE", record(d, 1, "rec.1.out.n2.41").get("code").asText(), kind);
            }
        }
    }

    @Test
    void theTimeKeepersCommandsRunWhileTheInstanceIsRestrictedAndChangeNothingOfAFaultedOne() throws Exception {
        carriedOut(keeper("bound-passed", 30, instance("RESTRICTED", "Check"), job("IN_PROCESSING", 1, 3)), 3, "n2");
        carriedOut(keeper("wait-passed", 30, instance("RESTRICTED", "Check"), job("RETRY_WAITING", 1, 3)), 3, "n2");
        refused(keeper("bound-passed", 30, instance("FAULTED", "Check"), job("IN_PROCESSING", 1, 3)), "BUS_INVALID_STATE", "n2");
        refused(decide("cmd.1.wait-passed.n2", "{\"job\":\"1-7-1\",\"revision\":30}", instance("ACTIVE", "Check"),
                job("RETRY_WAITING", 1, 3)), "VAL_ENVELOPE_UNDECODABLE", "n2");
        refused(decide("cmd.1.wait-passed.n2", "{\"job\":\"1-7-1-20\"}", instance("ACTIVE", "Check"),
                job("RETRY_WAITING", 1, 3)), "VAL_REQUIRED_FIELD", "n2");
        refused(decide("cmd.1.wait-passed.n2", "{\"job\":\"1-7-1-20\",\"revision\":30}", instance("ACTIVE", "Check"), null),
                "RES_NOT_FOUND", "n2");
    }

    // ---- reads and unforeseen errors ------------------------------------------------------------------------------

    @Test
    void aWorkerCommandReadsItsInstanceAndItsJobAndATimeKeepersCommandTheJobsInstanceAndTheJob() {
        assertEquals(new Needs("1-7-1", "1-7-1-20", false),
                Decide.needs(1, "cmd.1.take.worker-1.check.credit", bytes("{" + REFERENCE + "}"), LIMITS));
        assertEquals(new Needs("1-7-1", null, false), Decide.needs(1, "cmd.1.take.worker-1.check.credit",
                bytes("{\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"2-7-1-20\"}"), LIMITS));
        assertEquals(new Needs("1-7-1", "1-7-1-20", false),
                Decide.needs(1, "cmd.1.wait-passed.n2", bytes("{\"job\":\"1-7-1-20\",\"revision\":30}"), LIMITS));
        assertEquals(Needs.NOTHING, Decide.needs(1, "cmd.1.wait-passed.n2", bytes("{\"job\":\"2-7-1-20\",\"revision\":30}"), LIMITS));
        // A done asks the step after its job's, and a failure its step's wait: both the version's.
        assertEquals(new Needs("1-7-1", "1-7-1-20", false, true),
                Decide.needs(1, "cmd.1.done.worker-1.check.credit", bytes("{" + REFERENCE + ",\"try\":1}"), LIMITS));
        assertEquals(new Needs("1-7-1", "1-7-1-20", false, true),
                Decide.needs(1, "cmd.1.failure.worker-1.check.credit", bytes("{" + REFERENCE + ",\"try\":1}"), LIMITS));
    }

    @Test
    void aDoneThatNeedsAVersionTheEngineDoesNotKnowFaultsTheInstanceAndLeavesTheJob() throws Exception {
        Decision d = Decide.of(1, AT, "cmd.1.done.worker-1.check.credit", bytes("{" + REFERENCE + ",\"try\":1}"), HEAD, LIMITS,
                found(instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3)), Steps.NONE);
        assertEquals(3, d.records().size(), "the Faulted instance, the outcome and the head");
        assertEquals("FAULTED", record(d, 0, INSTANCE_SUBJECT).get("state").asText());
        assertEquals("SYS_FOLD_UNPROCESSABLE", record(d, 1, "rec.1.out.worker-1.41").get("code").asText());
    }

    // ---- The largest record ----------------------------------------------------------------------------------------

    @Test
    void aJobInIncidentWithEachLimitFullIsNoLargerThanTheLargestRecordTheStartChecks() throws Exception {
        Decision.Limits limits = Decision.Limits.of(4096, 8192, 64, 255, 1024 * 1024);
        // The instance's data as the engine writes it, at the instance limit; the job carries a copy of it.
        String empty = "{\"d\":{\"type\":\"String\",\"value\":\"\"}}";
        String data = "{\"d\":{\"type\":\"String\",\"value\":\"" + "x".repeat(8192 - empty.length()) + "\"}}";
        assertEquals(8192, data.length());
        String instance = instance("ACTIVE", "Check").replaceFirst("\"data\":\\{.*}}$", "\"data\":" + data + "}");
        String job = job("IN_PROCESSING", 1, 1).replaceFirst("\"data\":\\{.*}}$", "\"data\":" + data + "}");
        // A failure text at its limit, each byte a control character the record writes as an escape of six.
        String failure = "{" + REFERENCE + ",\"try\":1,\"failureText\":\"" + "\\u0001".repeat(64) + "\"}";
        // A business error filling the command limit.
        String error = "{" + REFERENCE + ",\"try\":1,\"errorCode\":\"E\",\"errorDetail\":\"\"}";
        error = error.replace("\"errorDetail\":\"\"", "\"errorDetail\":\"" + "y".repeat(4096 - error.length()) + "\"");
        assertEquals(4096, error.length());
        for (String[] report : new String[][] {{"failure", failure}, {"error", error}}) {
            Decision d = decide("cmd.1." + report[0] + ".worker-1.check.credit", report[1], instance, job, limits);
            carriedOut(d, 4);
            JsonNode written = record(d, 1, JOB_SUBJECT);
            assertEquals("INCIDENT", written.get("state").asText(), report[0]);
            int size = d.records().get(1).data().length;
            assertTrue(size <= limits.largestRecord(), report[0] + ": " + size + " > " + limits.largestRecord());
        }
        // A business error whose search stopped at a calling instance of the longest identity, which the incident
        // names.
        String longest = Integer.MAX_VALUE + "-" + Long.MAX_VALUE + "-" + Long.MAX_VALUE;
        String called = instance.replace("\"id\":\"1-7-1\"", "\"id\":\"1-7-1\",\"callingInstance\":\"" + longest + "\"");
        Found found = new Found(new Found.Read(INSTANCE_SUBJECT, bytes(called)), new Found.Read(JOB_SUBJECT, bytes(job)),
                java.util.Map.of(), List.of(), java.util.Set.of(), java.util.Collections.singletonMap(longest, null),
                java.util.Set.of(), null, List.of(), null);
        Decision d = Decide.of(1, AT, "cmd.1.error.worker-1.check.credit", bytes(error), HEAD, limits, found, STEPS);
        carriedOut(d, 4);
        JsonNode written = record(d, 1, JOB_SUBJECT);
        assertEquals(longest, written.get("incident").get("notAsked").asText());
        assertTrue(d.records().get(1).data().length <= limits.largestRecord(), "with notAsked: "
                + d.records().get(1).data().length + " > " + limits.largestRecord());
        // An instance in Incident with its data at the limit and a time, whose workflow gives the event's id: within the
        // room the job's failure text and business error take.
        String timed = instance.replace("\"data\":", "\"time\":{\"event\":\"Late\",\"due\":\"-999999999-01-01T00:00:00Z\","
                + "\"start\":" + Long.MAX_VALUE + "},\"data\":");
        Version late = Loaded.version("orders", 2, Step.task("Check", "check.credit", 3, Duration.ofSeconds(10))
                .until(List.of(new Step.Deadline("Late", Loaded.duration("PT1H"), "End"))), Step.end("End"));
        Decision incident = Decide.of(1, AT, "cmd.1.failure.worker-1.check.credit", bytes(failure), HEAD, limits,
                found(timed, job), (workflow, version) -> late);
        carriedOut(incident, 4);
        assertTrue(record(incident, 0, INSTANCE_SUBJECT).has("time"));
        assertTrue(incident.records().get(0).data().length <= limits.largestRecord(), "an instance with a time");
        // The record's own fields at their longest, the words its reason gains about that instance among them, at the
        // longest the search gives: past the most call steps it asks. The step's id, which the workflow gives, is not
        // counted; the data, the failure text and the error are counted by their limits.
        ObjectNode own = (ObjectNode) written.deepCopy();
        own.put("id", longest + "-" + Long.MAX_VALUE).put("instance", longest).put("workflow", "w".repeat(Forms.NAME))
                .put("version", Long.MAX_VALUE).put("step", "").put("type", "\u0800".repeat(256))
                .put("try", Integer.MAX_VALUE).put("triesLeft", Integer.MAX_VALUE).put("revision", Long.MAX_VALUE);
        own.putObject("data");
        ObjectNode cause = (ObjectNode) own.get("incident");
        String reason = cause.get("reason").asText();
        assertEquals("The worker reported a business error that step Check gives no path for; the calling instance "
                + longest + " was not asked: it is not there", reason);
        cause.put("reason", reason.replace("step Check ", "step ").replace("is not there",
                "is more than 64 calls above the instance the error arose in")).put("errorCode", "").put("errorDetail", "");
        long counted = limits.largestRecord() - limits.instance() - 6L * limits.failureText() - limits.command();
        assertTrue(bytes(own.toString()).length <= counted, "the job's own fields: " + bytes(own.toString()).length
                + " > " + counted);
        // With the product's defaults: 1,732 bytes of the job's own fields, and the three limits.
        assertEquals(1_732 + 262_144 + 524_288 + 6 * 2_048,
                Decision.Limits.of(262_144, 524_288, 2_048, 255, 1024 * 1024).largestRecord());
    }

    // ---- A decision the broker refused for good because of a record
    // ------------------------------------------

    @Test
    void aDecisionTheBrokerRefusedBecauseOfARecordMakesTheInstanceFaultedAndRefusesTheCommand() throws Exception {
        Decision d = Decide.unwritable(1, AT, "cmd.1.done.worker-1.check.credit", HEAD, LIMITS,
                found(instance("ACTIVE", "Check"), job("IN_PROCESSING", 1, 3)));
        assertEquals(3, d.records().size(), "the instance, the outcome and the head");
        JsonNode instance = record(d, 0, INSTANCE_SUBJECT);
        assertEquals("FAULTED", instance.get("state").asText());
        assertEquals("SYS_FOLD_UNPROCESSABLE", instance.get("fault").get("code").asText());
        assertEquals("SYS_FOLD_UNPROCESSABLE", JSON.readTree(d.records().get(1).data()).get("code").asText());
        assertEquals(new Head("n1", 3L, AT), d.head());
        // A start names no instance: it is refused, and makes none.
        refused(Decide.unwritable(1, AT, "cmd.1.start.caller-1.orders", HEAD, LIMITS, Found.NOTHING),
                "SYS_FOLD_UNPROCESSABLE", "caller-1");
    }

    // ---- Along the paths -------------------------------------------------------------------------------------------

    private static final Step CHECK = Step.task("Check", "check", 3, Duration.ofSeconds(10));
    private static final Step MANUAL = Step.task("Manual", "manual", 2, Duration.ofSeconds(10));
    private static final Step GATE = Step.gateway("Gate", List.of(Walk.path("first", "Manual", "${a > 10}"),
            Walk.path("second", "Second", "${b}"), Walk.path("other", "End", "${c > 1}")), "other");
    private static final Step NO_DEFAULT = Step.gateway("Gate", GATE.paths(), null);
    private static final Step[] SECOND = {MANUAL, Step.end("End"), Step.end("Second")};

    private static Walk gate(Step gate) {
        return new Walk(CHECK, gate, SECOND[0], SECOND[1], SECOND[2]);
    }

    @Test
    void aGatewayTakesThePathOfTheFirstTrueConditionInTheOrderOfTheFileOrTheDefault() throws Exception {
        String[][] rows = {
                // The first true one, the rest not worked out: b would give no value.
                {"\"a\":" + Walk.number(11) + ",\"b\":" + Walk.text("x"), "Manual"},
                {"\"a\":" + Walk.number(10) + ",\"b\":" + Walk.yes(true), "Second complete"},
                // Every one false: the default, whose own condition would give no value and is never worked out.
                {"\"a\":" + Walk.number(10) + ",\"b\":" + Walk.yes(false) + ",\"c\":" + Walk.text("x"), "End complete"}};
        for (String[] row : rows) {
            Walk walk = gate(GATE);
            walk.start("");
            walk.done(row[0]);
            assertEquals(row[1], walk.at(), row[0]);
            assertFalse(walk.instance().has("incident"));
        }
        Walk walk = gate(GATE);
        walk.start("");
        Decision d = walk.done(rows[0][0]);
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.job.3-10-1.3-10-1-10.check",
                "rec.3.job.3-10-1.3-10-1-11.manual", "rec.3.out.worker-1.11", "rec.3.head"),
                d.records().stream().map(Record::subject).toList(), "the gateway is passed in the decision itself");
    }

    @Test
    void aGatewayWhoseConditionGivesNoValueBeforeOneIsTrueOrThatHasNoPathLeftIsAnIncidentThere() throws Exception {
        String missing = "{\"code\":\"BUS_CONDITION_NO_VALUE\",\"path\":\"first\",\"expression\":\"${a > 10}\"}";
        String notTrueOrFalse = "{\"code\":\"BUS_CONDITION_NO_VALUE\",\"path\":\"second\",\"expression\":\"${b}\"}";
        String small = "\"a\":" + Walk.number(1);
        String[][] rows = {
                {"\"b\":" + Walk.yes(true), missing, "The condition of path first at gateway Gate gave no value: it orders a "
                        + "missing item and a whole number"},
                {small + ",\"b\":" + Walk.text("yes"), notTrueOrFalse,
                        "The condition of path second at gateway Gate gave no value: it gives a text"},
                {small, notTrueOrFalse, "The condition of path second at gateway Gate gave no value: it gives a missing item"},
                {small + ",\"b\":{\"type\":\"Boolean\",\"value\":null}", notTrueOrFalse,
                        "The condition of path second at gateway Gate gave no value: it gives null"}};
        for (String[] row : rows) {
            Walk walk = gate(GATE);
            walk.start("");
            Decision d = walk.done(row[0]);
            assertEquals("Gate", walk.at());
            assertEquals("ACTIVE", walk.instance().get("state").asText());
            assertEquals(row[1], Walk.incident(walk.instance()));
            assertEquals(row[2], walk.instance().get("incident").get("reason").asText());
            assertEquals("DONE", walk.job().get("state").asText(), "the done counted, and the gateway has no job");
            assertEquals(List.of(), d.issued());
        }
        Walk walk = gate(NO_DEFAULT);
        walk.start("");
        walk.done(small + ",\"b\":" + Walk.yes(false) + ",\"c\":" + Walk.number(1));
        assertEquals("Gate {\"code\":\"BUS_NO_PATH\"}", walk.at() + " " + Walk.incident(walk.instance()));
        assertEquals("Every condition of gateway Gate was false, and it has no default path",
                walk.instance().get("incident").get("reason").asText());
    }

    @Test
    void gatewaysInARowArePassedInOneDecisionAndOneWithOnePathOutTakesIt() throws Exception {
        Step join = Step.gateway("Join", List.of(Walk.path("on", "Last", null)), null);
        Step last = Step.gateway("Last", List.of(Walk.path("only", "Manual", "${a > 10}")), null);
        Step first = Step.gateway("Gate", List.of(Walk.path("p", "Join", "${a > 10}"), Walk.path("q", "Last", null)), "q");
        Walk walk = new Walk(CHECK, first, join, last, MANUAL, Step.end("End"));
        walk.start("");
        Decision d = walk.done("\"a\":" + Walk.number(11));
        assertEquals("Manual", walk.at());
        assertEquals(5, d.records().size());
        // One path out with a condition that is false is no path.
        walk = new Walk(CHECK, first, join, last, MANUAL, Step.end("End"));
        walk.start("");
        walk.done("\"a\":" + Walk.number(1));
        assertEquals("Last {\"code\":\"BUS_NO_PATH\"}", walk.at() + " " + Walk.incident(walk.instance()));
        // One path out that is the default is taken, its condition not worked out.
        walk = new Walk(CHECK, Step.gateway("Gate", List.of(Walk.path("only", "End", "${a}")), "only"), Step.end("End"));
        walk.start("");
        walk.done("");
        assertEquals("End complete", walk.at());
    }

    @Test
    void aPathBackToAnEarlierTaskIssuesANewJobWithItsOwnIdentity() throws Exception {
        Walk walk = new Walk(CHECK, Step.gateway("Gate", List.of(Walk.path("again", "Check", "${again}"),
                Walk.path("on", "End", null)), "on"), Step.end("End"));
        walk.start("");
        assertEquals("3-10-1-10", walk.job().get("id").asText());
        Decision d = walk.done("\"again\":" + Walk.yes(true));
        assertEquals("Check", walk.at());
        assertEquals("3-10-1-11 1 3 WAITING", walk.job().get("id").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft") + " " + walk.job().get("state").asText());
        assertEquals(List.of("check"), d.issued());
        assertEquals(5, d.records().size(), "the job done and the job issued are two records");
        walk.done("\"again\":" + Walk.yes(false));
        assertEquals("End complete", walk.at());
    }

    // ---- Inputs and outputs ------------------------------------------------------------------------------------------

    private static Step.Parameter parameter(String name, String body) {
        return new Step.Parameter(name, body);
    }

    @Test
    void aJobNamesItsWorkflowAndVersionAndCarriesItsInputsOverItsInstancesData() throws Exception {
        Walk walk = new Walk(CHECK.with(List.of(parameter("a", "${b}"), parameter("b", "fixed"), parameter("seen", "${a}"),
                parameter("seen", "${b > 1}"), parameter("none", ""), parameter("lost", "${missing}")), List.of()),
                Step.end("End"));
        walk.start("\"a\":" + Walk.number(1) + ",\"b\":" + Walk.number(2) + ",\"c\":" + Walk.text("c"));
        assertEquals("orders 1", walk.job().get("workflow").asText() + " " + walk.job().get("version"));
        // Each is worked out on the instance's data, not on the inputs before it; a later one of a name wins.
        assertEquals("{\"a\":" + Walk.number(2) + ",\"b\":" + Walk.text("fixed") + ",\"c\":" + Walk.text("c") + ",\"seen\":"
                + Walk.yes(true) + ",\"none\":{\"type\":\"Null\",\"value\":null},\"lost\":{\"type\":\"Null\",\"value\":null}}",
                walk.job().get("data").toString());
        assertEquals("{\"a\":" + Walk.number(1) + ",\"b\":" + Walk.number(2) + ",\"c\":" + Walk.text("c") + "}",
                walk.instance().get("data").toString(), "the instance's data stays its own");
    }

    @Test
    void aJobWhoseInputGivesNoValueIsIssuedIncidentAndTheInstanceWithIt() throws Exception {
        Walk walk = new Walk(CHECK.with(List.of(parameter("first", "1"), parameter("big", "${a > 10}"), parameter("last", "2")),
                List.of()), Step.end("End"));
        Decision d = walk.start("\"a\":" + Walk.text("x"));
        String cause = "{\"code\":\"BUS_PARAMETER_NO_VALUE\",\"input\":\"big\",\"expression\":\"${a > 10}\"";
        assertEquals(cause + ",\"job\":\"3-10-1-10\"}", Walk.incident(walk.instance()));
        assertEquals(cause + "}", Walk.incident(walk.job()));
        assertEquals("The input big of step Check gave no value: it orders a text and a whole number",
                walk.job().get("incident").get("reason").asText());
        assertEquals("INCIDENT 1 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        assertEquals("{\"a\":" + Walk.text("x") + ",\"first\":" + Walk.text("1") + "}", walk.job().get("data").toString(),
                "the inputs before it over the instance's data");
        assertEquals(4, d.records().size());
        assertEquals("ACTIVE", walk.instance().get("state").asText());
    }

    @Test
    void aJobWhoseInputTakesItsDataOverTheInstanceLimitIsIssuedIncident() throws Exception {
        Step task = CHECK.with(List.of(parameter("one", "${a}"), parameter("two", "${a}")), List.of());
        String data = "\"a\":" + Walk.text("x".repeat(100));
        int item = Walk.text("x".repeat(100)).length();
        // The data as the engine writes it: {"a":<item>,"one":<item>,"two":<item>}.
        int size = 2 + 4 + item + 1 + 6 + item + 1 + 6 + item;
        Walk within = new Walk(Decision.Limits.of(256 * 1024, size, 2048, 255, 1024 * 1024), task, Step.end("End"));
        within.start(data);
        assertEquals("WAITING", within.job().get("state").asText());
        assertEquals(size, within.job().get("data").toString().length());
        Walk over = new Walk(Decision.Limits.of(256 * 1024, size - 1, 2048, 255, 1024 * 1024), task, Step.end("End"));
        over.start(data);
        assertEquals("{\"code\":\"VAL_VARIABLE_MAP_TOO_LARGE\",\"input\":\"two\"}", Walk.incident(over.job()));
        assertEquals("The input two of step Check would take its job's data over the instance limit of " + (size - 1)
                + " bytes", over.instance().get("incident").get("reason").asText());
        assertTrue(over.job().get("data").has("one") && !over.job().get("data").has("two"));
    }

    @Test
    void aDonesOutputsAreWrittenOverItsResultWorkedOutOnTheResultThenTheInputsThenTheInstance() throws Exception {
        Step task = CHECK.with(List.of(parameter("in", "${a}"), parameter("both", "input"), parameter("kept", "input")),
                List.of(parameter("fromResult", "${r}"), parameter("fromInput", "${kept}"), parameter("fromInstance", "${a}"),
                        parameter("both", "${both}"), parameter("r", "${a > 1}"), parameter("again", "${r}"),
                        parameter("again", "last")));
        Walk walk = new Walk(task, Step.end("End"));
        walk.start("\"a\":" + Walk.number(2) + ",\"kept\":" + Walk.text("instance"));
        walk.done("\"r\":" + Walk.number(7) + ",\"both\":" + Walk.text("result") + ",\"in\":" + Walk.text("result"));
        JsonNode data = walk.instance().get("data");
        assertEquals(Walk.number(7), data.get("fromResult").toString());
        assertEquals(Walk.text("input"), data.get("fromInput").toString(), "an input before the instance's item of its name");
        assertEquals(Walk.number(2), data.get("fromInstance").toString());
        assertEquals(Walk.text("result"), data.get("both").toString(), "a result item under an input's name, by an output");
        assertEquals(Walk.yes(true), data.get("r").toString(), "an output over the result's item of its name");
        assertEquals(Walk.text("last"), data.get("again").toString(), "a later output of a name");
        assertFalse(data.has("in"), "a result item under an input's name is not the instance's");
        assertEquals(Walk.text("instance"), data.get("kept").toString(), "nor is an input");
        assertEquals("End complete", walk.at());
    }

    @Test
    void anOutputReadsAnOutputWrittenBeforeItAndAnInputsNameReadsTheWorkersItemOrTheInput() throws Exception {
        Step task = CHECK.with(List.of(parameter("in", "input"), parameter("only", "input")),
                List.of(parameter("r", "${a > 1}"), parameter("later", "${r}"), parameter("fresh", "${a > 1}"),
                        parameter("more", "${fresh}"), parameter("in", "replaced"), parameter("only", "replaced"),
                        parameter("fromWorker", "${in}"), parameter("fromInput", "${only}")));
        Walk walk = new Walk(task, Step.end("End"));
        walk.start("\"a\":" + Walk.number(2) + ",\"only\":" + Walk.text("instance"));
        walk.done("\"r\":" + Walk.number(7) + ",\"in\":" + Walk.text("worker"));
        JsonNode data = walk.instance().get("data");
        assertEquals(Walk.yes(true), data.get("later").toString(), "an earlier output before the worker's item of its name");
        assertEquals(Walk.yes(true), data.get("more").toString(), "an earlier output under a name no one else gives");
        // A name of an input reads the worker's item or the input, whatever an output before it wrote under that name.
        assertEquals(Walk.text("worker"), data.get("fromWorker").toString());
        assertEquals(Walk.text("input"), data.get("fromInput").toString());
        assertEquals(Walk.text("replaced") + " " + Walk.text("replaced"), data.get("in") + " " + data.get("only"));
        assertEquals("End complete", walk.at());
    }

    @Test
    void anOutputThatGivesNoValueIsAnIncidentAndNothingOfTheResultIsWritten() throws Exception {
        Walk walk = new Walk(Decision.Limits.of(256 * 1024, 200, 2048, 255, 1024 * 1024),
                CHECK.with(List.of(), List.of(parameter("ok", "1"), parameter("bad", "${r && a}"))), Step.end("End"));
        walk.start("\"a\":" + Walk.number(2));
        // Its data would be over the instance limit too, which is then not checked.
        Decision d = walk.done("\"r\":" + Walk.yes(true) + ",\"more\":" + Walk.text("x".repeat(300)));
        String cause = "{\"code\":\"BUS_PARAMETER_NO_VALUE\",\"output\":\"bad\",\"expression\":\"${r && a}\"";
        assertEquals(cause + ",\"job\":\"3-10-1-10\"}", Walk.incident(walk.instance()));
        assertEquals(cause + "}", Walk.incident(walk.job()));
        assertEquals("{\"a\":" + Walk.number(2) + "}", walk.instance().get("data").toString());
        assertEquals("INCIDENT 1 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        assertEquals(List.of(new Decision.Raised("BUS_PARAMETER_NO_VALUE", "3-10-1", "orders", "check")), d.raised());
        // A retry gives the job to a worker again, on a new try.
        walk.operator("retry");
        assertEquals("WAITING 2 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        walk.done("\"r\":" + Walk.yes(false));
        assertEquals("End complete", walk.at());
        // Outputs that give values are within the instance limit with the result, or the done is refused.
        Walk large = new Walk(Decision.Limits.of(256 * 1024, 200, 2048, 255, 1024 * 1024),
                CHECK.with(List.of(), List.of(parameter("copy", "${r}"))), Step.end("End"));
        large.start("");
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", large.refusable("\"r\":" + Walk.text("x".repeat(90))).code());
    }

    @Test
    void manyInputsOfOneNameAndOneLargeItemAreWorkedOutInTimeWithTheirNumber() throws Exception {
        // The item is measured once, not at each input: 20,000 times 240,000 characters would be 4.8 GB.
        List<Step.Parameter> inputs = new java.util.ArrayList<>();
        for (int k = 0; k < 20_000; k++) inputs.add(parameter("same", k % 2 == 0 ? "${a}" : "short"));
        inputs.add(parameter("same", "${b}"));
        String a = Walk.text("x".repeat(240_000));
        Walk walk = new Walk(Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024),
                CHECK.with(inputs, List.of()), Step.end("End"));
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> walk.start("\"a\":" + a + ",\"b\":" + Walk.number(1)));
        assertEquals("{\"a\":" + a + ",\"b\":" + Walk.number(1) + ",\"same\":" + Walk.number(1) + "}",
                walk.job().get("data").toString());
    }

    @Test
    void theInstancesDataIsHeldToItsLimitAsTheEngineWritesIt() throws Exception {
        for (String data : List.of("", "\"a\":" + Walk.number(1), "\"a\\\"ü\":" + Walk.text("ü\\n") + ",\"b\":"
                + "{\"type\":\"Json\",\"value\":{\"x\":[1.50,null]}}")) {
            int size = ("{" + data + "}").getBytes(StandardCharsets.UTF_8).length;
            for (int limit : new int[] {size, size - 1}) {
                Walk walk = new Walk(Decision.Limits.of(256 * 1024, limit, 2048, 255, 1024 * 1024), CHECK, Step.end("End"));
                Decision d = walk.decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{" + data + "}}");
                assertEquals(limit == size ? null : "VAL_VARIABLE_MAP_TOO_LARGE", d.code(), data);
            }
        }
    }

    @Test
    void manyOutputsOfOneLargeItemAreRefusedForTheInstanceLimitWithoutBeingWrittenOut() throws Exception {
        // Written out, the data would be 3 GB, more than one array holds: it is measured only up to the limit. Each
        // output reads the result's item, or each the output before it.
        for (boolean chained : new boolean[]{false, true}) {
            List<Step.Parameter> outputs = new java.util.ArrayList<>();
            for (int k = 0; k < 12_000; k++) outputs.add(parameter("o" + k, chained && k > 0 ? "${o" + (k - 1) + "}" : "${r}"));
            Walk walk = new Walk(CHECK.with(List.of(), outputs), Step.end("End"));
            walk.start("");
            assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", walk.refusable("\"r\":" + Walk.text("x".repeat(250_000))).code());
            assertEquals("WAITING", walk.job().get("state").asText());
        }
    }

    @Test
    void aValueThatReadsAsAnExpressionIsCarriedAsTheTextItIsAndNeverWorkedOut() throws Exception {
        // Only a workflow's text is an expression. Were one of these values worked out, it would give the item secret, or
        // true, and the gateway's first path would be taken or its condition give no value.
        for (String text : List.of("${secret}", "#{secret}", "${secret == 'hidden'}", "${a}")) {
            Step task = CHECK.with(List.of(parameter("in", "${a}")), List.of(parameter("out", "${r}")));
            Step gate = Step.gateway("Gate", List.of(Walk.path("hit", "Manual", "${a == secret || out == secret}"),
                    Walk.path("rest", "End", null)), "rest");
            Walk walk = new Walk(task, gate, SECOND[0], SECOND[1], SECOND[2]);
            walk.start("\"a\":" + Walk.text(text) + ",\"secret\":" + Walk.text("hidden"));
            assertEquals(Walk.text(text), walk.job().get("data").get("in").toString(), "an input copies the text");
            walk.done("\"r\":" + Walk.text(text));
            assertEquals(Walk.text(text), walk.instance().get("data").get("out").toString(), "an output copies the text");
            assertEquals("End complete", walk.at(), text);
            assertFalse(walk.instance().has("incident"), text);
        }
    }

    @Test
    void aConditionAsLargeAsALoadHoldsOnTextsAsLargeAsAnInstanceHoldsIsWorkedOutInTimeWithTheirSizes() throws Exception {
        // 16,384 comparisons of two equal texts of 250,000 characters, every one true, so every one is worked out: each
        // reads its two texts once and copies neither. The condition fits a load of the command limit, and the two
        // texts an instance of the instance limit.
        String condition = "a==b";
        for (int k = 0; k < 14; k++) condition = "(" + condition + ")&&(" + condition + ")";
        Step gate = Step.gateway("Gate", List.of(Walk.path("all", "Manual", "${" + condition + "}"),
                Walk.path("rest", "End", null)), "rest");
        Walk walk = new Walk(Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024), CHECK, gate, SECOND[0],
                SECOND[1], SECOND[2]);
        assertTrue(condition.length() < 256 * 1024);
        walk.start("\"a\":" + Walk.text("x".repeat(250_000)));
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> walk.done("\"b\":" + Walk.text("x".repeat(250_000))));
        assertEquals("Manual", walk.at());
    }

    @Test
    void aDonesValuesAreInTheirTypesForms() throws Exception {
        Walk walk = new Walk(CHECK, Step.end("End"));
        walk.start("");
        Decision d = walk.refusable("\"when\":{\"type\":\"Date\",\"value\":\"tomorrow\"}");
        assertEquals("VAL_VARIABLE_TYPE_UNSUPPORTED", d.code());
        walk.done("\"none\":{\"type\":\"Null\",\"value\":null}");
        assertEquals("{\"none\":{\"type\":\"Null\",\"value\":null}}", walk.instance().get("data").toString());
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static void assertFailure(int triesLeft, String asks, String state, int left) throws Exception {
        Decision d = worker("failure", "{" + REFERENCE + ",\"try\":1" + asks + "}", instance("ACTIVE", "Check"),
                job("IN_PROCESSING", 1, triesLeft));
        JsonNode job = JSON.readTree(d.records().get(state.equals("INCIDENT") ? 1 : 0).data());
        assertEquals("carried out", d.result(), asks);
        assertEquals(state, job.get("state").asText(), triesLeft + asks);
        assertEquals(left, job.get("triesLeft").asInt(), triesLeft + asks);
        assertEquals(1, job.get("try").asInt(), "the try stays until the job is Waiting again");
    }

    private static JsonNode failed(String asks) throws Exception {
        Decision d = worker("failure", "{" + REFERENCE + ",\"try\":1" + asks + "}", instance("ACTIVE", "Check"),
                job("IN_PROCESSING", 1, 3));
        carriedOut(d, 3);
        JsonNode job = record(d, 0, JOB_SUBJECT);
        assertEquals("RETRY_WAITING", job.get("state").asText(), asks);
        assertEquals(List.of(), WireContract.errors("Job", d.records().get(0).data()), asks);
        return job;
    }

    private static String report(int tryNumber, String kind) {
        return "{" + REFERENCE + ",\"try\":" + tryNumber + (kind.equals("error") ? ",\"errorCode\":\"E\"" : "") + "}";
    }

    private static String instance(String state, String step) {
        return "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"" + step + "\","
                + "\"state\":\"" + state + "\",\"revision\":20,\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42},"
                + "\"order\":{\"type\":\"String\",\"value\":\"ORD-1\"}}}";
    }

    private static String job(String state, int tryNumber, int triesLeft) {
        return "{\"kind\":\"job\",\"id\":\"1-7-1-20\",\"instance\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\",\"type\":\"check.credit\","
                + "\"try\":" + tryNumber + ",\"triesLeft\":" + triesLeft + ",\"state\":\"" + state + "\",\"revision\":30,"
                + "\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42}}"
                + (state.equals("RETRY_WAITING") ? ",\"wait\":\"PT10S\"" : "") + "}";
    }

    private static Decision worker(String kind, String body, String instance, String job) {
        return decide("cmd.1." + kind + ".worker-1.check.credit", body, instance, job);
    }

    private static Decision keeper(String kind, long revision, String instance, String job) {
        return decide("cmd.1." + kind + ".n2", "{\"job\":\"1-7-1-20\",\"revision\":" + revision + "}", instance, job);
    }

    private static Decision decide(String subject, String body, String instance, String job) {
        return decide(subject, body, instance, job, LIMITS);
    }

    private static Decision decide(String subject, String body, String instance, String job, Decision.Limits limits) {
        return Decide.of(1, AT, subject, bytes(body), HEAD, limits, found(instance, job), STEPS);
    }

    private static Found found(String instance, String job) {
        String instanceSubject = instance != null && instance.contains("\"1-8-1\"") ? "rec.1.inst.1-8-1.orders" : INSTANCE_SUBJECT;
        return new Found(instance == null ? null : new Found.Read(instanceSubject, bytes(instance)),
                job == null ? null : new Found.Read(JOB_SUBJECT, bytes(job)));
    }

    private static void carriedOut(Decision d, int records) throws Exception {
        carriedOut(d, records, "worker-1");
    }

    private static void carriedOut(Decision d, int records, String sender) throws Exception {
        JsonNode outcome = JSON.readTree(d.records().get(d.records().size() - 2).data());
        assertEquals("carried out", d.result(), outcome.path("reason").asText());
        assertEquals(records, d.records().size());
        assertEquals("rec.1.out." + sender + ".41", d.records().get(records - 2).subject());
        assertEquals(new Head("n1", 3L, AT), d.head());
    }

    private static void refused(Decision d, String code) throws Exception {
        refused(d, code, "worker-1");
    }

    private static void refused(Decision d, String code, String sender) throws Exception {
        assertEquals(2, d.records().size(), code + ": only the outcome and the head");
        assertEquals("rec.1.out." + sender + ".41", d.records().get(0).subject());
        JsonNode outcome = JSON.readTree(d.records().get(0).data());
        assertEquals(code, outcome.get("code").asText(), outcome.get("reason").asText());
    }

    private static JsonNode record(Decision d, int index, String subject) throws Exception {
        assertEquals(subject, d.records().get(index).subject());
        return JSON.readTree(d.records().get(index).data());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
