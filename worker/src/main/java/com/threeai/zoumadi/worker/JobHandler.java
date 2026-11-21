// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

/**
 * The worker program's work for a job of a type it serves. The library calls it once the job's take is carried out,
 * so the job is In processing and given to this worker.
 *
 * <p>The handler reports through the job: {@link Job#done}, {@link Job#failure} or {@link Job#businessError}, and
 * {@link Job#stillWorking} while it works. A handler that throws reports a failure with the exception's message. A
 * handler that returns without reporting leaves the job to its work bound, after which it is Waiting again; the library
 * sends nothing for it, not even still working.
 */
@FunctionalInterface
public interface JobHandler {

    void handle(Job job) throws Exception;
}
