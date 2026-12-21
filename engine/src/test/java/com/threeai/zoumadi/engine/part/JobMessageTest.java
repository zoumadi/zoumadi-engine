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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The job's message on the channel of its type: every
 * job a decision makes Waiting, under the job and the decision as its message identity, and no other job.
 */
class JobMessageTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Head HEAD = new Head("n1", 3L, 40);
    private static final long AT = 41;
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final String INSTANCE_SUBJECT = "rec.1.inst.1-7-1.orders";
    private static final String JOB_SUBJECT = "rec.1.job.1-7-1.1-7-1-20.check.credit";
    private static final String REFERENCE = "\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"1-7-1-20\"";
    private static final String INCIDENT = ",\"incident\":{\"code\":\"BUS_RETRIES_EXHAUSTED\",\"reason\":\"r\",\"job\":\"1-7-1-20\"}";
    /** Check, then Ship, a service task of type ship, then the end. */
    private static final Version ORDERS = Loaded.version("orders", 2,
            Step.task("Check", "check.credit", 3, Duration.ofSeconds(10)), Step.task("Ship", "ship", 2, Duration.ofSeconds(10)),
            Step.end("End"));
    private static final Steps STEPS = (workflow, version) -> ORDERS;

    @Test
    void aJobADecisionMakesWaitingIsWrittenToItsTypesChannelAsTheJobAndTheDecision() throws Exception {
        // A done issues the next step's job, Waiting.
        Decision done = decide("done.worker-1.check.credit", "{" + REFERENCE + ",\"try\":1}", instance("ACTIVE", ""),
                job("IN_PROCESSING", ""));
        assertMessage(done, "job.1.ship.1-7-1-41", "1-7-1-41:41", "rec.1.job.1-7-1.1-7-1-41.ship");
        // A wait time or a work bound passing, a lift and a retry make the step's job Waiting again.
        assertMessage(keeper("wait-passed", job("RETRY_WAITING", "")), "job.1.check.credit.1-7-1-20", "1-7-1-20:41",
                JOB_SUBJECT);
        assertMessage(keeper("bound-passed", job("IN_PROCESSING", "")), "job.1.check.credit.1-7-1-20", "1-7-1-20:41",
                JOB_SUBJECT);
        assertMessage(operator("lift", instance("RESTRICTED", ""), job("IN_PROCESSING", "")), "job.1.check.credit.1-7-1-20",
                "1-7-1-20:41", JOB_SUBJECT);
        assertMessage(operator("retry", instance("ACTIVE", INCIDENT), job("INCIDENT", INCIDENT)),
                "job.1.check.credit.1-7-1-20", "1-7-1-20:41", JOB_SUBJECT);
    }

    @Test
    void aDecisionThatMakesNoJobWaitingWritesNoJobToAChannel() {
        assertEquals(List.of(), decide("take.worker-1.check.credit", "{" + REFERENCE + "}", instance("ACTIVE", ""),
                job("WAITING", "")).messages(), "a take");
        assertEquals(List.of(), decide("working.worker-1.check.credit", "{" + REFERENCE + "}", instance("ACTIVE", ""),
                job("IN_PROCESSING", "")).messages(), "a still working");
        assertEquals(List.of(), decide("failure.worker-1.check.credit", "{" + REFERENCE + ",\"try\":1}",
                instance("ACTIVE", ""), job("IN_PROCESSING", "")).messages(), "a failure with tries left");
        assertEquals(List.of(), decide("error.worker-1.check.credit", "{" + REFERENCE + ",\"try\":1,\"errorCode\":\"E\"}",
                instance("ACTIVE", ""), job("IN_PROCESSING", "")).messages(), "a business error");
        assertEquals(List.of(), decide("done.worker-1.check.credit", "{\"instance\":\"1-7-1\",\"step\":\"Ship\","
                        + "\"job\":\"1-7-1-20\",\"try\":1}", instance("ACTIVE", "").replace("\"Check\"", "\"Ship\""),
                job("IN_PROCESSING", "").replace("\"Check\"", "\"Ship\"")).messages(), "a done at the last step");
        assertEquals(List.of(), operator("restrict", instance("ACTIVE", ""), job("WAITING", "")).messages(), "a restrict");
        assertEquals(List.of(), operator("cancel", instance("ACTIVE", ""), job("WAITING", "")).messages(), "a cancel");
        // A refused command, and one that faults its instance, change no job.
        assertEquals(List.of(), decide("take.worker-1.check.credit", "{" + REFERENCE + "}", instance("ACTIVE", ""),
                job("DONE", "")).messages(), "a refused take");
        assertEquals(List.of(), Decide.of(1, AT, "cmd.1.wait-passed.n2", bytes("{\"job\":\"1-7-1-20\",\"revision\":30}"),
                HEAD, LIMITS, found(instance("ACTIVE", ""), "{\"kind\":\"job\"}"), STEPS).messages(), "a Faulted instance");
    }

    @Test
    void aJobIsCountedIssuedByTheDecisionThatIssuesItAndByNoOther() {
        // A done issues the next step's job.
        assertEquals(List.of("ship"), decide("done.worker-1.check.credit", "{" + REFERENCE + ",\"try\":1}",
                instance("ACTIVE", ""), job("IN_PROCESSING", "")).issued(), "a done");
        // A job made Waiting again was issued before.
        assertEquals(List.of(), keeper("wait-passed", job("RETRY_WAITING", "")).issued(), "a wait time passing");
        assertEquals(List.of(), keeper("bound-passed", job("IN_PROCESSING", "")).issued(), "a work bound passing");
        assertEquals(List.of(), operator("lift", instance("RESTRICTED", ""), job("IN_PROCESSING", "")).issued(), "a lift");
        assertEquals(List.of(), operator("retry", instance("ACTIVE", INCIDENT), job("INCIDENT", INCIDENT)).issued(),
                "a retry");
        // A refused command issues none.
        Decision refused = decide("done.worker-1.check.credit", "{" + REFERENCE + ",\"try\":2}", instance("ACTIVE", ""),
                job("IN_PROCESSING", ""));
        assertEquals("refused", refused.result(), "a done for another try");
        assertEquals(List.of(), refused.issued(), "a refused done");
    }

    @Test
    void aJobIssuedIncidentIsNoMessageAndNotIssuedAndTheRetryThatMakesItWaitingWritesIt() throws Exception {
        Walk walk = new Walk(Step.task("Check", "check", 3, Duration.ofSeconds(10)).with(
                List.of(new Step.Parameter("i", "${a > 1}")), List.of()), Step.end("End"));
        Decision start = walk.start("");
        assertEquals(List.of(), start.messages());
        assertEquals(List.of(), start.issued());
        assertEquals(List.of(new Decision.Raised("BUS_PARAMETER_NO_VALUE", "3-10-1", "orders", "check")), start.raised());
        Decision again = walk.operator("retry");
        assertEquals(List.of(), again.messages());
        walk.set("a", Walk.number(2));
        Decision retry = walk.operator("retry");
        assertEquals(List.of("job.3.check.3-10-1-10"), retry.messages().stream().map(JobMessage::subject).toList());
        assertEquals(List.of(), retry.issued());
        // An incident at a gateway, which has no job.
        Walk gateway = new Walk(Step.gateway("Gate", List.of(Walk.path("p", "End", "${a}")), null), Step.end("End"));
        Decision stopped = gateway.start("\"a\":" + Walk.yes(false));
        assertEquals(List.of(new Decision.Raised("BUS_NO_PATH", "3-10-1", "orders", null)), stopped.raised());
        assertEquals(List.of(), stopped.messages());
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static void assertMessage(Decision d, String subject, String id, String record) throws Exception {
        assertEquals("carried out", d.result(), new String(d.records().get(d.records().size() - 2).data(),
                StandardCharsets.UTF_8));
        assertEquals(1, d.messages().size(), subject);
        JobMessage message = d.messages().get(0);
        assertEquals(subject, message.subject());
        assertEquals(id, message.id(), "the job and the decision that made it Waiting");
        Record written = d.records().stream().filter(r -> r.subject().equals(record)).findFirst().orElseThrow();
        assertArrayEquals(written.data(), message.data(), "the job record as the decision wrote it");
        JsonNode job = JSON.readTree(message.data());
        assertEquals("WAITING", job.get("state").asText());
        assertEquals(AT, job.get("revision").asLong());
        assertEquals(List.of(), WireContract.errors("Job", message.data()));
    }

    private static String instance(String state, String more) {
        return "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                + "\"state\":\"" + state + "\",\"revision\":20,\"data\":{\"order\":{\"type\":\"String\",\"value\":\"ORD-1\"}}"
                + more + "}";
    }

    private static String job(String state, String more) {
        return "{\"kind\":\"job\",\"id\":\"1-7-1-20\",\"instance\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\",\"type\":\"check.credit\","
                + "\"try\":1,\"triesLeft\":" + (state.equals("INCIDENT") ? 0 : 3) + ",\"state\":\"" + state + "\","
                + "\"revision\":30,\"data\":{\"order\":{\"type\":\"String\",\"value\":\"ORD-1\"}}"
                + (state.equals("RETRY_WAITING") ? ",\"wait\":\"PT10S\"" : "") + more + "}";
    }

    private static Decision decide(String channel, String body, String instance, String job) {
        return Decide.of(1, AT, "cmd.1." + channel, bytes(body), HEAD, LIMITS, found(instance, job), STEPS);
    }

    private static Decision keeper(String kind, String job) {
        return decide(kind + ".n2", "{\"job\":\"1-7-1-20\",\"revision\":30}", instance("ACTIVE", ""), job);
    }

    private static Decision operator(String kind, String instance, String job) {
        return decide(kind + ".operator-1", "{\"instance\":\"1-7-1\"}", instance, job);
    }

    private static Found found(String instance, String job) {
        return new Found(new Found.Read(INSTANCE_SUBJECT, bytes(instance)), new Found.Read(JOB_SUBJECT, bytes(job)));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
