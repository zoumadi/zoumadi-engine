// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

/**
 * What a workflow version says of its steps, from the versions the
 * engine has read ({@link Versions}). The decisions ask it and never read the broker for it.
 */
interface Steps {

    /** The version {@code number} of {@code workflow} as the engine has read it, or null when it has not. */
    Version version(String workflow, long number);

    /** The version an instance is bound to: one the engine has not read is an error the decision did not foresee. */
    default Version bound(String workflow, long number) {
        Version version = version(workflow, number);
        if (version == null) throw new IllegalStateException("The workflow version is not known");
        return version;
    }

    /** Knows no version: a decision made with nothing read, which asks it, meets an error it did not foresee. */
    Steps NONE = (workflow, number) -> null;
}
