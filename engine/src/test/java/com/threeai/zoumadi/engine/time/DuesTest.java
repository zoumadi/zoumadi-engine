// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.time;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * When the time keeper's commands are due: a Retry waiting job at its
 * record's time and its wait, an In processing job at its record's time and its type's work bound, a start of a step at
 * its due moment while its time record runs, and a job in any other state or a time that has ended at no time.
 */
class DuesTest {

    private static final Instant T = Instant.parse("2026-10-31T10:00:00Z");
    private static final String CHECK = "rec.1.job.1-7-1.1-7-1-20.check.credit";
    private static final String SHIP = "rec.1.job.1-7-1.1-7-1-21.ship";

    private final Dues dues = new Dues(type -> type.equals("ship") ? Duration.ofSeconds(30) : Duration.ofMinutes(5));

    @Test
    void aRetryWaitingJobIsDueAtItsRecordsTimeAndItsWait() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT10S\""), T);
        assertEquals(new Dues.Due(1, "1-7-1-20", 30, "wait-passed", T.plusSeconds(10)), dues.next());
    }

    @Test
    void aWaitOrAWorkBoundThatWouldPassAfterTheLastTimeTheEngineCanCountDoesNotPass() {
        for (String wait : List.of("PT9600000000000H", "PT9223372036854775807S")) {
            Dues waits = new Dues(type -> Duration.ofMinutes(5));
            waits.seen(1, CHECK, job("1-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"" + wait + "\""), T);
            assertEquals(new Dues.Due(1, "1-7-1-20", 30, "wait-passed", Instant.MAX), waits.next(), wait);
        }
        Dues bounds = new Dues(type -> Duration.ofSeconds(Long.MAX_VALUE));
        bounds.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        assertEquals(new Dues.Due(1, "1-7-1-20", 30, "bound-passed", Instant.MAX), bounds.next());
    }

    @Test
    void aTakenJobIsDueAtItsRecordsTimeAndItsTypesWorkBoundTheEarliestFirst() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        assertEquals(new Dues.Due(1, "1-7-1-20", 30, "bound-passed", T.plus(Duration.ofMinutes(5))), dues.next());
        dues.seen(1, SHIP, job("1-7-1-21", "ship", "IN_PROCESSING", 31, ""), T.plusSeconds(1));
        assertEquals(new Dues.Due(1, "1-7-1-21", 31, "bound-passed", T.plusSeconds(31)), dues.next(),
                "each type's own work bound");
    }

    @Test
    void aLaterRecordOfTheJobReplacesItsEarlierOneAndAJobInAnyOtherStateIsNotDue() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        // A still working writes the job again: its work bound runs from that record.
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 35, ""), T.plusSeconds(60));
        assertEquals(new Dues.Due(1, "1-7-1-20", 35, "bound-passed", T.plusSeconds(360)), dues.next());
        for (String state : List.of("WAITING", "INCIDENT", "DONE", "ERROR_CAUGHT", "CANCELLED")) {
            dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 40, ""), T);
            dues.seen(1, CHECK, job("1-7-1-20", "check.credit", state, 41, ""), T);
            assertNull(dues.next(), state);
        }
    }

    @Test
    void onceItsCommandIsTakenARevisionIsNotDueAgainAndOneTheBrokerDidNotTakeIsDueAgainLater() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        Dues.Due due = dues.next();
        dues.later(due, T.plusSeconds(301));
        assertEquals(new Dues.Due(1, "1-7-1-20", 30, "bound-passed", T.plusSeconds(301)), dues.next());
        dues.sent(dues.next());
        assertNull(dues.next(), "a revision's command is written once");
    }

    @Test
    void forgettingAPartDropsItsJobsAndNoOther() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        dues.seen(2, "rec.2.job.2-7-1.2-7-1-20.check.credit", job("2-7-1-20", "check.credit", "IN_PROCESSING", 30, ""),
                T.plusSeconds(5));
        dues.forget(1);
        assertEquals(2, dues.next().part());
        dues.forget(2);
        assertNull(dues.next());
    }

    @Test
    void aRecordNotInItsFormIsNotDue() {
        dues.seen(1, CHECK, "{\"kind\":\"job\"}".getBytes(StandardCharsets.UTF_8), T);
        dues.seen(1, CHECK, "not json".getBytes(StandardCharsets.UTF_8), T);
        assertNull(dues.next());
    }

    @Test
    void aRunningTimeIsDueAtItsMomentForItsStartBesideTheJobsAndAnEndedOneIsNot() {
        dues.seen(1, CHECK, job("1-7-1-20", "check.credit", "IN_PROCESSING", 30, ""), T);
        dues.seen(1, "rec.1.time.1-7-1.20", time("1-7-1", 20, T.plusSeconds(60), "RUNNING"), T.minusSeconds(9000));
        Dues.Due first = new Dues.Due(1, "1-7-1", 20, "time-passed", T.plusSeconds(60));
        assertEquals(first, dues.next(), "at its own moment, whenever its record was stored");
        // The step started again: the earlier start's record ends, and the new one has its own.
        dues.seen(1, "rec.1.time.1-7-1.31", time("1-7-1", 31, T.plusSeconds(90), "RUNNING"), T);
        assertEquals(first, dues.next());
        dues.seen(1, "rec.1.time.1-7-1.20", time("1-7-1", 20, T.plusSeconds(60), "ENDED"), T);
        assertEquals(new Dues.Due(1, "1-7-1", 31, "time-passed", T.plusSeconds(90)), dues.next());
        dues.later(dues.next(), T.plusSeconds(91));
        dues.sent(dues.next());
        assertEquals("bound-passed", dues.next().kind(), "a start's command is written once, and the job's is still owed");
        // Of two starts, one's command written leaves the other's.
        dues.seen(1, "rec.1.time.1-8-1.40", time("1-8-1", 40, T, "RUNNING"), T);
        dues.seen(1, "rec.1.time.1-8-1.41", time("1-8-1", 41, T, "RUNNING"), T);
        dues.sent(dues.next());
        assertEquals(new Dues.Due(1, "1-8-1", 41, "time-passed", T), dues.next());
        // The earliest moment a time leads to, and the last.
        for (String moment : List.of("9999-12-31T23:59:59.999999999Z", "-999999999-01-01T00:00:00Z")) {
            dues.seen(1, "rec.1.time.1-9-1.50", time("1-9-1", 50, Instant.parse(moment), "RUNNING"), T);
            assertEquals(moment.startsWith("-"), dues.next().at().equals(Instant.parse(moment)), "due before all others");
        }
        dues.forget(1);
        assertNull(dues.next(), "a part forgotten is owed nothing");
    }

    @Test
    void aTimeRecordNotInItsFormIsNotDue() {
        String subject = "rec.1.time.1-7-1.20";
        String good = new String(time("1-7-1", 20, T, "RUNNING"), StandardCharsets.UTF_8);
        for (String record : List.of("not json", "[]", good.replace("\"time\"", "\"job\""), good.replace("1-7-1", "1-7-2"),
                good.replace(":20,", ":21,"), good.replace(":20,", ":\"20\","), good.replace("\"event\":\"TooLate\",", ""),
                good.replace(T.toString(), "tomorrow"), good.replace("RUNNING", "PAUSED"))) {
            dues.seen(1, subject, record.getBytes(StandardCharsets.UTF_8), T);
            assertNull(dues.next(), record);
        }
        dues.seen(1, "rec.1.time.1-7-1", good.getBytes(StandardCharsets.UTF_8), T);
        assertNull(dues.next(), "under a subject that names no start");
        dues.seen(1, subject, good.getBytes(StandardCharsets.UTF_8), T);
        assertEquals("time-passed", dues.next().kind());
    }

    private static byte[] time(String instance, long start, Instant due, String state) {
        return ("{\"kind\":\"time\",\"instance\":\"" + instance + "\",\"start\":" + start + ",\"event\":\"TooLate\",\"due\":\""
                + due + "\",\"state\":\"" + state + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] job(String id, String type, String state, long revision, String more) {
        return ("{\"kind\":\"job\",\"id\":\"" + id + "\",\"instance\":\"" + id.substring(0, id.lastIndexOf('-'))
                + "\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Check\",\"type\":\"" + type
                + "\",\"try\":1,\"triesLeft\":3,\"state\":\"" + state + "\",\"revision\":" + revision + ",\"data\":{}"
                + more + "}").getBytes(StandardCharsets.UTF_8);
    }
}
