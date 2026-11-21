// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.time.Duration;

/**
 * What a workflow version says of its steps, from the versions the
 * engine has read ({@link Versions}). The decisions ask it and never read the broker for it.
 */
interface Steps {

    /** The tries a service task's job has in all: its retry cycle's, or the product's default. */
    int tries(String workflow, long version, String step);

    /** The wait before a service task's job is tried again: its retry cycle's, or the product's default. */
    Duration wait(String workflow, long version, String step);

    /** What follows {@code step} in its workflow version. */
    Next next(String workflow, long version, String step);

    /** The version {@code number} of {@code workflow} as the engine has read it, or null when it has not. */
    default Version version(String workflow, long number) {
        return null;
    }

    /**
     * A step that follows another: a service task, with its job type and tries; a call; or the end.
     *
     * @param step the step's identity in the workflow version
     */
    record Next(String step, What what, String type, int tries) {

        enum What { TASK, CALL, END }
    }

    /** Knows no version: a decision made with nothing read, which asks it, meets an error it did not foresee. */
    Steps NONE = new Steps() {
        @Override
        public int tries(String workflow, long version, String step) {
            throw new IllegalStateException("No workflow version is known");
        }

        @Override
        public Duration wait(String workflow, long version, String step) {
            throw new IllegalStateException("No workflow version is known");
        }

        @Override
        public Next next(String workflow, long version, String step) {
            throw new IllegalStateException("No workflow version is known");
        }
    };
}
