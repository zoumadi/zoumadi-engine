// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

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
    private static final Steps STEPS = new Steps() {
        @Override
        public int tries(String workflow, long version, String step) {
            return 3;
        }

        @Override
        public Next next(String workflow, long version, String step) {
            return step.equals("Check") ? new Next("Ship", Next.What.TASK, "ship", 2) : new Next("End", Next.What.END, null, 0);
        }

        @Override
        public Duration wait(String workflow, long version, String step) {
            return Duration.ofSeconds(10);
        }
    };
    private static final List<String> STATES = List.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "DONE", "INCIDENT",
            "CANCELLED");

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
        for (String state : List.of("RETRY_WAITING", "DONE", "INCIDENT", "CANCELLED")) {
            for (String kind : List.of("done", "failure", "error")) {
                refused(worker(kind, report(1, kind), instance("ACTIVE", "Check"), job(state, 1, 3)), "BUS_INVALID_STATE");
            }
        }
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
        return "{\"kind\":\"job\",\"id\":\"1-7-1-20\",\"instance\":\"1-7-1\",\"step\":\"Check\",\"type\":\"check.credit\","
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
