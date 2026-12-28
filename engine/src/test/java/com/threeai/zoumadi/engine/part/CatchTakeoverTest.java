// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A catch on a call step and its go on, on a real NATS server, when the answer of the catch's batch is lost and when
 * another engine takes the part between the two. The catch is one batch, stored whole or not at all, and its go on is
 * in the part's commands before it: whichever engine goes on finds the catching instance at its error event and moves
 * it along the event's path once.
 */
class CatchTakeoverTest extends TakenOver {

    private static final String ROOT = "rec.1.inst.1-900-1.orders";
    private static final String CALLED = "rec.1.inst.1-900-2.billing";
    private static final String JOB = "rec.1.job.1-900-2.1-900-2-900.charge";

    @Test
    void aCatchWhoseAnswerIsLostIsFoundStoredWholeOrWrittenAgainAndItsGoOnMovesTheInstanceOnOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records();
            Losing losing = new Losing(stored, null);
            start("n1", losing.connection(), new CountDownLatch(1));
            error();
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the catching instance moved on by its go on");
            assertEquals(1, losing.lost.get(), stored + ": one answer lost");
            assertTheCatchOnceAndTheInstanceMovedOnOnce(stored + "");
            assertEquals("n1", head().holder());
            stop();
            processors.clear();
        }
    }

    @Test
    void aPartTakenOverBetweenACatchAndItsGoOnMovesTheInstanceOnAlongTheEventsPathOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records();
            // The first engine writes the go on, then its catch's batch, stored or not; it learns nothing of it, and
            // the second engine has taken the part by then.
            CountDownLatch gaveUp = new CountDownLatch(1);
            Losing losing = new Losing(stored, () -> {
                start("n2", connect(), new CountDownLatch(1));
                await(() -> "n2".equals(head().holder()), "the part taken by the second engine");
            });
            start("n1", losing.connection(), gaveUp);
            error();
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the catching instance moved on by its go on");
            assertTrue(gaveUp.await(WAIT.toSeconds(), TimeUnit.SECONDS), stored + ": the first engine gives the part up");
            assertTheCatchOnceAndTheInstanceMovedOnOnce(stored + "");
            assertEquals("n2", head().holder());
            stop();
            processors.clear();
        }
    }

    /** The catch's records, each written once, one go on in the commands, and the instance moved on once, with one job. */
    private void assertTheCatchOnceAndTheInstanceMovedOnOnce(String which) throws Exception {
        assertEquals("Charge TERMINATED", at(CALLED), which);
        assertEquals("ERROR_CAUGHT", last(JOB).get("state").asText(), which);
        assertEquals("{\"code\":{\"type\":\"String\",\"value\":\"E\"}}", last(ROOT).get("data").toString(), which);
        assertEquals(1, count("PART_1", "rec.1.out.worker-1.1"), which + ": the catch's outcome stored once");
        assertEquals(2, count("PART_1", CALLED), which + ": the instance below, as it was and Terminated");
        assertEquals(3, count("PART_1", ROOT), which + ": the catching instance, as it was, at its event and moved on");
        assertEquals(1, count("COMMANDS_1", "cmd.1.go-on.*"), which + ": one go on in the part's commands");
        assertEquals(1, count("PART_1", "rec.1.job.1-900-1.>"), which + ": one job of the step the event's path leads to");
        Thread.sleep(500);
        assertEquals(3, count("PART_1", ROOT), which + ": and no more after it");
    }

    // ---- commands and records ----------------------------------------------------------------------------------------

    /**
     * The streams, as the start makes them, and the part's records before the error: an instance of orders at its call
     * Pay, whose error event catches every code and leads to the task Recover, and the instance of billing it called
     * at its task Charge, with its job Waiting.
     */
    private void records() throws Exception {
        streams();
        Duration wait = Duration.ofSeconds(10);
        Step pay = Step.call("Pay", "billing", Step.Binding.LATEST, null)
                .catching(List.of(new Step.Catch("Any", null, "Recover", "code", null))).to("End");
        put(Version.subject("orders", 1), Version.record(new Workflow("orders", Loaded.line(pay,
                Step.task("Recover", "recover", 3, wait), Step.end("End"))), 1, 1, "<file/>"));
        put(Version.subject("billing", 1), Version.record(new Workflow("billing", Loaded.line(
                Step.task("Charge", "charge", 3, wait), Step.end("End"))), 1, 1, "<file/>"));
        put(ROOT, text("{\"kind\":\"instance\",\"id\":\"1-900-1\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Pay\","
                + "\"state\":\"ACTIVE\",\"revision\":900,\"data\":{},\"calledInstance\":\"1-900-2\"}"));
        put(CALLED, text("{\"kind\":\"instance\",\"id\":\"1-900-2\",\"workflow\":\"billing\",\"version\":1,"
                + "\"step\":\"Charge\",\"state\":\"ACTIVE\",\"revision\":900,\"data\":{},\"callingInstance\":\"1-900-1\"}"));
        put(JOB, text("{\"kind\":\"job\",\"id\":\"1-900-2-900\",\"instance\":\"1-900-2\",\"workflow\":\"billing\","
                + "\"version\":1,\"step\":\"Charge\",\"type\":\"charge\",\"try\":1,\"triesLeft\":3,\"state\":\"WAITING\","
                + "\"revision\":900,\"data\":{}}"));
    }

    /** The worker's business error of the job, the part's first command. */
    private void error() throws Exception {
        real.jetStream().publish("cmd.1.error.worker-1.charge", text("{\"instance\":\"1-900-2\",\"step\":\"Charge\","
                + "\"job\":\"1-900-2-900\",\"try\":1,\"errorCode\":\"E\"}"));
    }
}
