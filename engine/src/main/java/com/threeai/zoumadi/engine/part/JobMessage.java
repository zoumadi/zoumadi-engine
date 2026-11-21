// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

/**
 * A Waiting job as it is written to the channel of its type once its decision is stored: the job
 * record as that decision wrote it, under {@code job.<p>.<type>.<job>}, with the job and the decision that made it
 * Waiting as its message identity ({@code api/asyncapi.yaml}, the job on its channel).
 *
 * @param subject the channel, {@code job.<p>.<type>.<job>}
 * @param id      the message identity, {@code <job>:<revision>}
 * @param data    the job record
 */
public record JobMessage(String subject, String id, byte[] data) {

    /** The message of a Waiting job of {@code part}, from its record. */
    static JobMessage of(int part, Job job, byte[] data) {
        return new JobMessage("job." + part + "." + job.type() + "." + job.id(), job.id() + ":" + job.revision(), data);
    }
}
