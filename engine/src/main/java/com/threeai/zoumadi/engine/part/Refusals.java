// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.start.BrokerCodes;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * A refusal of what the engine writes or reads, sorted and named by their codes. Of a part's records, the head's condition means another processor took the part; a refusal
 * because of the record is an error the engine did not foresee, and its instance becomes Faulted; every other refusal,
 * a full room among them, is met by writing again, and the part does not go on meanwhile. A read is named by the broker's number.
 */
public final class Refusals {

    /** The broker's code when the head is no longer the one the write was conditional on. */
    static final int TAKEN_CODE = BrokerCodes.WRONG_LAST_SEQUENCE;
    /**
     * A full room: a store that failed for the stream's room, as the probes measured on NATS 2.15.4, and a server's or
     * an account's storage, by NATS' codes for them, which no probe has met.
     */
    private static final Pattern ROOM = Pattern.compile("maximum (bytes|messages) exceeded");
    private static final Set<Integer> STORAGE =
            Set.of(BrokerCodes.STORAGE_RESOURCES_EXCEEDED, BrokerCodes.INSUFFICIENT_RESOURCES);
    /**
     * Refusals of the record itself. The engine checks every record against the broker's largest message before it
     * writes it, so a stream that refuses one for its own largest message (10054) has a setting the deployment gave it,
     * and is met as the broker object; what is left is the headers' size.
     */
    private static final Set<Integer> RECORD = Set.of(BrokerCodes.STREAM_HEADER_EXCEEDS_MAXIMUM);

    private Refusals() {
    }

    /** What the engine writes to, by the name its codes give it. */
    public enum Room {
        COMMANDS("SYS_COMMAND_LOG"), RECORDS("SYS_PART_RECORDS"), JOBS("SYS_JOB_STREAM");

        private final String prefix;

        Room(String prefix) {
            this.prefix = prefix;
        }
    }

    /** What the writer does. */
    public enum What {
        /** Another processor took the part: the part is given up. */
        TAKEN,
        /** Written again after a pause; the part does not go on meanwhile. */
        AGAIN,
        /** Refused because of the record: the instance it was for becomes Faulted. */
        FAULT
    }

    public record Refusal(What what, String code) {
    }

    /** The broker's refusal, numbered {@code code} with {@code text}, of a write to {@code room}. */
    public static Refusal ofWrite(Room room, int code, String text) {
        if (room == Room.RECORDS && code == TAKEN_CODE) return new Refusal(What.TAKEN, null);
        if (STORAGE.contains(code) || code == BrokerCodes.STREAM_STORE_FAILED && text != null && ROOM.matcher(text).find()) {
            return new Refusal(What.AGAIN, room.prefix + "_CAPACITY_EXHAUSTED");
        }
        String named = room.prefix + "_BROKER_REFUSAL_" + code;
        return new Refusal(room == Room.RECORDS && RECORD.contains(code) ? What.FAULT : What.AGAIN, named);
    }

    /** The code of a read the broker refused with {@code code}. */
    public static String ofRead(int code) {
        return "SYS_BROKER_READ_REFUSAL_" + code;
    }
}
