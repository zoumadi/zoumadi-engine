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
 * record's time and its wait, an In processing job at its record's time and its type's work bound, and a job in any
 * other state at no time.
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

    private static byte[] job(String id, String type, String state, long revision, String more) {
        return ("{\"kind\":\"job\",\"id\":\"" + id + "\",\"instance\":\"" + id.substring(0, id.lastIndexOf('-'))
                + "\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Check\",\"type\":\"" + type
                + "\",\"try\":1,\"triesLeft\":3,\"state\":\"" + state + "\",\"revision\":" + revision + ",\"data\":{}"
                + more + "}").getBytes(StandardCharsets.UTF_8);
    }
}
