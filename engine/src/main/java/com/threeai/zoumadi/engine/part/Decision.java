// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.util.List;

/**
 * What one command's decision writes: the records it changes, then its outcome and the head, as one atomic
 * batch, each in its form of {@code api/asyncapi.yaml}; before the batch, the go on it gives; and,
 * once the batch is stored, each job it made Waiting to the channel of its type. {@link Decide}
 * makes it. A decision that needs records it was not given names them instead, and is made again once they are read.
 *
 * @param records  the records in the order they are written; the head is the last
 * @param head     the head the decision writes
 * @param result   for the decided counter, {@code carried out} or {@code refused}
 * @param messages the jobs the decision made Waiting, each as its message on its type's channel
 * @param goOn     the go on the decision gives, or null
 * @param more     what more the decision needs read before it can be made, or null once it is made
 * @param code     the refusal's code, or null when the command is carried out
 * @param raised   the incidents the decision raises and the instances it makes Faulted
 * @param issued   the type of each job the decision issues, for the issued counter
 */
public record Decision(List<Record> records, Head head, String result, List<JobMessage> messages, GoOn goOn,
                       Needs more, String code, List<Raised> raised, List<String> issued) {

    /** The most records the broker stores in one atomic batch, the head among them. */
    public static final int BATCH_RECORDS = 1000;

    /**
     * A go on: the instance the decision left where it takes up, and the decision that gave it, the last that changed
     * that instance; for a cancel's, the last instance it ended, and the first below that it did not end, from which
     * the go on ends the chain, or null for any other.
     */
    public record GoOn(String instance, long revision, String below) {

        public GoOn(String instance, long revision) {
            this(instance, revision, null);
        }

        /** Its message identity: the broker drops it when an engine that took the part over writes it again. */
        public String id() {
            return instance + ":" + revision;
        }
    }

    /** A decision not yet made: it needs {@code more} read. */
    static Decision needing(Needs more) {
        return new Decision(List.of(), null, "more", List.of(), null, more, null, List.of(), List.of());
    }

    /**
     * What a decision raises that an operator acts on: an incident, by its code, or a Faulted instance, by
     * {@code SYS_FOLD_UNPROCESSABLE}; with the instance, its workflow and, for a job's incident, the job's type.
     */
    public record Raised(String code, String instance, String workflow, String type) {

        public boolean faulted() {
            return Decide.UNFORESEEN.equals(code);
        }
    }

    /**
     * What a decision may write: the limits it is checked against.
     *
     * @param command        the data limit of one command, in bytes
     * @param instance       the data limit of one instance, in bytes
     * @param failureText    the most of a failure text that is kept, in UTF-8 bytes
     * @param correlationKey the most characters of a correlation key
     * @param record         the largest record the broker takes in a batch: its largest message less the batch's
     * headers
     * @param message        the broker's largest message
     */
    public record Limits(int command, int instance, int failureText, int correlationKey, long record, long message) {

        /** The deployment's data limits, with the broker's largest message. */
        public static Limits of(int command, int instance, int failureText, int correlationKey, long largestMessage) {
            return new Limits(command, instance, failureText, correlationKey,
                    largestMessage - PartProcessor.headerRoom(), largestMessage);
        }

        /**
         * The largest record a decision writes, a job in Incident: its own fields, the instance's
         * data up to the instance limit, a failure text up to its limit and a business error up to the command limit.
         */
        public long largestRecord() {
            return Decide.largestRecord(this);
        }
    }

    /**
     * Decides the command the broker accepted at {@code position} on {@code subject} against the part's {@code head},
     * with nothing read: a start finds its workflow not loaded, and a command naming an instance finds none. The
     * sender, the kind and a start's workflow are read from the channel, never from the body.
     */
    public static Decision of(int part, long position, String subject, byte[] body, Head head, Limits limits) {
        return Decide.of(part, position, subject, body, head, limits);
    }
}
