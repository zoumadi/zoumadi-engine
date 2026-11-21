// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A refusal of what the engine writes or reads, sorted and named by their codes: the
 * head's condition means another processor took the part; a room that is full, and a refusal because of the broker
 * object, are met by writing again; a refusal because of the record makes its instance Faulted.
 */
class RefusalsTest {

    @Test
    void theHeadsConditionMeansAnotherProcessorTookThePart() {
        assertEquals(Refusals.What.TAKEN, Refusals.ofWrite(Refusals.Room.RECORDS, 10071, "wrong last sequence: 41").what());
    }

    @Test
    void aFullRoomIsWrittenAgainWithItsCode() {
        // 10077 with the room in its text, as the probes measured on 2.15.3; a server's or an account's storage, which
        // were not probed, by their codes.
        for (Object[] refused : List.of(new Object[] {10077, "maximum bytes exceeded"},
                new Object[] {10077, "maximum messages exceeded"},
                new Object[] {10047, "insufficient storage resources available"},
                new Object[] {10023, "insufficient resources"})) {
            int code = (int) refused[0];
            String text = (String) refused[1];
            assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_PART_RECORDS_CAPACITY_EXHAUSTED"),
                    Refusals.ofWrite(Refusals.Room.RECORDS, code, text), text);
            assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_JOB_STREAM_CAPACITY_EXHAUSTED"),
                    Refusals.ofWrite(Refusals.Room.JOBS, code, text), text);
            assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_COMMAND_LOG_CAPACITY_EXHAUSTED"),
                    Refusals.ofWrite(Refusals.Room.COMMANDS, code, text), text);
        }
    }

    @Test
    void aRefusalBecauseOfTheBrokerObjectIsWrittenAgainWithTheBrokersNumber() {
        // The engine checks each record against the broker's largest message, so a stream that refuses one for its
        // own largest message has a setting the deployment gave it.
        assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_PART_RECORDS_BROKER_REFUSAL_10054"),
                Refusals.ofWrite(Refusals.Room.RECORDS, 10054, "message size exceeds maximum allowed"));
        assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_PART_RECORDS_BROKER_REFUSAL_10077"),
                Refusals.ofWrite(Refusals.Room.RECORDS, 10077, "the store failed"));
        assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_JOB_STREAM_BROKER_REFUSAL_10059"),
                Refusals.ofWrite(Refusals.Room.JOBS, 10059, "stream not found"));
        assertEquals(new Refusals.Refusal(Refusals.What.AGAIN, "SYS_COMMAND_LOG_BROKER_REFUSAL_10060"),
                Refusals.ofWrite(Refusals.Room.COMMANDS, 10060, "expected stream does not match"));
    }

    @Test
    void aRefusalBecauseOfTheRecordMakesItsInstanceFaulted() {
        assertEquals(new Refusals.Refusal(Refusals.What.FAULT, "SYS_PART_RECORDS_BROKER_REFUSAL_10097"),
                Refusals.ofWrite(Refusals.Room.RECORDS, 10097, "header size exceeds maximum allowed of 64k"));
    }

    @Test
    void aReadTheBrokerRefusesIsNamedByItsNumber() {
        assertEquals("SYS_BROKER_READ_REFUSAL_10059", Refusals.ofRead(10059));
    }
}
