// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deadline of a call and its go ons, on a real NATS server, when the answer of the deadline's batch is lost and
 * when another engine takes the part between them; and a time that runs while the part is taken over. The deadline is
 * one batch, stored whole or not at all, and its go ons are in the part's commands before it: whichever engine goes on
 * ends the chain below the call and moves the instance along the deadline's path, each once.
 */
class DeadlineTakeoverTest extends TakenOver {

    private static final String ROOT = "rec.1.inst.1-900-1.orders";
    private static final String TIME = "rec.1.time.1-900-1.900";
    private static final String DUE = "2026-01-01T00:00:00Z";
    /** More instances below the call than one batch ends: 996 with the instance of the call and its time record. */
    private static final int LONG = 1100;

    @Test
    void aDeadlineWhoseAnswerIsLostIsFoundStoredWholeOrWrittenAgainWithItsGoOnOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records(1);
            Losing losing = new Losing(stored, null);
            start("n1", losing.connection(), new CountDownLatch(1));
            comes(900);
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the instance moved on by its go on");
            assertEquals(1, losing.lost.get(), stored + ": one answer lost");
            assertTheDeadlineOnceAndTheInstanceMovedOnOnce(1, stored + "");
            assertEquals("n1", head().holder());
            stop();
            processors.clear();
        }
    }

    @Test
    void aPartTakenOverBetweenADeadlineOfALongChainAndItsGoOnsEndsTheChainAndMovesTheInstanceOnOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records(LONG);
            // The first engine writes both go ons, then the deadline's batch, stored or not; it learns nothing of it,
            // and the second engine has taken the part by then.
            CountDownLatch gaveUp = new CountDownLatch(1);
            Losing losing = new Losing(stored, () -> {
                start("n2", connect(), new CountDownLatch(1));
                await(() -> "n2".equals(head().holder()), "the part taken by the second engine");
            });
            start("n1", losing.connection(), gaveUp);
            comes(900);
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the instance moved on by its go on");
            await(() -> at(below(LONG)).equals("Charge TERMINATED"), stored + ": the chain ended to its last instance");
            assertTrue(gaveUp.await(WAIT.toSeconds(), TimeUnit.SECONDS), stored + ": the first engine gives the part up");
            assertTheDeadlineOnceAndTheInstanceMovedOnOnce(LONG, stored + "");
            assertEquals("n2", head().holder());
            stop();
            processors.clear();
        }
    }

    @Test
    void aPartTakenOverWhileATimeRunsLeavesTheTimeAsItWas() throws Exception {
        records(0);
        start("n1", connect(), new CountDownLatch(1));
        real.jetStream().publish("cmd.1.start.client-1.waiting", text("{\"requestId\":\"r\"}"));
        await(() -> size("rec.1.out.client-1.1") == 1, "the start decided");
        String started = last("rec.1.out.client-1.1").get("instance").asText();
        String instance = "rec.1.inst." + started + ".waiting";
        long start = last(instance).get("time").get("start").asLong();
        String running = "rec.1.time." + started + "." + start;
        String before = last(instance) + " " + last(running);
        Instant due = Instant.parse(last(instance).get("time").get("due").asText());
        assertTrue(due.isAfter(Instant.now().plus(Duration.ofMinutes(50))), "an hour from its start: " + due);
        stop();
        processors.clear();
        real = connect();
        start("n2", connect(), new CountDownLatch(1));
        await(() -> "n2".equals(head().holder()), "the part taken by the second engine");
        assertEquals(before, last(instance) + " " + last(running));
        assertEquals(1, count("PART_1", running));
        real.jetStream().publish("cmd.1.time-passed.n2", text("{\"instance\":\"" + started + "\",\"start\":" + start + "}"));
        await(() -> at(instance).equals("Recover ACTIVE"), "the instance moved on by the second engine");
        assertEquals("ENDED " + due, last(running).get("state").asText() + " " + last(running).get("due").asText());
    }

    /**
     * The deadline's records, each written once, one go on for each thing the deadline did not do, and the instance
     * moved on once, with one job.
     */
    private void assertTheDeadlineOnceAndTheInstanceMovedOnOnce(int depth, String which) throws Exception {
        assertEquals(1, count("PART_1", "rec.1.out.n9.1"), which + ": the deadline's outcome stored once");
        for (int k = 1; k <= depth; k++) assertEquals("TERMINATED", last(below(k)).get("state").asText(), which + " " + k);
        assertEquals(2L * depth, count("PART_1", "rec.1.inst.*.billing"), which + ": each below, as it was and Terminated");
        assertEquals("CANCELLED", last(job(depth)).get("state").asText(), which);
        JsonNode time = last(TIME);
        assertEquals("ENDED " + DUE, time.get("state").asText() + " " + time.get("due").asText(), which);
        assertEquals(3, count("PART_1", ROOT), which + ": the instance, as it was, at the deadline and moved on");
        assertEquals("{}", last(ROOT).get("data").toString(), which + ": nothing copied");
        assertEquals(depth == LONG ? 2 : 1, count("COMMANDS_1", "cmd.1.go-on.*"), which + ": the go ons, each once");
        assertEquals(1, count("PART_1", "rec.1.job.1-900-1.>"), which + ": one job of the step the deadline leads to");
        Thread.sleep(500);
        assertEquals(3, count("PART_1", ROOT), which + ": and no more after it");
    }

    // ---- commands and records ----------------------------------------------------------------------------------------

    private static String below(int k) {
        return "rec.1.inst.1-900-" + (k + 1) + ".billing";
    }

    private static String job(int k) {
        return "rec.1.job.1-900-" + (k + 1) + ".1-900-" + (k + 1) + "-900.charge";
    }

    /**
     * The part's records before the deadline: an instance of orders at its call Pay, whose deadline leads to the task
     * Recover, and a chain of {@code depth} instances of billing below it, each at its call of the next and the last at
     * its task Charge, with its job Waiting. With no depth, the workflows alone.
     */
    private void records(int depth) throws Exception {
        streams();
        Duration wait = Duration.ofSeconds(10);
        List<Step.Deadline> hour = List.of(new Step.Deadline("TooLate", Loaded.duration("PT1H"), "Recover"));
        Step recover = Step.task("Recover", "recover", 3, wait).to("End");
        put(Version.subject("orders", 1), Version.record(new Workflow("orders", List.of(
                Step.call("Pay", "billing", Step.Binding.LATEST, null).until(hour).to("End"), recover, Step.end("End"))),
                1, 1, "<file/>"));
        put(Version.subject("billing", 1), Version.record(new Workflow("billing", Loaded.line(
                Step.call("Next", "billing", Step.Binding.LATEST, null), Step.task("Charge", "charge", 3, wait),
                Step.end("End"))), 1, 1, "<file/>"));
        put(Version.subject("waiting", 1), Version.record(new Workflow("waiting", List.of(
                Step.timer("Pause", Loaded.duration("PT1H")).to("Recover"), recover, Step.end("End"))), 1, 1, "<file/>"));
        if (depth == 0) return;
        put(ROOT, text("{\"kind\":\"instance\",\"id\":\"1-900-1\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Pay\","
                + "\"state\":\"ACTIVE\",\"revision\":900,\"data\":{},\"calledInstance\":\"1-900-2\",\"time\":{"
                + "\"event\":\"TooLate\",\"due\":\"" + DUE + "\",\"start\":900}}"));
        put(TIME, text("{\"kind\":\"time\",\"instance\":\"1-900-1\",\"start\":900,\"event\":\"TooLate\",\"due\":\"" + DUE
                + "\",\"state\":\"RUNNING\"}"));
        for (int k = 1; k <= depth; k++) {
            put(below(k), text("{\"kind\":\"instance\",\"id\":\"1-900-" + (k + 1) + "\",\"workflow\":\"billing\","
                    + "\"version\":1,\"step\":\"" + (k < depth ? "Next" : "Charge") + "\",\"state\":\"ACTIVE\","
                    + "\"revision\":900,\"data\":{},\"callingInstance\":\"1-900-" + k + "\""
                    + (k < depth ? ",\"calledInstance\":\"1-900-" + (k + 2) + "\"" : "") + "}"));
        }
        String id = "1-900-" + (depth + 1);
        put(job(depth), text("{\"kind\":\"job\",\"id\":\"" + id + "-900\",\"instance\":\"" + id + "\",\"workflow\":\"billing\","
                + "\"version\":1,\"step\":\"Charge\",\"type\":\"charge\",\"try\":1,\"triesLeft\":3,\"state\":\"WAITING\","
                + "\"revision\":900,\"data\":{}}"));
    }

    /** The time of the step of the instance of orders that started at {@code start} has come, the part's first command. */
    private void comes(long start) throws Exception {
        real.jetStream().publish("cmd.1.time-passed.n9", text("{\"instance\":\"1-900-1\",\"start\":" + start + "}"));
    }

    private int size(String subject) {
        try {
            return (int) count("PART_1", subject);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
